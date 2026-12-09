package dev.minis.zipstreamx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorsTest {
    @Test fun httpKinds() {
        assertEquals(ErrorKind.NOT_FOUND, Errors.kindForHttp(404))
        assertEquals(ErrorKind.NOT_FOUND, Errors.kindForHttp(410))
        assertEquals(ErrorKind.FORBIDDEN, Errors.kindForHttp(403))
        assertEquals(ErrorKind.RATE_LIMITED, Errors.kindForHttp(429))
        assertEquals(ErrorKind.HTTP, Errors.kindForHttp(500))
        assertEquals(ErrorKind.HTTP, Errors.kindForHttp(302))
    }

    @Test fun messageKinds() {
        assertEquals(ErrorKind.CORRUPT, Errors.kindFromMessage("Corrupt file a: CRC mismatch (expected 00, got ff)"))
        assertEquals(ErrorKind.INCOMPLETE, Errors.kindFromMessage("Block 3 failed after 3 attempts: Short block 3: got 1 of 1048576 bytes"))
        assertEquals(ErrorKind.INCOMPLETE, Errors.kindFromMessage("Short read: got 10 of 100 bytes"))
        assertEquals(ErrorKind.NO_SPACE, Errors.kindFromMessage("Not enough free space: needs 2.0 GiB, 1.0 GiB available"))
        assertEquals(ErrorKind.NOT_DIRECT, Errors.kindFromMessage("This link isn't a direct download — it serves a web page"))
        assertEquals(ErrorKind.NOT_DIRECT, Errors.kindFromMessage(
            Errors.notDirectMessage("the server returned a web page (text/html; charset=UTF-8)")))
        assertEquals(ErrorKind.NOT_FOUND, Errors.kindFromMessage("HTTP 404 for https://x/y.zip"))
        assertEquals(ErrorKind.NETWORK, Errors.kindFromMessage("Failed to connect: timeout"))
        assertEquals(null, Errors.kindFromMessage("something odd"))
    }

    @Test fun exceptionKindsAndCodes() {
        val e = DownloadException(ErrorKind.HTTP, "HTTP 503 for range bytes=0-9", 503)
        assertEquals(ErrorKind.HTTP, Errors.kindOf(e))
        assertEquals(503, Errors.httpCodeOf(e))
        val wrapped = RuntimeException("read failed", DownloadException(ErrorKind.CORRUPT, "Bad Content-Range 'bytes 0-1/2'"))
        assertEquals(ErrorKind.CORRUPT, Errors.kindOf(wrapped))
        assertEquals(-1, Errors.httpCodeOf(wrapped))
    }

    @Test fun htmlDetection() {
        assertTrue(Errors.looksLikeHtml("text/html; charset=utf-8", byteArrayOf(1, 2, 3)))
        assertTrue(Errors.looksLikeHtml("application/octet-stream", "<!DOCTYPE html><html><body>x".encodeToByteArray()))
        assertTrue(Errors.looksLikeHtml(null, "  <html lang=en><head>".encodeToByteArray()))
        assertFalse(Errors.looksLikeHtml("application/zip", byteArrayOf(0x50, 0x4B, 3, 4, 0, 0)))
        assertFalse(Errors.looksLikeHtml("application/x-7z-compressed", byteArrayOf(0x37, 0x7A, 0xBC.toByte())))
        assertFalse(Errors.looksLikeHtml("text/plain", "hello world".encodeToByteArray()))
    }

    @Test fun rarErrorKinds() {
        class CrcErrorException(message: String) : Exception(message)
        assertEquals(ErrorKind.CORRUPT, Errors.kindOf(CrcErrorException("failed")))
        assertEquals(ErrorKind.PASSWORD, Errors.kindOf(Exception("password required")))
        assertEquals(ErrorKind.PASSWORD, Errors.kindFromMessage("archive is encrypted"))
        assertEquals(ErrorKind.UNSUPPORTED, Errors.kindFromMessage("dictionary size too large"))
    }

    @Test fun display() {
        assertEquals(
            "✗ a.bin — Incomplete download: got 10 B of 20 B",
            EntryError("a.bin", ErrorKind.INCOMPLETE, "got 10 B of 20 B").display())
        assertEquals("✗ a.bin — Cancelled", EntryError("a.bin", ErrorKind.CANCELLED, "").display())
    }
}
