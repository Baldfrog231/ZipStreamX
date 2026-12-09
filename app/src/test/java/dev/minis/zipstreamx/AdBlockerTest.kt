package dev.minis.zipstreamx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdBlockerTest {
    private val hosts = setOf("doubleclick.net", "exoclick.com", "popads.net")

    @Test fun hostOf() {
        assertEquals("www.example.com", AdBlocker.hostOf("https://www.example.com/path?q=1#frag"))
        assertEquals("a.b.com", AdBlocker.hostOf("http://user:pass@a.b.com:8080/x"))
        assertEquals("example.com", AdBlocker.hostOf("example.com/no-scheme"))
        assertEquals(null, AdBlocker.hostOf("https:///no-host"))
    }

    @Test fun suffixBlocking() {
        assertTrue(AdBlocker.shouldBlock("https://doubleclick.net/ad.js", hosts))
        assertTrue(AdBlocker.shouldBlock("https://sub.exoclick.com/popunder", hosts))
        assertTrue(AdBlocker.shouldBlock("https://deep.sub.popads.net/x", hosts))
        assertFalse(AdBlocker.shouldBlock("https://example.com/download.zip", hosts))
        assertFalse(AdBlocker.shouldBlock("https://notdoubleclick.net/ad.js", hosts))
        assertFalse(AdBlocker.shouldBlock("https://doubleclick.net.evil.com/ad.js", hosts))
    }
}
