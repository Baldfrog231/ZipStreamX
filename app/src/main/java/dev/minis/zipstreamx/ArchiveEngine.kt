package dev.minis.zipstreamx

import android.os.StatFs
import android.os.Environment
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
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
 * from [sinkFactory]. Supports ZIP/ZIP64 and 7z (LZMA/LZMA2/BZip2/Deflate...).
 */
class ArchiveEngine(
    private val url: String,
    private val cacheDir: File,
    private val sinkFactory: (entryName: String, size: Long) -> OutputStream?,
    private val callbacks: Callbacks,
    private val options: DownloadOptions = DownloadOptions(),
) {

    interface Callbacks {
        /** Exact sum of wanted entry sizes, when computable upfront (0 = unknown). */
        fun onTotals(totalBytes: Long) {}
        fun onEntryStarted(name: String, size: Long)
        fun onEntryProgress(name: String, written: Long, size: Long)
        fun onEntryFinished(name: String)
        fun onEntrySkipped(name: String)
        fun onEntryFailed(name: String, reason: String, kind: ErrorKind = ErrorKind.UNKNOWN)
        fun onError(message: String)
        fun isCancelled(): Boolean
    }

    enum class Format {
        ZIP, SEVEN_Z;

        companion object {
            fun sniff(magic: ByteArray): Format? = when {
                magic.size >= 4 && magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte() &&
                    (magic[2].toInt() == 3 || magic[2].toInt() == 5) -> ZIP
                magic.size >= 6 && magic[0] == 0x37.toByte() && magic[1] == 0x7A.toByte() &&
                    magic[2] == 0xBC.toByte() && magic[3] == 0xAF.toByte() &&
                    magic[4] == 0x27.toByte() && magic[5] == 0x1C.toByte() -> SEVEN_Z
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
            url: String,
            cacheDir: File,
            headers: Map<String, String>,
            connections: Int,
        ): List<Pair<String, Long>>? {
            val cache = File(cacheDir, "listing-cache.bin")
            cache.parentFile?.mkdirs()
            if (cache.exists()) cache.delete()
            return try {
                HttpRandomAccessChannel(url, cache, headers = headers, connections = connections).use { channel ->
                    val magic = ByteArray(6)
                    channel.read(ByteBuffer.wrap(magic))
                    channel.position(0)
                    when (Format.sniff(magic)) {
                        Format.ZIP -> listZip(channel)
                        Format.SEVEN_Z -> listSevenZ(channel)
                        null -> null
                    }
                }
            } catch (e: Exception) {
                null
            } finally {
                cache.delete()
            }
        }

        private fun listZip(channel: HttpRandomAccessChannel): List<Pair<String, Long>> =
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
        private fun listSevenZ(channel: HttpRandomAccessChannel): List<Pair<String, Long>>? {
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
    }

    private val cacheFile = File(cacheDir, "remote-archive-cache.bin")

    fun run() {
        cacheFile.parentFile?.mkdirs()
        if (cacheFile.exists()) cacheFile.delete()
        HttpRandomAccessChannel(
            url, cacheFile,
            headers = options.headers,
            connections = options.connections,
            avoidRateLimits = options.avoidRateLimits,
        ).use { channel ->
            val magic = ByteArray(6)
            channel.read(ByteBuffer.wrap(magic))
            channel.position(0)
            when (Format.sniff(magic)) {
                Format.ZIP -> extractZip(channel)
                Format.SEVEN_Z -> extractSevenZ(channel)
                null -> {
                    // A web page here means the URL is a landing/share page, not a file link.
                    val head = ByteArray(512)
                    runCatching {
                        channel.position(0)
                        val buf = ByteBuffer.wrap(head)
                        channel.read(buf)
                        head.copyOf(buf.position())
                    }.getOrDefault(magic)
                    if (Errors.looksLikeHtml(channel.contentType, head)) {
                        callbacks.onError(
                            "This link isn't a direct download — it serves a web page, not a ZIP/7z file. " +
                                "Open it in ZipStream's built-in browser and copy the direct download link from there.")
                    } else {
                        callbacks.onError(
                            "Not a ZIP or 7z archive (magic ${magic.joinToString(" ") { "%02x".format(it) }})")
                    }
                }
            }
        }
        cacheFile.delete()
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

    private fun extractZip(channel: HttpRandomAccessChannel) {
        ZipFile.builder().setSeekableByteChannel(channel).get().use { zip ->
            // Collect first: central-directory metadata is cheap and lets us report the exact total.
            val entries = zip.entries.toList().filter { !it.isDirectory && wanted(it.name) }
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

    private fun extractSevenZ(channel: HttpRandomAccessChannel) {
        val sevenZ = try {
            SevenZFile.builder().setSeekableByteChannel(channel).get()
        } catch (e: Exception) {
            callbacks.onError("Cannot open 7z: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        sevenZ.use { archive ->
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
