package dev.minis.zipstreamx

import org.junit.Assume.assumeTrue
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Native liblzma decode checks. Skipped when the host build of the library
 * isn't available (set env ZIPSTREAM_LZMA_SO to libzipstreamlzma.so to run).
 */
class NativeLzmaTest {

    @Before fun nativeAvailable() {
        assumeTrue("native lib unavailable", NativeLzma.ensureLoaded())
    }

    @Test fun rawLzma2BcjDeltaStream() {
        val packed = resourceBytes("raw-lzma2-bcj-delta.bin")
        val expected = resourceBytes("raw-expected.bin")
        // Python generated with filters [DELTA dist=4, X86 BCJ, LZMA2 dict=1MiB].
        // liblzma takes the chain in encoding order (pre-filters first, LZMA last).
        val filters = listOf(
            NativeLzma.FILTER_DELTA to byteArrayOf(3), // dist-1 = 3
            NativeLzma.FILTER_X86 to ByteArray(0),
            NativeLzma.FILTER_LZMA2 to byteArrayOf(16), // dict-size code for 1 MiB
        )
        val decoded = NativeLzmaInputStream(ByteArrayInputStream(packed), filters)
            .use { it.readBytes() }
        assertArrayEquals(expected, decoded)
    }

    @Test fun sevenZEndToEndViaHttp() {
        val archiveBytes = resourceBytes("native-test.7z")
        val server = ServerSocket(0)
        val port = server.localPort
        val acceptThread = thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = try { server.accept() } catch (e: Exception) { break }
                thread(isDaemon = true) {
                    sock.use { s ->
                        s.soTimeout = 10000
                        val input = s.getInputStream()
                        val header = StringBuilder()
                        while (!header.endsWith("\r\n\r\n") && header.length < 8192) {
                            val b = input.read()
                            if (b < 0) break
                            header.append(b.toChar())
                        }
                        val size = archiveBytes.size.toLong()
                        val m = Regex("""bytes=(\d+)-(\d*)""").find(header)
                        val out = s.getOutputStream()
                        if (m == null) {
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: $size\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(archiveBytes)
                        } else {
                            val from = m.groupValues[1].toLong()
                            val to = m.groupValues[2].toLongOrNull()?.let { minOf(it, size - 1) } ?: (size - 1)
                            val len = (to - from + 1).toInt()
                            out.write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $from-$to/$size\r\n" +
                                "Content-Type: application/octet-stream\r\nContent-Length: $len\r\nConnection: close\r\n\r\n").toByteArray())
                            out.write(archiveBytes.copyOfRange(from.toInt(), (to + 1).toInt()))
                        }
                        out.flush()
                    }
                }
            }
        }
        val outputs = HashMap<String, ByteArrayOutputStream>()
        val errors = mutableListOf<String>()
        val streamsBefore = NativeLzma.decodeStreamsCreated
        try {
            val cacheDir = createTempDir()
            val callbacks = object : ArchiveEngine.Callbacks {
                override fun onEntryStarted(name: String, size: Long) {}
                override fun onEntryProgress(name: String, written: Long, size: Long) {}
                override fun onEntryFinished(name: String) {}
                override fun onEntrySkipped(name: String) {}
                override fun onEntryFailed(name: String, reason: String, kind: ErrorKind) {
                    errors += "$name: $reason"
                }
                override fun onError(message: String) { errors += message }
                override fun isCancelled() = false
            }
            val engine = ArchiveEngine(
                urls = listOf("http://127.0.0.1:$port/native-test.7z"),
                cacheDir = cacheDir,
                sinkFactory = { name, _ -> ByteArrayOutputStream().also { outputs[name] = it } },
                callbacks = callbacks,
                options = DownloadOptions(connections = 4),
            )
            engine.run()
        } finally {
            server.close()
            acceptThread.join(2000)
        }
        assertEquals("engine errors: $errors", emptyList<String>(), errors)
        // The native path (not the pure-Java fallback) must have decoded this archive.
        org.junit.Assert.assertTrue(
            "native decoder was not used (lastFailure=${NativeLzma.lastFailure})",
            NativeLzma.decodeStreamsCreated > streamsBefore,
        )
        val hello = ("Hello native 7z world!\n").repeat(2000).toByteArray()
        val data = ByteArray(256 * 800) { (it and 0xFF).toByte() }
        assertArrayEquals(hello, outputs["fixture/hello.txt"]?.toByteArray())
        assertArrayEquals(data, outputs["fixture/sub/data.bin"]?.toByteArray())
    }

    private fun resourceBytes(name: String): ByteArray =
        javaClass.getResourceAsStream("/native/$name")!!.readBytes()
}
