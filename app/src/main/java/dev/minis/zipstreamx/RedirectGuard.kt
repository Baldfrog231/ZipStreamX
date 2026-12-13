package dev.minis.zipstreamx

/**
 * Decides whether a main-frame http(s) navigation may proceed.
 *
 * The hijack pattern this stops: a settled page's timer/script redirects the
 * whole WebView to an unrelated host (pop-under). Genuine taps and redirect
 * chains that belong to a tap/address-bar/Back load are allowed, as are
 * same-host refreshes after settling; a non-gesture cross-host navigation
 * outside such a chain is blocked, leaving the current page — and the exact
 * scroll position on it — untouched.
 */
object RedirectGuard {

    enum class Decision { ALLOW, BLOCK }

    fun decide(
        currentHost: String?,
        targetHost: String?,
        hasGesture: Boolean,
        inUserChain: Boolean,
    ): Decision {
        if (targetHost.isNullOrBlank()) return Decision.ALLOW
        if (hasGesture || inUserChain) return Decision.ALLOW
        val current = currentHost?.let(::normalize)
        val target = normalize(targetHost)
        return if (current != null && current == target) Decision.ALLOW else Decision.BLOCK
    }

    /** www.example.com and example.com count as the same site for this check. */
    fun normalize(host: String): String =
        host.lowercase().removePrefix("www.")
}
