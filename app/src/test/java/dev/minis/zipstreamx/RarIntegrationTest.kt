package dev.minis.zipstreamx

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import kotlin.concurrent.thread

class RarIntegrationTest {

    private data class Fixture(
        val file: String,
        val names: List<String>,
        val sizes: List<Long>,
        val firstEntry: String,
    )

    private val fixtures = listOf(
        Fixture("test.rar", listOf("foo/bar.txt"), listOf(4L), "baz\n"),
        Fixture("rar5.rar", listOf("FILE1.TXT", "FILE2.TXT"), listOf(7L, 7L), "file1\r\n"),
    )

    @Test fun listsAndExtractsOverHttpRanges() {
        for (fixture in fixtures) {
            val bytes = javaClass.getResourceAsStream("/rar/${fixture.file}")!!.readBytes()
            withRangeServer(bytes) { url ->
                val cache = File.createTempFile("rar-range", ".bin")
                try {
                    val channel = HttpRandomAccessChannel(url, cache, connections = 2)
                    RarSupport.open(channel).use { archive ->
                        val headers = archive.fileHeaders.filter { !it.isDirectory }
                        assertEquals(fixture.names, headers.map { it.fileName.replace('\\', '/') })
                        assertEquals(fixture.sizes, headers.map { it.fullUnpackSize })
                        val out = ByteArrayOutputStream()
                        archive.getInputStream(headers.first()).use { it.copyTo(out) }
                        assertArrayEquals(
                            fixture.firstEntry.toByteArray(StandardCharsets.UTF_8), out.toByteArray())
                    }
                    channel.close()
                } finally {
                    cache.delete()
                }
            }
        }
    }

    /** Minimal Range-capable HTTP server; one request per connection, like a real range host. */
    private fun withRangeServer(body: ByteArray, block: (String) -> Unit) {
        val server = ServerSocket(0)
        val acceptor = thread(isDaemon = true) {
            server.use { srv ->
                while (true) {
                    val sock = try {
                        srv.accept()
                    } catch (e: Exception) {
                        break
                    }
                    thread(isDaemon = true) {
                        sock.use { s ->
                            s.soTimeout = 10_000
                            val input = s.getInputStream()
                            val output = s.getOutputStream()
                            val header = StringBuilder()
                            while (!header.endsWith("\r\n\r\n") && header.length < 8192) {
                                val b = input.read()
                                if (b < 0) break
                                header.append(b.toChar())
                            }
                            val match = Regex("""Range:\s*bytes=(\d+)-(\d*)""", RegexOption.IGNORE_CASE)
                                .find(header.toString())
                            if (match == null) {
                                output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n")
                                    .toByteArray(StandardCharsets.US_ASCII))
                                output.write(body)
                            } else {
                                val start = match.groupValues[1].toLong()
                                val rawEnd = match.groupValues[2]
                                val end = if (rawEnd.isEmpty()) body.size - 1L
                                    else minOf(rawEnd.toLong(), body.size - 1L)
                                val slice = body.copyOfRange(start.toInt(), (end + 1).toInt())
                                output.write(("HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Type: application/octet-stream\r\n" +
                                    "Content-Range: bytes $start-$end/${body.size}\r\n" +
                                    "Content-Length: ${slice.size}\r\nConnection: close\r\n\r\n")
                                    .toByteArray(StandardCharsets.US_ASCII))
                                output.write(slice)
                            }
                            output.flush()
                        }
                    }
                }
            }
        }
        try {
            block("http://127.0.0.1:${server.localPort}/archive.rar")
        } finally {
            server.close()
            acceptor.join(5_000)
        }
    }
}
