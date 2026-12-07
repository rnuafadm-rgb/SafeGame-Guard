package id.safegame.guard

import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity

class GameActivity : ComponentActivity() {
    private var gameWebView: WebView? = null
    private var keepScreenAwake: Boolean = true

    @Suppress("DEPRECATION")
    private fun enableGameSessionMode() {
        if (keepScreenAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keepScreenAwake = intent.getBooleanExtra(EXTRA_KEEP_SCREEN_ON, true)
        enableGameSessionMode()

        val dataSaver = intent.getBooleanExtra(EXTRA_DATA_SAVER, false)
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
            cacheMode = if (dataSaver) WebSettings.LOAD_CACHE_ELSE_NETWORK else WebSettings.LOAD_DEFAULT
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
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
        if (keepScreenAwake) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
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
        const val EXTRA_DATA_SAVER = "game_data_saver"
        const val EXTRA_KEEP_SCREEN_ON = "game_keep_screen_on"
    }
}
