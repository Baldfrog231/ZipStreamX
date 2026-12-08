package dev.minis.zipstreamx

import android.content.Context
import android.net.Uri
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
        android.util.Log.d("AdBlocker", "init: ${hosts.size} hosts")
    }

    fun shouldBlock(url: String): Boolean {
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase() ?: return false
        var candidate = host
        while (true) {
            if (candidate in hosts) {
                android.util.Log.d("AdBlocker", "blocked $url")
                return true
            }
            val dot = candidate.indexOf('.')
            if (dot < 0) return false
            candidate = candidate.substring(dot + 1)
        }
    }

    fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
}
