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

    @Test fun eta() {
        assertEquals(10L, ProgressFormat.etaSeconds(1000, 100))
        assertEquals(-1L, ProgressFormat.etaSeconds(1000, 0))
        assertEquals(-1L, ProgressFormat.etaSeconds(0, 100))
        assertEquals("—", ProgressFormat.formatSpeed(0))
    }
}
