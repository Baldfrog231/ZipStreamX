package dev.minis.zipstreamx

import android.content.Context
import android.content.SharedPreferences

/** App settings backed by SharedPreferences. */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        if (!::sp.isInitialized) {
            sp = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        }
    }

    /** "system" | "light" | "dark" */
    var theme: String
        get() = sp.getString("theme", "system") ?: "system"
        set(value) { sp.edit().putString("theme", value).apply() }

    var simultaneousDownloads: Int
        get() = sp.getInt("simultaneous", 1)
        set(value) { sp.edit().putInt("simultaneous", value).apply() }

    var parallelConnections: Int
        get() = sp.getInt("connections", 4)
        set(value) { sp.edit().putInt("connections", value).apply() }

    var avoidRateLimits: Boolean
        get() = sp.getBoolean("avoid_rate_limits", true)
        set(value) { sp.edit().putBoolean("avoid_rate_limits", value).apply() }

    var wifiOnly: Boolean
        get() = sp.getBoolean("wifi_only", false)
        set(value) { sp.edit().putBoolean("wifi_only", value).apply() }

    var checkFreeSpace: Boolean
        get() = sp.getBoolean("check_space", true)
        set(value) { sp.edit().putBoolean("check_space", value).apply() }

    var skipExisting: Boolean
        get() = sp.getBoolean("skip_existing", true)
        set(value) { sp.edit().putBoolean("skip_existing", value).apply() }

    /** Comma separated name fragments, e.g. ".rpf, dlc". */
    var onlyFiles: String
        get() = sp.getString("only_files", "") ?: ""
        set(value) { sp.edit().putString("only_files", value).apply() }

    /** Extra HTTP headers, one "Name: value" per line. */
    var customHeaders: String
        get() = sp.getString("custom_headers", "") ?: ""
        set(value) { sp.edit().putString("custom_headers", value).apply() }

    var chooseFiles: Boolean
        get() = sp.getBoolean("choose_files", false)
        set(value) { sp.edit().putBoolean("choose_files", value).apply() }

    var adblockEnabled: Boolean
        get() = sp.getBoolean("adblock_enabled", true)
        set(value) { sp.edit().putBoolean("adblock_enabled", value).apply() }

    /** JSON array of finished queue jobs. */
    var history: String
        get() = sp.getString("history", "[]") ?: "[]"
        set(value) { sp.edit().putString("history", value).apply() }

    fun parseHeaders(): Map<String, String> =
        customHeaders.lines()
            .mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx <= 0) null
                else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .filter { it.first.isNotEmpty() }
            .toMap()

    fun parseOnlyFiles(): List<String> =
        onlyFiles.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
}
