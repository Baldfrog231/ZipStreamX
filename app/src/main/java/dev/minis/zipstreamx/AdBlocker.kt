package dev.minis.zipstreamx

import android.content.Context
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/** Tiny host-suffix based ad/tracker blocker backed by assets/adhosts.txt. */
object AdBlocker {

    private var hosts: Set<String> = emptySet()

    fun init(context: Context) {
        if (hosts.isNotEmpty()) return
        hosts = context.assets.open("adhosts.txt").bufferedReader().useLines { lines ->
            lines.map { it.trim().lowercase() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toSet()
        }
    }

    fun shouldBlock(url: String, knownHosts: Set<String> = hosts): Boolean {
        val host = hostOf(url) ?: return false
        return isBlockedHost(host, knownHosts)
    }

    fun isBlockedHost(host: String, knownHosts: Set<String> = hosts): Boolean {
        var candidate = host.lowercase()
        while (true) {
            if (candidate in knownHosts) return true
            val dot = candidate.indexOf('.')
            if (dot < 0) return false
            candidate = candidate.substring(dot + 1)
        }
    }

    /** Pure host extraction (no Android Uri) so this is unit-testable on the JVM. */
    fun hostOf(url: String): String? {
        var s = url.substringAfter("://", url)
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.substringAfterLast('@').substringBefore(':') // userinfo and port
        return s.lowercase().ifBlank { null }
    }

    fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
}
