package dev.minis.zipstreamx

import android.os.StatFs
import android.os.Environment
import com.github.junrar.Archive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.zip.ZipFile

data class DownloadOptions(
    val headers: Map<String, String> = emptyMap(),
    val onlyFiles: List<String> = emptyList(),
    val selection: Set<String>? = null,
    val checkFreeSpace: Boolean = true,
    val avoidRateLimits: Boolean = true,
    val connections: Int = 4,
)

/**
 * Streams an archive over HTTP and writes every contained file to an [OutputStream]
 * from [sinkFactory]. Supports ZIP/ZIP64, 7z (LZMA/LZMA2/BZip2/Deflate...) and RAR.
 */
class ArchiveEngine(
    /** One link for a plain archive; several links (in part order) for a multi-part set. */
    private val urls: List<String>,
    private val cacheDir: File,
    private val sinkFactory: (entryName: String, size: Long) -> OutputStream?,
    private val callbacks: Callbacks,
    private val options: DownloadOptions = DownloadOptions(),
) {

    interface Callbacks {
        /** Exact sum of wanted entry sizes, when computable upfront (0 = unknown). */
        fun onTotals(totalBytes: Long) {}
        /** Pre-extraction scan progress (probe download / header scan): offset reached of total. */
        fun onReadingProgress(done: Long, total: Long) {}
        fun onEntryStarted(name: String, size: Long)
        fun onEntryProgress(name: String, written: Long, size: Long)
        fun onEntryFinished(name: String)
        fun onEntrySkipped(name: String)
        fun onEntryFailed(name: String, reason: String, kind: ErrorKind = ErrorKind.UNKNOWN)
        fun onError(message: String)
        fun isCancelled(): Boolean
    }

    enum class Format {
        ZIP, SEVEN_Z, RAR;

        companion object {
            fun sniff(magic: ByteArray): Format? = when {
                magic.size >= 4 && magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte() &&
                    (magic[2].toInt() == 3 || magic[2].toInt() == 5) -> ZIP
                magic.size >= 6 && magic[0] == 0x37.toByte() && magic[1] == 0x7A.toByte() &&
                    magic[2] == 0xBC.toByte() && magic[3] == 0xAF.toByte() &&
                    magic[4] == 0x27.toByte() && magic[5] == 0x1C.toByte() -> SEVEN_Z
                magic.size >= 6 && magic[0] == 0x52.toByte() && magic[1] == 0x61.toByte() &&
                    magic[2] == 0x72.toByte() && magic[3] == 0x21.toByte() &&
                    magic[4] == 0x1A.toByte() && magic[5] == 0x07.toByte() &&
                    (magic.size < 7 || magic[6] == 0x00.toByte() || magic[6] == 0x01.toByte()) -> RAR
                else -> null
            }
        }
    }

    companion object {
        /**
         * Lists archive entries by reading only the archive index.
         * ZIP: central directory. 7z: decoded header (no file data is decompressed).
         * Null when the archive is unreadable or encrypted.
         */
        fun listEntries(
            urls: List<String>,
            cacheDir: File,
            headers: Map<String, String>,
            connections: Int,
            onProgress: ((done: Long, total: Long) -> Unit)? = null,
        ): List<Pair<String, Long>>? {
            val cache = File(cacheDir, "listing-cache.bin")
            cache.parentFile?.mkdirs()
            if (cache.exists()) cache.delete()
            if (urls.size > 1) deletePartCaches(cacheDir, urls)
            return try {
                openChannel(urls, cacheDir, cache, headers, connections, onProgress, onProgress).use { channel ->
                    val magic = ByteArray(8)
                    channel.read(ByteBuffer.wrap(magic))
                    channel.position(0)
                    when (Format.sniff(magic)) {
                        Format.ZIP -> listZip(channel)
                        Format.SEVEN_Z -> listSevenZ(channel)
                        Format.RAR -> listRar(channel)
                        null -> null
                    }
                }
            } catch (e: Exception) {
                null
            } finally {
                cache.delete()
                if (urls.size > 1) deletePartCaches(cacheDir, urls)
            }
        }

        /**
         * Builds the read channel for one link, or the concatenation of all
         * parts for a multi-part set. [cacheFile] is the single-file cache;
         * multi-part channels keep one cache file per part under [cacheDir].
         */
        fun openChannel(
            urls: List<String>,
            cacheDir: File,
            cacheFile: File,
            headers: Map<String, String>,
            connections: Int,
            onProbeProgress: ((done: Long, total: Long) -> Unit)? = null,
            onReadProgress: ((done: Long, total: Long) -> Unit)? = null,
            avoidRateLimits: Boolean = true,
        ): SeekableByteChannel =
            if (urls.size <= 1) {
                HttpRandomAccessChannel(
                    urls.first(), cacheFile,
                    headers = headers, connections = connections,
                    avoidRateLimits = avoidRateLimits,
                    onProbeProgress = onProbeProgress, onReadProgress = onReadProgress,
                )
            } else {
                MultiPartChannel(
                    urls = urls, cacheDir = partCacheDir(cacheDir, urls),
                    headers = headers, connections = connections,
                    avoidRateLimits = avoidRateLimits,
                    onReadProgress = onReadProgress,
                )
            }

        /** Per-set cache directory for multi-part caches (concurrent jobs must not collide). */
        fun partCacheDir(cacheDir: File, urls: List<String>): File =
            File(cacheDir, "mp-" + urls.hashCode())

        fun deletePartCaches(cacheDir: File, urls: List<String>) {
            partCacheDir(cacheDir, urls).listFiles()?.forEach { it.delete() }
            partCacheDir(cacheDir, urls).delete()
        }

        private fun listZip(channel: SeekableByteChannel): List<Pair<String, Long>> =
            ZipFile.builder().setSeekableByteChannel(channel).get().use { zip ->
                val out = mutableListOf<Pair<String, Long>>()
                val entries = zip.entries
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory) out += entry.name to entry.size
                }
                out
            }

        /**
         * SevenZFile decodes the whole header in its constructor; the parsed entries sit in
         * the package-private Archive.files array. Reading them there lists the archive
         * without decompressing a single file's data.
         */
        private fun listSevenZ(channel: SeekableByteChannel): List<Pair<String, Long>>? {
            SevenZFile.builder().setSeekableByteChannel(channel).get().use { sevenZ ->
                val archiveField = SevenZFile::class.java.getDeclaredField("archive")
                archiveField.isAccessible = true
                val archive = archiveField.get(sevenZ) ?: return null
                val filesField = archive.javaClass.getDeclaredField("files")
                filesField.isAccessible = true
                val files = filesField.get(archive) as? Array<*> ?: return null
                return files.filterIsInstance<SevenZArchiveEntry>()
                    .filter { !it.isDirectory }
                    .map { it.name.replace('\\', '/') to it.size }
            }
        }

        private fun openRar(channel: SeekableByteChannel): Archive = try {
            RarSupport.open(channel)
        } catch (e: Exception) {
            // Keep RarException's classification (encrypted headers -> PASSWORD, etc.).
            throw DownloadException(
                Errors.kindOf(e), e.message ?: e.javaClass.simpleName, cause = e)
        }

        private fun listRar(channel: SeekableByteChannel): List<Pair<String, Long>> =
            openRar(channel).use { archive ->
                archive.fileHeaders.filter { !it.isDirectory }
                    .map { it.fileName.replace('\\', '/') to it.fullUnpackSize }
            }
    }

    private val cacheFile = File(cacheDir, "remote-archive-cache.bin")

    /** Scan-progress reporting exists only on the single-link channel; multi-part reports via its own offsets. */
    private fun stopReadingProgress(channel: SeekableByteChannel) {
        (channel as? HttpRandomAccessChannel)?.reportProgress = false
    }

    fun run() {
        cacheFile.parentFile?.mkdirs()
        if (cacheFile.exists()) cacheFile.delete()
        // Stale per-part caches from an earlier cancelled multi-part run must
        // not leak into this one: the children reuse the same file names.
        if (urls.size > 1) deletePartCaches(cacheDir, urls)
        openChannel(
            urls, cacheDir, cacheFile,
            headers = options.headers,
            connections = options.connections,
            avoidRateLimits = options.avoidRateLimits,
            // Reading phase: no-Range probe downloads the whole body; range servers scan
            // headers by seeking. Both report an offset reached -> drive the reading card.
            onProbeProgress = { done, total -> callbacks.onReadingProgress(done, total) },
            onReadProgress = { done, total -> callbacks.onReadingProgress(done, total) },
        ).use { channel ->
            callbacks.onReadingProgress(0, channel.size())
            val magic = ByteArray(8)
            channel.read(ByteBuffer.wrap(magic))
            channel.position(0)
            when (Format.sniff(magic)) {
                Format.ZIP -> extractZip(channel)
                Format.SEVEN_Z -> extractSevenZ(channel)
                Format.RAR -> extractRar(channel)
                null -> {
                    // A web page here means the URL is a landing/share page, not a file link.
                    val head = ByteArray(512)
                    runCatching {
                        channel.position(0)
                        val buf = ByteBuffer.wrap(head)
                        channel.read(buf)
                        head.copyOf(buf.position())
                    }.getOrDefault(magic)
                    val contentType = (channel as? HttpRandomAccessChannel)?.contentType
                    if (Errors.looksLikeHtml(contentType, head)) {
                        callbacks.onError(Errors.notDirectMessage(
                            "the server returned a web page (${contentType ?: "HTML"})"))
                    } else {
                        callbacks.onError(
                            "Not a ZIP, 7z or RAR archive (magic ${magic.joinToString(" ") { "%02x".format(it) }})")
                    }
                }
            }
        }
        cacheFile.delete()
        if (urls.size > 1) deletePartCaches(cacheDir, urls)
    }

    private fun wanted(name: String): Boolean {
        if (options.selection != null && name !in options.selection) return false
        val filters = options.onlyFiles
        if (filters.isNotEmpty() && filters.none { name.lowercase().contains(it) }) return false
        return true
    }

    private fun freeSpace(): Long = try {
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    } catch (e: Exception) {
        Long.MAX_VALUE
    }

    private fun extractZip(channel: SeekableByteChannel) {
        ZipFile.builder().setSeekableByteChannel(channel).get().use { zip ->
            // Collect first: central-directory metadata is cheap and lets us report the exact total.
            val entries = zip.entries.toList().filter { !it.isDirectory && wanted(it.name) }
            stopReadingProgress(channel)
            if (entries.isNotEmpty() && entries.all { it.size >= 0 }) {
                callbacks.onTotals(entries.sumOf { it.size })
            }
            for (entry in entries) {
                if (callbacks.isCancelled()) return
                val name = entry.name
                callbacks.onEntryStarted(name, entry.size)
                if (options.checkFreeSpace && entry.size > freeSpace()) {
                    callbacks.onEntryFailed(name, noSpaceDetail(entry.size), ErrorKind.NO_SPACE)
                    continue
                }
                val out = sinkFactory(name, entry.size)
                if (out == null) {
                    callbacks.onEntrySkipped(name)
                    continue
                }
                try {
                    zip.getInputStream(entry).use { input ->
                        copyEntry(name, input, entry.size, out, expectedCrc = entry.crc)
                    }
                    callbacks.onEntryFinished(name)
                } catch (e: Exception) {
                    callbacks.onEntryFailed(
                        name, e.message ?: e.javaClass.simpleName, Errors.kindOf(e))
                }
            }
        }
    }

    private fun extractSevenZ(channel: SeekableByteChannel) {
        val sevenZ = try {
            SevenZFile.builder().setSeekableByteChannel(channel).get()
        } catch (e: Exception) {
            callbacks.onError("Cannot open 7z: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        sevenZ.use { archive ->
            stopReadingProgress(channel)
            // Header is already parsed: same reflection as listing, for an exact total.
            runCatching {
                val archiveField = SevenZFile::class.java.getDeclaredField("archive")
                archiveField.isAccessible = true
                val parsed = archiveField.get(archive) ?: return@runCatching
                val filesField = parsed.javaClass.getDeclaredField("files")
                filesField.isAccessible = true
                val files = (filesField.get(parsed) as? Array<*>).orEmpty()
                    .filterIsInstance<SevenZArchiveEntry>()
                    .filter { !it.isDirectory && wanted(it.name.replace('\\', '/')) }
                if (files.isNotEmpty() && files.all { it.size >= 0 }) {
                    callbacks.onTotals(files.sumOf { it.size })
                }
            }
            // Native liblzma decode (same commons-compress parsing): pure-Java LZMA
            // sustains only ~2 MiB/s here. Falls back to the loop below when the
            // archive shape/coders aren't supported natively.
            if (NativeLzma.ensureLoaded() &&
                runCatching { extractSevenZNative(archive, channel) }
                    .onFailure { NativeLzma.lastFailure = "exception: $it" }
                    .getOrDefault(false)
            ) return
            while (true) {
                if (callbacks.isCancelled()) return
                val entry = try {
                    archive.nextEntry
                } catch (e: Exception) {
                    callbacks.onError("Cannot read 7z header: ${e.message ?: e.javaClass.simpleName}")
                    return
                } ?: break
                if (entry.isDirectory) continue
                val name = entry.name.replace('\\', '/')
                if (!wanted(name)) continue
                callbacks.onEntryStarted(name, entry.size)
                if (options.checkFreeSpace && entry.size > freeSpace()) {
                    callbacks.onEntryFailed(name, noSpaceDetail(entry.size), ErrorKind.NO_SPACE)
                    // Consume/skip this entry's data is unnecessary: SevenZFile advances on nextEntry.
                    continue
                }
                val out = sinkFactory(name, entry.size)
                if (out == null) {
                    callbacks.onEntrySkipped(name)
                    continue
                }
                try {
                    copyEntry(name, SevenZEntryInput(archive), entry.size, out)
                    callbacks.onEntryFinished(name)
                } catch (e: Exception) {
                    callbacks.onEntryFailed(
                        name, e.message ?: e.javaClass.simpleName, Errors.kindOf(e))
                }
            }
        }
    }

    /**
     * Native-decode path: commons-compress parses the archive (folders/coders/
     * stream map via reflection, same as listing), liblzma decodes each folder's
     * packed stream. Returns false — before writing anything — when the archive
     * shape or coder chain isn't supported, so the caller falls back to the
     * pure-Java loop above. Per-entry failures inside a folder are reported
     * like the legacy path.
     */
    private fun extractSevenZNative(sevenZ: SevenZFile, channel: SeekableByteChannel): Boolean {
        fun failNative(reason: String): Boolean { NativeLzma.lastFailure = reason; return false }
        val archive = reflectField(sevenZ, "archive") ?: return failNative("no-archive")
        if (reflectField(archive, "streamMap") == null) {
            val m = sevenZ.javaClass.getDeclaredMethod("calculateStreamMap", archive.javaClass)
            m.isAccessible = true
            m.invoke(sevenZ, archive)
        }
        val streamMap = reflectField(archive, "streamMap") ?: return failNative("check2")
        val folders = reflectField(archive, "folders") as? Array<*> ?: return failNative("check3")
        val packSizes = reflectField(archive, "packSizes") as? LongArray ?: return failNative("check4")
        val packOffsets = reflectField(streamMap, "packStreamOffsets") as? LongArray ?: return failNative("check5")
        val fileFolder = reflectField(streamMap, "fileFolderIndex") as? IntArray ?: return failNative("check6")
        val folderFirstPackStream = reflectField(streamMap, "folderFirstPackStreamIndex") as? IntArray
            ?: return failNative("check6b")
        val files = reflectField(archive, "files") as? Array<*> ?: return failNative("check7")

        data class EntryInfo(val index: Int, val name: String, val size: Long, val folder: Int)
        val entries = files.mapIndexedNotNull { i, file ->
            val f = file ?: return@mapIndexedNotNull null
            val isDir = reflectField(f, "isDirectory") as? Boolean ?: return@mapIndexedNotNull null
            if (isDir) return@mapIndexedNotNull null
            val hasStream = reflectField(f, "hasStream") as? Boolean ?: return failNative("check8")
            EntryInfo(i, f.javaClass.getMethod("getName").invoke(f) as String, f.javaClass.getMethod("getSize").invoke(f) as Long, if (hasStream) fileFolder.getOrElse(i) { -1 } else -1)
                .also { if (reflectField(f, "isAntiItem") == true) return failNative("check9") }
        }

        // Pre-validate every needed folder: single packed stream, supported coders.
        data class FolderPlan(val folder: Int, val filters: List<Pair<Long, ByteArray>>, val offset: Long, val packSize: Long)
        val plans = HashMap<Int, FolderPlan>()
        for (e in entries) {
            if (e.folder < 0) continue
            if (!wanted(e.name.replace('\\', '/'))) continue
            if (plans.containsKey(e.folder)) continue
            val folder = folders[e.folder]
            val packedStreams = reflectField(folder, "packedStreams") as? LongArray ?: return failNative("check10")
            if (packedStreams.size != 1) return failNative("check11")
            // Absolute stream index (packedStreams holds per-folder offsets), and
            // pack streams sit after the 32-byte signature header + packPos.
            val streamIdx = folderFirstPackStream[e.folder] + packedStreams[0].toInt()
            val coders = invokeMethod(folder, "getOrderedCoders") as? Iterable<*> ?: return failNative("check12")
            val filters = mutableListOf<Pair<Long, ByteArray>>()
            for (coder in coders) {
                val id = reflectField(coder, "decompressionMethodId") as? ByteArray ?: return failNative("check13")
                val props = reflectField(coder, "properties") as? ByteArray ?: ByteArray(0)
                when (val mapped = mapCoderToFilter(id, props)) {
                    is CoderMapping.Filter -> filters += mapped.filter
                    CoderMapping.Copy -> Unit
                    CoderMapping.Unsupported -> return failNative("check14")
                }
            }
            // liblzma takes the chain in encoding order (pre-filters first,
            // LZMA last); commons-compress lists coders in decode order.
            val liblzmaFilters = filters.reversed()
            // Probe-open the native decoder so a bad chain fails before any output.
            try {
                NativeLzmaInputStream(java.io.ByteArrayInputStream(ByteArray(0)), liblzmaFilters).use { }
            } catch (ex: Exception) {
                return failNative("check15")
            }
            val packPos = (reflectField(archive, "packPos") as? Long) ?: 0L
            plans[e.folder] = FolderPlan(e.folder, liblzmaFilters, 32L + packPos + packOffsets[streamIdx], packSizes[streamIdx])
        }

        for (folderIdx in plans.keys.sorted()) {
            if (callbacks.isCancelled()) return true
            val plan = plans.getValue(folderIdx)
            val bounded = BoundedChannelInputStream(channel, plan.offset, plan.packSize)
            val decoded: InputStream = if (plan.filters.isEmpty()) bounded
            else NativeLzmaInputStream(bounded, plan.filters)
            decoded.use { stream ->
                for (e in entries.filter { it.folder == folderIdx }) {
                    if (callbacks.isCancelled()) return true
                    val name = e.name.replace('\\', '/')
                    if (!wanted(name)) { skipFully(stream, e.size); continue }
                    callbacks.onEntryStarted(name, e.size)
                    if (options.checkFreeSpace && e.size > freeSpace()) {
                        callbacks.onEntryFailed(name, noSpaceDetail(e.size), ErrorKind.NO_SPACE)
                        skipFully(stream, e.size)
                        continue
                    }
                    val out = sinkFactory(name, e.size)
                    if (out == null) {
                        callbacks.onEntrySkipped(name)
                        skipFully(stream, e.size)
                        continue
                    }
                    try {
                        copyEntry(name, LimitedInputStream(stream, e.size), e.size, out)
                        callbacks.onEntryFinished(name)
                    } catch (ex: Exception) {
                        callbacks.onEntryFailed(name, ex.message ?: ex.javaClass.simpleName, Errors.kindOf(ex))
                    }
                }
            }
        }
        return true
    }

    private sealed interface CoderMapping {
        data class Filter(val filter: Pair<Long, ByteArray>) : CoderMapping
        data object Copy : CoderMapping
        data object Unsupported : CoderMapping
    }

    /** 7z coder ID -> liblzma filter (id, properties). IDs verified against commons-compress SevenZMethod. */
    private fun mapCoderToFilter(id: ByteArray, props: ByteArray): CoderMapping {
        fun hex() = id.joinToString("") { "%02X".format(it) }
        return when (hex()) {
            "00" -> CoderMapping.Copy
            "030101" -> if (props.size >= 5) CoderMapping.Filter(NativeLzma.FILTER_LZMA1 to props)
                else CoderMapping.Unsupported
            "21" -> CoderMapping.Filter(NativeLzma.FILTER_LZMA2 to props)
            "03" -> CoderMapping.Filter(NativeLzma.FILTER_DELTA to props)
            "03030103" -> CoderMapping.Filter(NativeLzma.FILTER_X86 to props)
            "03030205" -> CoderMapping.Filter(NativeLzma.FILTER_POWERPC to props)
            "03030401" -> CoderMapping.Filter(NativeLzma.FILTER_IA64 to props)
            "03030501" -> CoderMapping.Filter(NativeLzma.FILTER_ARM to props)
            "03030701" -> CoderMapping.Filter(NativeLzma.FILTER_ARMTHUMB to props)
            "03030805" -> CoderMapping.Filter(NativeLzma.FILTER_SPARC to props)
            else -> CoderMapping.Unsupported
        }
    }

    private fun reflectField(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return try {
            val f = obj.javaClass.getDeclaredField(name)
            f.isAccessible = true
            f.get(obj)
        } catch (e: Exception) {
            null
        }
    }

    private fun invokeMethod(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return try {
            val m = obj.javaClass.getDeclaredMethod(name)
            m.isAccessible = true
            m.invoke(obj)
        } catch (e: Exception) {
            null
        }
    }

    private fun skipFully(input: InputStream, size: Long) {
        if (size <= 0) return
        val buf = ByteArray(64 * 1024)
        var remaining = size
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) return
            remaining -= n
        }
    }

    /** Reads a bounded range of the HTTP channel as a stream (single-threaded decode use). */
    private class BoundedChannelInputStream(
        private val channel: SeekableByteChannel, start: Long, size: Long,
    ) : InputStream() {
        private var remaining = size
        init { channel.position(start) }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0 || len == 0) return if (len == 0) 0 else -1
            val n = channel.read(ByteBuffer.wrap(b, off, minOf(len.toLong(), remaining).toInt()))
            if (n > 0) remaining -= n
            return n
        }
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }
    }

    /** Limits [input] to [limit] bytes (one file's slice of a folder stream). */
    private class LimitedInputStream(private val input: InputStream, limit: Long) : InputStream() {
        private var remaining = limit
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            if (len == 0) return 0
            val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }
    }

    private fun extractRar(channel: SeekableByteChannel) {
        val archive = try {
            openRar(channel)
        } catch (e: Exception) {
            callbacks.onError(e.message ?: e.javaClass.simpleName)
            return
        }
        archive.use { ar ->
            stopReadingProgress(channel)
            val files = ar.fileHeaders.filter {
                !it.isDirectory && wanted(it.fileName.replace('\\', '/'))
            }
            if (files.isNotEmpty() && files.all { it.fullUnpackSize >= 0 }) {
                callbacks.onTotals(files.sumOf { it.fullUnpackSize })
            }
            for (hd in files) {
                if (callbacks.isCancelled()) return
                val name = hd.fileName.replace('\\', '/')
                callbacks.onEntryStarted(name, hd.fullUnpackSize)
                if (hd.isEncrypted) {
                    callbacks.onEntryFailed(name,
                        "Password-protected RAR file — password-protected archives aren't supported yet",
                        ErrorKind.PASSWORD)
                    continue
                }
                // With every volume pasted, the channel reads as one
                // concatenated archive and split files pass straight through;
                // a lone volume can only fail honestly.
                if (urls.size <= 1 && (hd.isSplitBefore || hd.isSplitAfter)) {
                    callbacks.onEntryFailed(name,
                        "Multi-volume RAR: this file is split across volumes; paste links to all volumes to download it",
                        ErrorKind.UNSUPPORTED)
                    continue
                }
                if (options.checkFreeSpace && hd.fullUnpackSize > freeSpace()) {
                    callbacks.onEntryFailed(name, noSpaceDetail(hd.fullUnpackSize), ErrorKind.NO_SPACE)
                    continue
                }
                val out = sinkFactory(name, hd.fullUnpackSize)
                if (out == null) {
                    callbacks.onEntrySkipped(name)
                    continue
                }
                try {
                    ar.getInputStream(hd).use { copyEntry(name, it, hd.fullUnpackSize, out) }
                    callbacks.onEntryFinished(name)
                } catch (e: Exception) {
                    callbacks.onEntryFailed(
                        name, e.message ?: e.javaClass.simpleName, Errors.kindOf(e))
                }
            }
        }
    }

    private fun noSpaceDetail(needed: Long): String =
        "Not enough free space: needs ${ProgressFormat.formatBytes(needed)}, " +
            "${ProgressFormat.formatBytes(freeSpace())} available"

    private fun copyEntry(
        name: String, input: InputStream, size: Long, out: OutputStream, expectedCrc: Long = -1,
    ) {
        try {
            val buffer = ByteArray(256 * 1024)
            val crc = java.util.zip.CRC32()
            var written = 0L
            var lastReport = 0L
            while (true) {
                if (callbacks.isCancelled()) throw InterruptedException("cancelled")
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                crc.update(buffer, 0, n)
                written += n
                if (written - lastReport >= 256 * 1024 || written == size) {
                    callbacks.onEntryProgress(name, written, size)
                    lastReport = written
                }
            }
            // Integrity gate: a truncated/corrupt stream must never be saved as a good file.
            // (Throws -> sink is aborted and the partial file deleted in the catch below.)
            if (size >= 0 && written != size) {
                throw DownloadException(
                    ErrorKind.INCOMPLETE,
                    "Incomplete file $name: got ${ProgressFormat.formatBytes(written)} of " +
                        "${ProgressFormat.formatBytes(size)} (missing ${ProgressFormat.formatBytes(size - written)})")
            }
            if (expectedCrc >= 0 && crc.value != expectedCrc) {
                throw DownloadException(
                    ErrorKind.CORRUPT,
                    "Corrupt file $name: CRC mismatch (expected %08x, got %08x)".format(expectedCrc, crc.value))
            }
            callbacks.onEntryProgress(name, written, size)
            out.close()
        } catch (e: Exception) {
            runCatching { if (out is MediaStoreSink) out.abort() else out.close() }
            // Preserve precise classification instead of flattening to a bare IOException.
            when (e) {
                is DownloadException -> throw e
                is InterruptedException -> throw DownloadException(ErrorKind.CANCELLED, "Cancelled", cause = e)
                else -> throw DownloadException(
                    Errors.kindOf(e), e.message ?: e.javaClass.simpleName, Errors.httpCodeOf(e), e)
            }
        }
    }

    /** Adapts SevenZFile's current-entry read API to InputStream. */
    private class SevenZEntryInput(private val archive: SevenZFile) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            return archive.read(b, off, len)
        }
    }
}
