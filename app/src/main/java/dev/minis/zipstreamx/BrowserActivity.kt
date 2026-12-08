package dev.minis.zipstreamx

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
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
                if (scheme == "http" || scheme == "https") return false
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (e: ActivityNotFoundException) {
                    true
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                if (url != "about:blank") binding.addressBar.setText(url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (url != "about:blank") binding.addressBar.setText(url)
                updateNav()
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                binding.progress.progress = newProgress
                binding.progress.isVisible = newProgress < 100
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
        binding.backButton.setOnClickListener { if (web.canGoBack()) web.goBack() else finish() }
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

    private fun loadFromAddressBar() {
        var text = binding.addressBar.text.toString().trim()
        if (text.isEmpty()) return
        if (!text.contains("://")) text = "https://$text"
        binding.webView.loadUrl(text)
    }

    private fun goBack() {
        if (binding.webView.canGoBack()) binding.webView.goBack() else finish()
    }

    private fun updateNav() {
        binding.backButton.isEnabled = binding.webView.canGoBack()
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
