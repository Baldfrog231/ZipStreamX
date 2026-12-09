package dev.minis.zipstreamx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import kotlin.concurrent.thread

class HttpChannelTest {

    /** Server replies 200 text/html, chunked (no Content-Length), ignoring Range —
     *  exactly what a landing page like learningcontainer.com/sample-zip-files does. */
    @Test fun htmlPageWithoutLengthIsNotDirect() {
        val body = "<!DOCTYPE html><html><head><title>Sample ZIP files</title></head><body>links</body></html>"
        val server = ServerSocket(0)
        val port = server.localPort
        val t = thread(isDaemon = true) {
            server.use { srv ->
                val sock = srv.accept()
                sock.soTimeout = 5000
                // consume request headers
                val input = sock.getInputStream()
                val header = StringBuilder()
                while (!header.endsWith("\r\n\r\n") && header.length < 8192) {
                    val b = input.read()
                    if (b < 0) break
                    header.append(b.toChar())
                }
                val chunk = body.toByteArray(Charsets.UTF_8)
                val resp = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: text/html; charset=UTF-8\r\n")
                    append("Transfer-Encoding: chunked\r\n")
                    append("Connection: close\r\n\r\n")
                    append(chunk.size.toString(16)).append("\r\n")
                    append(body).append("\r\n0\r\n\r\n")
                }
                sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                sock.getOutputStream().flush()
                sock.close()
            }
        }
        val cache = File.createTempFile("probe", ".bin")
        try {
            HttpRandomAccessChannel("http://127.0.0.1:$port/sample-zip-files/", cache).close()
            fail("expected DownloadException for HTML page")
        } catch (e: DownloadException) {
            assertEquals(ErrorKind.NOT_DIRECT, e.kind)
            assertTrue(e.message!!.contains("not a direct download"))
            assertTrue(e.message!!.contains("built-in browser"))
        } finally {
            cache.delete()
            t.join(5000)
        }
    }
}
