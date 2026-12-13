package dev.minis.zipstreamx

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressFormatTest {
    @Test fun bytes() {
        assertEquals("0 B", ProgressFormat.formatBytes(0))
        assertEquals("512 B", ProgressFormat.formatBytes(512))
        assertEquals("1.5 KiB", ProgressFormat.formatBytes(1536))
        assertEquals("2.0 MiB", ProgressFormat.formatBytes(2L * 1024 * 1024))
        assertEquals("1.0 GiB", ProgressFormat.formatBytes(1024L * 1024 * 1024))
    }

    @Test fun durations() {
        assertEquals("—", ProgressFormat.formatDuration(0))
        assertEquals("0:45", ProgressFormat.formatDuration(45))
        assertEquals("2:30", ProgressFormat.formatDuration(150))
        assertEquals("1:05:00", ProgressFormat.formatDuration(3900))
    }

    @Test fun speedWindow() {
        val t = SpeedTracker(windowMs = 3000)
        assertEquals(0L, t.add(0, 0))                    // seeded
        assertEquals(0L, t.add(100_000, 100))            // burst <500ms: no spike
        assertEquals(1_000_000L, t.add(1_000_000, 1000)) // 1MB in first second
        assertEquals(1_000_000L, t.add(3_000_000, 3000)) // steady 1MB/s over the window
        assertEquals(833_333L, t.add(3_500_000, 4000))   // slowed: (3.5-1.0)MB / 3s
        assertEquals(0L, t.speedAt(3_500_000, 10_000))   // stalled 6s: decayed to 0, not frozen
        assertEquals(0L, t.speedAt(3_500_000, 60_000))
    }

    @Test fun truncate20() {
        assertEquals("short.zip", ProgressFormat.truncate20("short.zip"))
        assertEquals("12345678901234567890", ProgressFormat.truncate20("12345678901234567890"))
        assertEquals("12345678901234567890...", ProgressFormat.truncate20("123456789012345678901"))
    }

    @Test fun eta() {
        assertEquals(10L, ProgressFormat.etaSeconds(1000, 100))
        assertEquals(-1L, ProgressFormat.etaSeconds(1000, 0))
        assertEquals(-1L, ProgressFormat.etaSeconds(0, 100))
        assertEquals("—", ProgressFormat.formatSpeed(0))
    }
}
