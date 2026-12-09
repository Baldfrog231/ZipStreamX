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
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import dev.minis.zipstreamx.databinding.ActivityBrowserBinding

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
                    // Only a genuine tap counts as user history. Timer/JS pop-under
                    // redirects fire after the page has settled too, so "settled" must
                    // NOT count — that loops Back between the pop-under landing page
                    // and its registration redirect. The page recorded is the last
                    // *user* page, never the current (possibly ad-hop) view.url.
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
                if (navFromUser && url != "about:blank") {
                    userPage = url
                    navFromUser = false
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

        web.setDownloadListener { url, _, _, _, _ ->
            if (url.startsWith("data:") || url.startsWith("blob:")) {
                Toast.makeText(this, "This link cannot be downloaded", Toast.LENGTH_SHORT).show()
                return@setDownloadListener
            }
            val cookie = CookieManager.getInstance().getCookie(url)
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("url", url)
                    .putExtra("cookie", cookie)
            )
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

    private fun updateAdblockButton() {
        binding.adblockButton.alpha = if (adblockEnabled) 1f else 0.35f
    }

    /**
     * The user is deliberately going to [toUrl]: remember the last *user* page (never
     * whatever ad/redirect hop is currently showing) so Back can return to it, and
     * mark the resulting load chain as user-started.
     */
    private fun deliberateNavigation(toUrl: String) {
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
                binding.webView.loadUrl(target)
            }
            // Anti-loop: if we already fell back to this user page and it immediately
            // redirected away again (pop-under landing -> registration), don't reload
            // it forever — exit instead. WebView history here is just the loop entries.
            user != null && user == backFallbackFor && user != binding.webView.url -> finish()
            user != null && user != binding.webView.url -> {
                backFallbackFor = user
                navFromUser = true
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

    override fun onPause() {
        super.onPause()
        binding.webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
    }
}
