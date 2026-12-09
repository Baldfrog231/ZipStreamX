package dev.minis.zipstreamx

/**
 * Our own back-history for the browser, independent of WebView's: only pages the
 * user actually navigated to (link taps, address-bar loads) are recorded, so
 * redirect chains and ad pop-ups — which overwrite or bury WebView history —
 * can't trap the user or make Back exit the browser instead of returning.
 */
class BackStack(private val maxSize: Int = 50) {
    private val stack = java.util.ArrayDeque<String>()

    fun push(url: String?) {
        if (url.isNullOrBlank() || url == "about:blank") return
        if (stack.peekLast() == url) return
        stack.addLast(url)
        while (stack.size > maxSize) stack.removeFirst()
    }

    /** Next page Back should go to, or null if there is none. */
    fun pop(): String? = stack.pollLast()

    fun peek(): String? = stack.peekLast()
    fun isNotEmpty(): Boolean = stack.isNotEmpty()
    val size: Int get() = stack.size
}
