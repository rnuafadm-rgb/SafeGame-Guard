package id.safegame.guard

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity

class GameActivity : ComponentActivity() {
    private var gameWebView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL)
        val uri = runCatching { Uri.parse(url ?: "") }.getOrNull()
        if (uri?.scheme?.equals("https", ignoreCase = true) != true || uri.host.isNullOrBlank()) {
            Toast.makeText(this, "Tautan game tidak valid.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val view = WebView(this)
        gameWebView = view
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                // Keep HTTPS navigation inside the app; block custom schemes.
                return !request.url.scheme.equals("https", ignoreCase = true)
            }

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                return !Uri.parse(url).scheme.equals("https", ignoreCase = true)
            }
        }
        view.webChromeClient = WebChromeClient()
        view.setDownloadListener { _, _, _, _, _ ->
            Toast.makeText(this, "Unduhan dinonaktifkan di pembuka game.", Toast.LENGTH_SHORT).show()
        }
        setContentView(view)
        view.loadUrl(uri.toString())
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val view = gameWebView
        if (view?.canGoBack() == true) view.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        gameWebView?.apply {
            stopLoading()
            loadUrl("about:blank")
            removeAllViews()
            destroy()
        }
        gameWebView = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "game_url"
    }
}
