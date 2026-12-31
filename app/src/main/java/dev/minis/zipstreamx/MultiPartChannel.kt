package dev.minis.zipstreamx

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import okhttp3.OkHttpClient

/**
 * Presents several hosted archive part files as one concatenated
 * [SeekableByteChannel]: global offset = cumulative part sizes + local offset.
 *
 * Each part gets its own [HttpRandomAccessChannel] (own sparse cache file,
 * own range/prefetch pool) and is probed at construction, so [size] is exact
 * before any reading. Reads crossing a part boundary loop into the next part.
 * A missing/unreachable part fails fast here, not halfway through extraction.
 */
class MultiPartChannel(
    urls: List<String>,
    cacheDir: File,
    private val client: OkHttpClient = HttpRandomAccessChannel.defaultClient,
    private val headers: Map<String, String> = emptyMap(),
    private val connections: Int = 4,
    private val avoidRateLimits: Boolean = true,
    /** Scan progress in global offsets (highest offset reached of [size]). */
    private val onReadProgress: ((done: Long, total: Long) -> Unit)? = null,
) : SeekableByteChannel {

    private val children: List<HttpRandomAccessChannel>
    private val sizes: LongArray
    private val starts: LongArray
    private val totalSize: Long

    private var position = 0L
    private var open = true
    private var highWater = 0L
    private var lastReportMs = 0L
    private var lastReported = 0L

    init {
        require(urls.size >= 2) { "MultiPartChannel needs at least two parts" }
        cacheDir.mkdirs()
        val built = mutableListOf<HttpRandomAccessChannel>()
        try {
            urls.forEachIndexed { i, url ->
                built += HttpRandomAccessChannel(
                    url = url,
                    cacheFile = File(cacheDir, "part-$i.bin"),
                    client = client,
                    headers = headers,
                    connections = connections,
                    avoidRateLimits = avoidRateLimits,
                )
            }
        } catch (e: Exception) {
            built.forEach { runCatching { it.close() } }
            throw e
        }
        children = built
        sizes = LongArray(children.size) { children[it].size() }
        starts = LongArray(children.size)
        var acc = 0L
        for (i in sizes.indices) {
            starts[i] = acc
            acc += sizes[i]
        }
        totalSize = acc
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
        val cb = onReadProgress ?: return
        val now = System.nanoTime() / 1_000_000
        if (now - lastReportMs < 200 && highWater - lastReported < 1024L * 1024) return
        lastReportMs = now
        lastReported = highWater
        cb(highWater, totalSize)
    }

    override fun read(dst: ByteBuffer): Int {
        check(open) { "Channel is closed" }
        if (position >= totalSize) return -1
        var total = 0
        while (dst.hasRemaining() && position < totalSize) {
            val (index, local) = MultiPart.locate(sizes, position)
                ?: break
            val child = children[index]
            child.position(local)
            // The child caps reads at its own end, so this never crosses a
            // boundary by itself; the loop continues into the next part.
            val n = child.read(dst)
            if (n < 0) break
            if (n == 0) break
            total += n
            position += n
        }
        if (position > highWater) highWater = position
        reportReadProgress()
        return if (total == 0) -1 else total
    }

    override fun write(src: ByteBuffer): Int =
        throw UnsupportedOperationException("read-only channel")

    override fun truncate(size: Long): SeekableByteChannel =
        throw UnsupportedOperationException("read-only channel")

    override fun isOpen(): Boolean = open

    override fun close() {
        if (!open) return
        open = false
        children.forEach { runCatching { it.close() } }
    }
}
