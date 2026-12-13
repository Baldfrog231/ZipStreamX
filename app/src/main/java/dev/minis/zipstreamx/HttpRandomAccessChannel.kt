package dev.minis.zipstreamx

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.BitSet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.math.min
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Read-only [SeekableByteChannel] backed by HTTP Range requests.
 *
 * Sequential reads fetch in 4 MiB blocks and prefetch in parallel (up to
 * [connections] at once); sparse seeks (e.g. RAR header scans landing on
 * scattered headers) fetch only the 1 MiB segment actually touched, so the
 * pre-extraction scan doesn't pull a whole block per header.
 */
class HttpRandomAccessChannel(
    private val url: String,
    private val cacheFile: File,
    private val client: OkHttpClient = defaultClient,
    private val headers: Map<String, String> = emptyMap(),
    private val connections: Int = 4,
    private val avoidRateLimits: Boolean = true,
    /** Called while a no-Range (200) server forces downloading the whole body up front. */
    private val onProbeProgress: ((done: Long, total: Long) -> Unit)? = null,
    /** Called (throttled) with the highest offset reached while reading/seeking, for scan progress. */
    private val onReadProgress: ((done: Long, total: Long) -> Unit)? = null,
) : SeekableByteChannel {

    companion object {
        // 4 MiB sequential blocks: fewer round trips before first extraction on multi-GB
        // archives. Segment = sparse fetch/loaded granularity (1 MiB).
        private const val BLOCK = 4 * 1024 * 1024
        private const val SEGMENT = 1024 * 1024
        private const val SEGS_PER_BLOCK = BLOCK / SEGMENT
        val defaultClient: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    private val raf: RandomAccessFile = RandomAccessFile(cacheFile, "rw")
    private val loaded = BitSet()
    private val lock = Any()
    private val writeLock = Any()
    private val pool: ExecutorService = Executors.newFixedThreadPool(connections.coerceIn(1, 8))
    private val futures = HashMap<Int, Future<*>>()
    private var lastBlock = -1

    /** Content-Type of the probed response (e.g. "text/html" for a landing page). */
    var contentType: String? = null
        private set

    private var totalSize: Long = -1
    private var position: Long = 0
    private var open = true

    /** Offset just past the last byte returned; reads continuing there are sequential. */
    private var sequentialEnd = -1L
    /** Highest offset reached by reads/seeks (scan progress); reporting stops when disabled. */
    private var highWater = 0L
    private var lastReportMs = 0L
    private var lastReported = 0L

    /** True while the caller is still in the pre-extraction scan (headers/probe). */
    var reportProgress = true

    init {
        probeSize()
    }

    private fun request(range: String): Request =
        Request.Builder()
            .url(url)
            .header("Range", range)
            .header("Accept-Encoding", "identity")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()

    private fun executeWithRetry(request: Request): okhttp3.Response {
        var attempt = 0
        while (true) {
            val response = client.newCall(request).execute()
            if ((response.code == 429 || response.code == 503) && avoidRateLimits && attempt < 3) {
                val retryAfter = response.header("Retry-After")?.toLongOrNull()
                val sleepMs = (retryAfter?.times(1000) ?: 1000L * attempt).coerceAtMost(15_000)
                // Rate-limit sleeps are a prime suspect for sudden throughput cliffs; log them.
                runCatching {
                    android.util.Log.w(
                        "ZipStreamX",
                        "HTTP ${response.code} for ${request.header("Range")}, retryAfter=${retryAfter}s sleep=${sleepMs}ms attempt=$attempt",
                    )
                }
                response.close()
                attempt++
                Thread.sleep(sleepMs)
                continue
            }
            return response
        }
    }

    /** Reads (without needing a length) the first bytes of a response body for sniffing. */
    private fun okhttp3.Response.peekHead(max: Int = 512): ByteArray {
        val input = body?.byteStream() ?: return ByteArray(0)
        val buf = ByteArray(max)
        var n = 0
        while (n < max) {
            val r = input.read(buf, n, max - n)
            if (r < 0) break
            n += r
        }
        return buf.copyOf(n)
    }

    private fun probeSize() {
        executeWithRetry(request("bytes=0-0")).use { response ->
            contentType = response.header("Content-Type")
            when (response.code) {
                206 -> {
                    val contentRange = response.header("Content-Range")
                    totalSize = contentRange?.substringAfterLast('/')?.toLongOrNull() ?: -1
                    if (totalSize < 0) {
                        if (Errors.looksLikeHtml(contentType, ByteArray(0))) throw DownloadException(
                            ErrorKind.NOT_DIRECT,
                            Errors.notDirectMessage("the server returned a web page ($contentType)"))
                        throw DownloadException(
                            ErrorKind.CORRUPT, "Server sent no size in Content-Range '$contentRange'")
                    }
                }
                200 -> {
                    // A landing/share/error page served with 200: fail here with a clear
                    // "not a direct link" message instead of downloading the page (or, when
                    // it has no Content-Length, misreporting it as a ranges problem).
                    val ct = contentType?.lowercase()
                    if (ct != null && (ct.contains("html") || ct.startsWith("text/")) &&
                        Errors.looksLikeHtml(contentType, response.peekHead())
                    ) {
                        throw DownloadException(
                            ErrorKind.NOT_DIRECT,
                            Errors.notDirectMessage("the server returned a web page ($contentType)"))
                    }
                    val length = response.body?.contentLength() ?: -1
                    if (length < 0) throw DownloadException(
                        ErrorKind.UNSUPPORTED, "Server does not support ranges and sent no length")
                    totalSize = length
                    raf.setLength(0)
                    response.body!!.byteStream().use { input ->
                        val buffer = ByteArray(BLOCK)
                        var offset = 0L
                        var reported = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            raf.seek(offset)
                            raf.write(buffer, 0, n)
                            offset += n
                            if (offset - reported >= BLOCK) {
                                reported = offset
                                onProbeProgress?.invoke(offset, totalSize)
                            }
                        }
                        onProbeProgress?.invoke(offset, totalSize)
                        if (offset != totalSize) {
                            throw DownloadException(
                                ErrorKind.INCOMPLETE, "Short read: got $offset of $totalSize bytes")
                        }
                    }
                    val segments = ((totalSize + SEGMENT - 1) / SEGMENT).toInt()
                    for (s in 0 until segments) loaded.set(s)
                }
                else -> throw DownloadException(
                    Errors.kindForHttp(response.code), "HTTP ${response.code} for $url", response.code)
            }
        }
    }

    private fun isSegLoaded(seg: Int): Boolean = synchronized(writeLock) { loaded.get(seg) }

    /** Submits (or reuses) the fetch covering [seg] with range [rangeStart]..[rangeEnd]. */
    private fun fetchFutureFor(seg: Int, rangeStart: Long, rangeEnd: Long): Future<*> {
        val lastSeg = (rangeEnd / SEGMENT).toInt()
        synchronized(lock) {
            futures[seg]?.let { return it }
            val future = pool.submit {
                fetchRange(rangeStart, rangeEnd, seg, lastSeg - seg + 1)
            }
            for (s in seg..lastSeg) futures[s] = future
            return future
        }
    }

    private fun fetchRange(start: Long, end: Long, firstSeg: Int, segCount: Int) {
        if (isSegLoaded(firstSeg)) return
        val expected = end - start + 1
        var attempt = 0
        while (true) {
            try {
                executeWithRetry(request("bytes=$start-$end")).use { response ->
                    if (response.code != 206) throw DownloadException(
                        Errors.kindForHttp(response.code),
                        "HTTP ${response.code} for range bytes=$start-$end", response.code)
                    // Integrity: only accept the exact range asked for. A short or
                    // mis-ranged body would otherwise be cached as-is and decompress
                    // into silently corrupt output.
                    val range = response.header("Content-Range")
                    if (range != null) {
                        val m = Regex("""bytes (\d+)-(\d+)/""").find(range)
                        if (m == null || m.groupValues[1].toLong() != start || m.groupValues[2].toLong() != end) {
                            throw DownloadException(
                                ErrorKind.CORRUPT,
                                "Bad Content-Range '$range', expected bytes $start-$end")
                        }
                    }
                    val body = response.body ?: throw DownloadException(
                        ErrorKind.INCOMPLETE, "Empty response for range $start-$end")
                    var got = 0L
                    val buf = ByteArray(256 * 1024)
                    body.byteStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            synchronized(writeLock) {
                                if (!open) return
                                raf.seek(start + got)
                                raf.write(buf, 0, n)
                            }
                            got += n
                        }
                    }
                    if (got != expected) {
                        throw DownloadException(
                            ErrorKind.INCOMPLETE,
                            "Short range $start-$end: got $got of $expected bytes")
                    }
                    synchronized(writeLock) {
                        if (!open) return
                        for (s in firstSeg until firstSeg + segCount) loaded.set(s)
                    }
                }
                return
            } catch (e: IOException) {
                if (!open) return
                if (attempt >= 2) {
                    runCatching {
                        android.util.Log.w("ZipStreamX", "Range $start-$end failed after retries: $e")
                    }
                    if (e is DownloadException) {
                        throw DownloadException(
                            e.kind, "Range $start-$end failed after ${attempt + 1} attempts: ${e.message}",
                            e.httpCode, e)
                    }
                    throw e
                }
                attempt++
                Thread.sleep(300L * attempt)
            }
        }
    }

    private fun ensureSegment(seg: Int, sequential: Boolean) {
        val block = seg / SEGS_PER_BLOCK
        // Refill on hits too: on a fast server prefetch blocks finish before the
        // reader arrives, and topping up only on misses drains the window to
        // serial one-block-at-a-time fetching.
        if (isSegLoaded(seg)) {
            if (sequential) prefetchAhead(block)
            return
        }
        val segStart = seg.toLong() * SEGMENT
        // Sequential: fetch from here to block end (earlier segments of this block
        // may already be cached from a sparse touch). Sparse: only this segment,
        // so a header landing costs 1 MiB instead of a whole 4 MiB block.
        val rangeEnd = if (sequential) {
            min(block.toLong() * BLOCK + BLOCK, totalSize) - 1
        } else {
            min(segStart + SEGMENT, totalSize) - 1
        }
        val future = fetchFutureFor(seg, segStart, rangeEnd)
        if (sequential) prefetchAhead(block)
        try {
            future.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause
            throw (cause as? DownloadException)
                ?: IOException(cause?.message ?: "Segment fetch failed", cause)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while fetching", e)
        } finally {
            synchronized(lock) {
                val it = futures.entries.iterator()
                while (it.hasNext()) if (it.next().value === future) it.remove()
            }
        }
    }

    /** Sequential access: keep the next [connections] blocks in flight. */
    private fun prefetchAhead(block: Int) {
        // Backward seek starts a new sequential run. RAR header scans seek to EOF
        // (and ZIP reads its end directory) before extraction seeks back to the
        // first file; a monotonic guard left lastBlock at EOF would disable
        // prefetch for the entire extraction, forcing serial one-block fetches.
        if (block < lastBlock) lastBlock = block
        // Forward jump to a far-off header: retarget without prefetching. Queuing
        // blocks nobody reads next would put them ahead of the needed block in
        // the pool queue and stall sparse header scans (many-file archives).
        if (block > lastBlock + 1) {
            lastBlock = block
            return
        }
        val maxBlock = ((totalSize + BLOCK - 1) / BLOCK).toInt() - 1
        for (b in block + 1..min(block + connections, maxBlock)) {
            // First missing segment in the block (a sparse touch may have cached part).
            val firstSeg = b * SEGS_PER_BLOCK
            val lastSeg = min(firstSeg + SEGS_PER_BLOCK - 1, ((totalSize + SEGMENT - 1) / SEGMENT).toInt() - 1)
            var missing = -1
            for (s in firstSeg..lastSeg) if (!isSegLoaded(s)) { missing = s; break }
            if (missing < 0) continue
            if (synchronized(lock) { futures.containsKey(missing) }) continue
            fetchFutureFor(
                missing, missing.toLong() * SEGMENT,
                min(b.toLong() * BLOCK + BLOCK, totalSize) - 1,
            )
        }
        lastBlock = block
    }

    override fun size(): Long = totalSize

    override fun position(): Long = position

    override fun position(newPosition: Long): SeekableByteChannel {
        position = newPosition
        if (newPosition > highWater) {
            highWater = newPosition
            reportReadProgress()
        }
        return this
    }

    private fun reportReadProgress() {
        if (!reportProgress) return
        val cb = onReadProgress ?: return
        val now = System.nanoTime() / 1_000_000
        if (now - lastReportMs < 200 && highWater - lastReported < SEGMENT) return
        lastReportMs = now
        lastReported = highWater
        cb(highWater, totalSize)
    }

    override fun read(dst: ByteBuffer): Int = synchronized(lock) {
        check(open) { "Channel is closed" }
        if (position >= totalSize) return -1
        val remaining = min(dst.remaining().toLong(), totalSize - position).toInt()
        if (remaining == 0) return 0
        var done = 0
        val buffer = ByteArray(min(remaining, SEGMENT))
        while (done < remaining) {
            val absolute = position + done
            val seg = (absolute / SEGMENT).toInt()
            ensureSegment(seg, sequential = absolute == sequentialEnd)
            val segEnd = min((seg.toLong() + 1) * SEGMENT, totalSize)
            val chunk = min(remaining - done, (segEnd - absolute).toInt())
            synchronized(writeLock) {
                raf.seek(absolute)
                raf.readFully(buffer, 0, chunk)
            }
            dst.put(buffer, 0, chunk)
            done += chunk
            sequentialEnd = absolute + chunk
        }
        position += done
        if (position > highWater) highWater = position
        reportReadProgress()
        done
    }

    override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException("read-only channel")

    override fun truncate(size: Long): SeekableByteChannel =
        throw UnsupportedOperationException("read-only channel")

    override fun isOpen(): Boolean = open

    override fun close() {
        synchronized(lock) {
            open = false
            futures.values.forEach { it.cancel(true) }
            futures.clear()
        }
        pool.shutdownNow()
        pool.awaitTermination(2, TimeUnit.SECONDS)
        synchronized(writeLock) { raf.close() }
    }
}
