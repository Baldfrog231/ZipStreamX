package dev.minis.zipstreamx

import java.io.IOException
import java.io.InputStream

/**
 * Native liblzma-backed LZMA1/LZMA2 (+BCJ/Delta) decoder for .7z folders.
 * Pure-Java LZMA in commons-compress sustains only ~2 MiB/s on this phone
 * (measured live via Shizuku: extraction thread at ~100% CPU on a big core
 * while the network cache sat idle); liblzma's C decoder is an order of
 * magnitude faster. Any failure to load/use it falls back to the Java path.
 */
object NativeLzma {

    // liblzma filter IDs (lzma/filter.h)
    const val FILTER_X86 = 0x04L
    const val FILTER_POWERPC = 0x05L
    const val FILTER_IA64 = 0x06L
    const val FILTER_ARM = 0x07L
    const val FILTER_ARMTHUMB = 0x08L
    const val FILTER_SPARC = 0x09L
    const val FILTER_DELTA = 0x03L
    const val FILTER_LZMA1 = 0x4000_0000_0000_0001L
    const val FILTER_LZMA2 = 0x21L

    @Volatile private var loadTried = false
    @Volatile var available = false
        private set

    /** Why the native .7z path last declined (diagnostics/tests). */
    @Volatile var lastFailure: String? = null
        internal set

    /** Streams successfully created so far (diagnostics/tests: proves the native path engages). */
    @Volatile var decodeStreamsCreated = 0
        internal set

    fun ensureLoaded(): Boolean {
        if (loadTried) return available
        synchronized(this) {
            if (loadTried) return available
            loadTried = true
            available = try {
                System.loadLibrary("zipstreamlzma")
                true
            } catch (e: UnsatisfiedLinkError) {
                // Unit tests on the host JVM: load the host build if present.
                val hostPath = System.getenv("ZIPSTREAM_LZMA_SO")
                    ?: System.getProperty("zipstream.lzma.so")
                if (hostPath != null) {
                    runCatching { System.load(hostPath) }.isSuccess
                } else false
            } catch (e: Throwable) {
                false
            }
        }
        return available
    }

    external fun nativeCreate(filterIds: LongArray, filterProps: Array<ByteArray>): Long
    external fun nativeFill(
        handle: Long, input: InputStream, scratch: ByteArray,
        out: ByteArray, off: Int, len: Int,
    ): Int
    external fun nativeDestroy(handle: Long)
}

/** InputStream decoding [input] through liblzma with the given filter chain (liblzma encoding order: pre-filters first, LZMA last). */
class NativeLzmaInputStream(
    private val input: InputStream,
    filters: List<Pair<Long, ByteArray>>,
) : InputStream() {

    private var handle: Long = NativeLzma.nativeCreate(
        LongArray(filters.size) { filters[it].first },
        Array(filters.size) { filters[it].second },
    )
    private val scratch = ByteArray(64 * 1024)
    private var closed = false

    init {
        if (handle == 0L) throw IOException("native LZMA decoder init failed")
        NativeLzma.decodeStreamsCreated++
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) throw IOException("closed")
        if (len == 0) return 0
        val rc = NativeLzma.nativeFill(handle, input, scratch, b, off, len)
        return when {
            rc >= 0 -> rc
            rc == -1 -> -1
            rc == -2000 -> throw IOException("truncated LZMA stream")
            else -> throw IOException("native LZMA error ${-(rc + 1000)}")
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
    }

    override fun close() {
        if (!closed) {
            closed = true
            NativeLzma.nativeDestroy(handle)
            handle = 0
        }
    }
}
