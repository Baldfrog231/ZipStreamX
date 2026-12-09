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
 * Bytes are fetched lazily in 64 KiB blocks, cached in a sparse local file and
 * prefetched in parallel (up to [connections] at once) so archive readers can
 * seek freely without downloading the whole archive up front.
 */
class HttpRandomAccessChannel(
    private val url: String,
    private val cacheFile: File,
    private val client: OkHttpClient = defaultClient,
    private val headers: Map<String, String> = emptyMap(),
    private val connections: Int = 4,
    private val avoidRateLimits: Boolean = true,
) : SeekableByteChannel {

    companion object {
        // 1 MiB blocks: with GB-sized archives, per-request latency dominates;
        // bigger blocks mean 16x fewer HTTP round trips for sequential 7z reads.
        private const val BLOCK = 1024 * 1024
        val defaultClient: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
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
                response.close()
                attempt++
                Thread.sleep((retryAfter?.times(1000) ?: 1000L * attempt).coerceAtMost(15_000))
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
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            raf.seek(offset)
                            raf.write(buffer, 0, n)
                            offset += n
                        }
                        if (offset != totalSize) {
                            throw DownloadException(
                                ErrorKind.INCOMPLETE, "Short read: got $offset of $totalSize bytes")
                        }
                    }
                    val blocks = ((totalSize + BLOCK - 1) / BLOCK).toInt()
                    for (b in 0 until blocks) loaded.set(b)
                }
                else -> throw DownloadException(
                    Errors.kindForHttp(response.code), "HTTP ${response.code} for $url", response.code)
            }
        }
    }

    private fun fetchBlock(block: Int) {
        if (loaded.get(block)) return
        val start = block.toLong() * BLOCK
        val end = min(start + BLOCK, totalSize) - 1
        val expected = (end - start + 1).toInt()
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
                    val bytes = response.body?.bytes() ?: ByteArray(0)
                    if (bytes.size != expected) {
                        throw DownloadException(
                            ErrorKind.INCOMPLETE,
                            "Short block $block: got ${bytes.size} of $expected bytes")
                    }
                    synchronized(writeLock) {
                        if (!open) return
                        raf.seek(start)
                        raf.write(bytes)
                        loaded.set(block)
                    }
                }
                return
            } catch (e: IOException) {
                if (!open) return
                if (attempt >= 2) {
                    if (e is DownloadException) {
                        throw DownloadException(
                            e.kind, "Block $block failed after ${attempt + 1} attempts: ${e.message}",
                            e.httpCode, e)
                    }
                    throw e
                }
                attempt++
                Thread.sleep(300L * attempt)
            }
        }
    }

    private fun ensureBlock(block: Int) {
        if (loaded.get(block)) return
        val future: Future<*>
        synchronized(lock) {
            future = futures[block] ?: pool.submit { fetchBlock(block) }.also { futures[block] = it }
        }
        try {
            future.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause
            throw (cause as? DownloadException)
                ?: IOException(cause?.message ?: "Block fetch failed", cause)
        } finally {
            synchronized(lock) { futures.remove(block) }
        }
        // Sequential access: prefetch the next blocks in parallel.
        if (block >= lastBlock) {
            val maxBlock = ((totalSize + BLOCK - 1) / BLOCK).toInt() - 1
            for (b in block + 1..min(block + connections, maxBlock)) {
                if (loaded.get(b)) continue
                synchronized(lock) {
                    if (!futures.containsKey(b)) futures[b] = pool.submit { fetchBlock(b) }
                }
            }
            lastBlock = block
        }
    }

    override fun size(): Long = totalSize

    override fun position(): Long = position

    override fun position(newPosition: Long): SeekableByteChannel {
        position = newPosition
        return this
    }

    override fun read(dst: ByteBuffer): Int = synchronized(lock) {
        check(open) { "Channel is closed" }
        if (position >= totalSize) return -1
        val remaining = min(dst.remaining().toLong(), totalSize - position).toInt()
        if (remaining == 0) return 0
        var done = 0
        val buffer = ByteArray(min(remaining, BLOCK))
        while (done < remaining) {
            val absolute = position + done
            val block = (absolute / BLOCK).toInt()
            ensureBlock(block)
            val offsetInBlock = (absolute % BLOCK).toInt()
            val chunk = min(remaining - done, BLOCK - offsetInBlock)
            synchronized(writeLock) {
                raf.seek(absolute)
                raf.readFully(buffer, 0, chunk)
            }
            dst.put(buffer, 0, chunk)
            done += chunk
        }
        position += done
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
