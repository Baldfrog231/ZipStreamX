package dev.minis.zipstreamx

/** Pure formatting helpers for download progress (unit-testable, no Android deps). */
object ProgressFormat {

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble() / 1024
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024; unit++
        }
        return String.format("%.1f %s", value, units[unit])
    }

    /** Display cap: anything over 20 chars is shown as its first 20 chars + "...". */
    fun truncate20(text: String): String =
        if (text.length <= 20) text else text.take(20) + "..."

    /** Speed as bytes/sec, e.g. "12.3 MB/s" (bytes shown decimal-style label via MiB). */
    fun formatSpeed(bytesPerSecond: Long): String =
        if (bytesPerSecond <= 0) "—" else "${formatBytes(bytesPerSecond)}/s"

    /** "45s", "2:30", "1:05:00". Negative/zero -> "—". */
    fun formatDuration(totalSeconds: Long): String {
        if (totalSeconds <= 0) return "—"
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /** ETA seconds, or -1 when it can't be estimated yet. */
    fun etaSeconds(remainingBytes: Long, speedBps: Long): Long =
        if (remainingBytes <= 0 || speedBps <= 0) -1 else remainingBytes / speedBps
}

/**
 * Sliding-window speed: (bytes added over the last [windowMs]) / (that span).
 * Unlike a per-event EMA it isn't skewed by irregular report timing, and via
 * [speedAt] it decays to 0 when progress stalls instead of freezing.
 * All times are caller-supplied monotonic ms (nanoTime-based in production).
 */
class SpeedTracker(private val windowMs: Long = 3000) {
    private val samples = ArrayDeque<Pair<Long, Long>>() // (timeMs, cumulativeBytes)

    @Synchronized
    fun add(cumulativeBytes: Long, nowMs: Long): Long {
        samples.addLast(nowMs to cumulativeBytes)
        prune(nowMs)
        return rate(cumulativeBytes, nowMs)
    }

    /** Current windowed speed without new bytes (call periodically while running). */
    @Synchronized
    fun speedAt(cumulativeBytes: Long, nowMs: Long): Long {
        prune(nowMs)
        return rate(cumulativeBytes, nowMs)
    }

    // Keep all samples inside the window plus the newest one at/before its start (the anchor).
    private fun prune(nowMs: Long) {
        val cutoff = nowMs - windowMs
        while (samples.size >= 2 && samples[1].first <= cutoff) samples.removeFirst()
    }

    private fun rate(cumulativeBytes: Long, nowMs: Long): Long {
        val first = samples.firstOrNull() ?: return 0
        val dt = nowMs - first.first
        if (dt < 500) return 0 // too early: a single burst would read as a huge spike
        val delta = cumulativeBytes - first.second
        return if (delta <= 0) 0 else delta * 1000 / dt
    }
}
