package dev.minis.zipstreamx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackStackTest {
    @Test fun pushPopOrder() {
        val s = BackStack()
        s.push("https://a.example/")
        s.push("https://b.example/")
        assertEquals(2, s.size)
        assertEquals("https://b.example/", s.pop())
        assertEquals("https://a.example/", s.pop())
        assertNull(s.pop())
        assertFalse(s.isNotEmpty())
    }

    @Test fun ignoresBlankAndDuplicates() {
        val s = BackStack()
        s.push(null)
        s.push("")
        s.push("about:blank")
        s.push("https://a.example/")
        s.push("https://a.example/") // duplicate of top
        assertEquals(1, s.size)
        assertEquals("https://a.example/", s.peek())
        assertTrue(s.isNotEmpty())
    }

    @Test fun capped() {
        val s = BackStack(maxSize = 3)
        repeat(6) { s.push("https://$it.example/") }
        assertEquals(3, s.size)
        assertEquals("https://5.example/", s.pop())
        assertEquals("https://4.example/", s.pop())
    }
}
