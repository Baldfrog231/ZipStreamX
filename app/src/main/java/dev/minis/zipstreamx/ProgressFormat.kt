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
