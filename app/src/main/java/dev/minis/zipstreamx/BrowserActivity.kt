package dev.minis.zipstreamx

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.os.Message
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import dev.minis.zipstreamx.databinding.ActivityBrowserBinding
import dev.minis.zipstreamx.databinding.DialogDownloadConfirmBinding

/**
 * In-app browser with a basic ad blocker. The ‹ button goes back to the previous
 * page (e.g. the original site after a redirect), so the user can still reach the
 * real download link. Downloads are handed to the streaming extractor.
 */
class BrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBrowserBinding
    private var adblockEnabled = true

    /** Pages the user deliberately navigated from — Back returns here, skipping redirect/ad hops. */
    private val backStack = BackStack()

    /** Last page the user actually chose to land on (never an ad/redirect hop). */
    private var userPage: String? = null

    /** True while the current load chain was started deliberately (tap, address bar, Back). */
    private var navFromUser = false

    /** User page already retried by Back and immediately redirected away from again (anti-loop). */
    private var backFallbackFor: String? = null

    /** Pending download confirmation; while shown, further (automatic) download triggers are ignored. */
    private var downloadDialog: Dialog? = null

    /** Exact return point: scroll offset per user page, restored when Back lands there again. */
    private val scrollPositions = HashMap<String, Int>()
    private var pendingRestoreUrl: String? = null
    private var pendingRestoreY = 0
    private var lastBlockedToastMs = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBrowserBinding.inflate(layoutInflater)
        setContentView(binding.root)
        AdBlocker.init(this)

        val web = binding.webView
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // We handle onCreateWindow ourselves so pop-ups can be vetted/blocked.
            setSupportMultipleWindows(true)
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            userAgentString = userAgentString + " ZipStreamX/1.0"
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (adblockEnabled && AdBlocker.shouldBlock(request.url.toString())) AdBlocker.emptyResponse() else null

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
                    // Same-window pop-ups/redirects to ad hosts: consume the navigation
                    // and stay on the current page instead of being dragged away.
                    if (adblockEnabled && AdBlocker.shouldBlock(uri.toString())) return true
                    // Direct archive link tapped by the user: WebView would try to
                    // render/download it itself (bytes flow, nothing lands in the
                    // queue). Route it to the extractor instead.
                    val path = uri.path?.lowercase().orEmpty()
                    if (request.hasGesture() && listOf(".zip", ".7z", ".rar").any(path::endsWith)) {
                        startBrowserDownload(uri.toString(), view.settings.userAgentString)
                        return true
                    }
                    // Only a genuine tap counts as user history. Timer/JS pop-under
                    // redirects fire after the page has settled too, so "settled" must
                    // NOT count — that loops Back between the pop-under landing page
                    // and its registration redirect. The page recorded is the last
                    // *user* page, never the current (possibly ad-hop) view.url.
                    // Stronger redirect blocker: a settled page timer/script-redirecting
                    // cross-host (pop-under) is consumed here, so the current page — and
                    // the exact scroll point on it — stays put instead of being replaced.
                    val decision = RedirectGuard.decide(
                        currentHost = AdBlocker.hostOf(view.url ?: userPage.orEmpty()),
                        targetHost = AdBlocker.hostOf(uri.toString()),
                        hasGesture = request.hasGesture(),
                        inUserChain = navFromUser,
                    )
                    if (decision == RedirectGuard.Decision.BLOCK) {
                        val now = System.currentTimeMillis()
                        if (now - lastBlockedToastMs > 3000) {
                            lastBlockedToastMs = now
                            Toast.makeText(this@BrowserActivity, "Blocked unwanted redirect", Toast.LENGTH_SHORT).show()
                        }
                        return true
                    }
                    if (request.hasGesture()) deliberateNavigation(uri.toString())
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (e: ActivityNotFoundException) {
                    true
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if (url != "about:blank") binding.addressBar.setText(url)
                updateNav()
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (url != "about:blank") binding.addressBar.setText(url)
                // Only a deliberately-started load chain earns "user page" status;
                // redirect hops that end an undesired chain don't overwrite it.
                // (Blocked pop-unders never load, so the user page is unchanged.)
                if (navFromUser && url != "about:blank") {
                    userPage = url
                    navFromUser = false
                }
                // Back landed on a remembered page: restore its exact scroll point.
                // Retry after layout settles, since content height may still grow.
                if (pendingRestoreUrl == url) {
                    val y = pendingRestoreY
                    pendingRestoreUrl = null
                    view.post {
                        view.scrollTo(0, y)
                        view.postDelayed({ view.scrollTo(0, y) }, 300)
                    }
                }
                updateNav()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                binding.progress.progress = newProgress
                binding.progress.isVisible = newProgress < 100
            }

            /**
             * Pop-up (window.open / target=_blank) gate. Script-fired pop-ups and dialogs
             * are denied outright. A user-gesture window is vetted in a throwaway WebView:
             * ad hosts die there; anything else is loaded in the main view instead, so
             * legitimate "open download in new tab" links still work in our single window.
             */
            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?,
            ): Boolean {
                if (resultMsg?.obj !is WebView.WebViewTransport) return false
                if (isDialog || !isUserGesture) return false
                val main = binding.webView
                val popup = WebView(this@BrowserActivity)
                popup.settings.javaScriptEnabled = true
                // Attachment responses in the pop-up fire here, not in
                // shouldOverrideUrlLoading — without a listener they vanish.
                popup.setDownloadListener { url, userAgent, _, _, contentLength ->
                    startBrowserDownload(url, userAgent, contentLength)
                    popup.post { popup.destroy() }
                }
                popup.webViewClient = object : WebViewClient() {
                    private var handled = false

                    override fun shouldOverrideUrlLoading(
                        v: WebView, request: WebResourceRequest,
                    ): Boolean {
                        if (handled) return true // consume; popup is being retired
                        handled = true
                        val url = request.url.toString()
                        // First navigation of the pop-up decides its fate. Ad hosts die
                        // here; anything else loads in the main view (single-window
                        // emulation of a new tab). The throwaway view is always retired.
                        if (!(adblockEnabled && AdBlocker.shouldBlock(url))) {
                            deliberateNavigation(url)
                            main.loadUrl(url)
                        }
                        v.post { v.destroy() }
                        return true
                    }

                    override fun onPageFinished(v: WebView, url: String?) {
                        if (!handled) {
                            handled = true
                            v.destroy()
                        }
                    }
                }
                val transport = resultMsg.obj as WebView.WebViewTransport
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }

        web.setDownloadListener { url, userAgent, _, _, contentLength ->
            startBrowserDownload(url, userAgent, contentLength)
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.backButton.setOnClickListener { goBack() }
        binding.forwardButton.setOnClickListener { if (web.canGoForward()) web.goForward() }
        binding.reloadButton.setOnClickListener { web.reload() }

        adblockEnabled = Prefs.adblockEnabled
        updateAdblockButton()
        binding.adblockButton.setOnClickListener {
            adblockEnabled = !adblockEnabled
            Prefs.adblockEnabled = adblockEnabled
            updateAdblockButton()
            Toast.makeText(
                this,
                if (adblockEnabled) "Ad blocker on" else "Ad blocker off",
                Toast.LENGTH_SHORT,
            ).show()
            web.reload()
        }

        binding.addressBar.setOnEditorActionListener { _, actionId, event ->
            val go = actionId == EditorInfo.IME_ACTION_GO ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (go) {
                loadFromAddressBar()
                true
            } else false
        }

        binding.goButton.setOnClickListener { loadFromAddressBar() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })

        val initial = intent.getStringExtra("url")?.takeIf { it.startsWith("http") }
        if (initial != null) {
            navFromUser = true
            web.loadUrl(initial)
        } else {
            // Blank start: focus the URL bar so a link can be pasted right away.
            web.loadUrl("about:blank")
            binding.addressBar.post {
                binding.addressBar.requestFocus()
                getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    ?.showSoftInput(binding.addressBar, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    /**
     * A browser download was triggered (tap, pop-up, or a page firing one on its
     * own): never start it automatically. Ask first — "Download" hands it to the
     * queue with this browser's cookie/UA (which many hosts require), "Return"
     * just dismisses and leaves the current page exactly as it is. While the
     * dialog is up, further triggers are ignored so a page can't stack prompts.
     */
    private fun startBrowserDownload(url: String, userAgent: String?, contentLength: Long = -1) {
        if (url.startsWith("data:") || url.startsWith("blob:")) {
            Toast.makeText(this, "This link cannot be downloaded", Toast.LENGTH_SHORT).show()
            return
        }
        if (downloadDialog?.isShowing == true) return
        val uri = android.net.Uri.parse(url)
        val fileName = uri.lastPathSegment?.let { android.net.Uri.decode(it) }
            ?.takeIf { it.isNotBlank() }
            ?: url.substringBefore('?').substringBefore('#').substringAfterLast('/').ifBlank { url }
        // Capture now: cookies/UA must be the ones this trigger arrived with.
        val cookie = CookieManager.getInstance().getCookie(url)
        // App-styled card dialog. Displayed name/source are capped at 20 chars
        // (+ "...") so a long URL/filename can't take over the prompt.
        val b = DialogDownloadConfirmBinding.inflate(layoutInflater)
        b.dialogFileName.text = ProgressFormat.truncate20(fileName)
        val source = uri.host?.takeIf { it.isNotBlank() } ?: url
        b.dialogSource.text = "From ${ProgressFormat.truncate20(source)}"
        if (contentLength > 0) {
            b.dialogSize.visibility = View.VISIBLE
            b.dialogSize.text = "Size ${ProgressFormat.formatBytes(contentLength)}"
        }
        val dialog = Dialog(this).apply {
            setContentView(b.root)
            window?.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
        }
        b.dialogDownload.setOnClickListener {
            dialog.dismiss()
            Toast.makeText(this, "Downloading $fileName", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("url", url)
                    .putExtra("auto_download", true)
                    .putExtra("cookie", cookie)
                    .putExtra("user_agent", userAgent)
            )
        }
        // Return: refuse this download only — no navigation, page stays open.
        b.dialogReturn.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { if (downloadDialog === dialog) downloadDialog = null }
        downloadDialog = dialog
        dialog.show()
    }

    private fun updateAdblockButton() {
        binding.adblockButton.alpha = if (adblockEnabled) 1f else 0.35f
    }

    /**
     * The user is deliberately going to [toUrl]: remember the last *user* page (never
     * whatever ad/redirect hop is currently showing) so Back can return to it, and
     * mark the resulting load chain as user-started.
     */
    /** Remembers where on the current user page the user had scrolled to. */
    private fun saveScrollForUserPage() {
        val page = userPage ?: return
        scrollPositions[page] = binding.webView.scrollY
        if (scrollPositions.size > 50) scrollPositions.keys.firstOrNull()?.let { scrollPositions.remove(it) }
    }

    private fun deliberateNavigation(toUrl: String) {
        saveScrollForUserPage()
        navFromUser = true
        backFallbackFor = null
        // Only ever record leaving a *user* page; if none is known yet, Back's
        // user-page fallback (below) still covers the initial-load chain.
        val from = userPage
        if (from != null && from != toUrl) backStack.push(from)
    }

    private fun loadFromAddressBar() {
        var text = binding.addressBar.text.toString().trim()
        if (text.isEmpty()) return
        if (!text.contains("://")) text = "https://$text"
        deliberateNavigation(text)
        binding.webView.loadUrl(text)
    }

    private fun goBack() {
        // 1) Our stack (only deliberately-left user pages).
        // 2) The last user page itself, if a redirect chain dragged us away from it
        //    (covers chains starting before any tap was recorded, and WebView history
        //    overwritten by redirects where canGoBack() is false).
        // 3) WebView history, then exit.
        val target = backStack.pop()
        val user = userPage
        when {
            target != null -> {
                navFromUser = true
                pendingRestoreUrl = target
                pendingRestoreY = scrollPositions[target] ?: 0
                binding.webView.loadUrl(target)
            }
            // Anti-loop: if we already fell back to this user page and it immediately
            // redirected away again (pop-under landing -> registration), don't reload
            // it forever — exit instead. WebView history here is just the loop entries.
            user != null && user == backFallbackFor && user != binding.webView.url -> finish()
            user != null && user != binding.webView.url -> {
                backFallbackFor = user
                navFromUser = true
                pendingRestoreUrl = user
                pendingRestoreY = scrollPositions[user] ?: 0
                binding.webView.loadUrl(user)
            }
            binding.webView.canGoBack() -> binding.webView.goBack()
            else -> finish()
        }
        updateNav()
    }

    private fun updateNav() {
        val user = userPage
        binding.backButton.isEnabled = backStack.isNotEmpty() ||
            (user != null && user != binding.webView.url) ||
            binding.webView.canGoBack()
        binding.forwardButton.isEnabled = binding.webView.canGoForward()
    }

    override fun onDestroy() {
        downloadDialog?.dismiss()
        downloadDialog = null
        super.onDestroy()
    }

    override fun onPause() {
        saveScrollForUserPage()
        super.onPause()
        binding.webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
    }
}
