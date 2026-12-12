package id.safegame.guard

import android.annotation.SuppressLint
import android.app.AlertDialog

import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.SslErrorHandler
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback

class GameActivity : ComponentActivity() {
    private var gameWebView: WebView? = null
    private var keepScreenAwake: Boolean = true
    private var englishLanguage: Boolean = false
    private var pageHasError = false
    private val activeJoystickKeys = mutableSetOf<String>()
    private lateinit var root: FrameLayout
    private lateinit var loadingPanel: LinearLayout
    private lateinit var errorPanel: LinearLayout
    private lateinit var loadingText: TextView
    private lateinit var errorMessage: TextView

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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

    private fun makePanel(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(22), dp(24), dp(22))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.rgb(225, 230, 240))
            }
            elevation = dp(8).toFloat()
        }
    }

    private fun makeLabel(text: String, size: Float, color: Int, bold: Boolean = false): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
    }

    private fun confirmExitGame() {
        AlertDialog.Builder(this)
            .setTitle(if (englishLanguage) "Leave this game?" else "Keluar dari game?")
            .setMessage(
                if (englishLanguage) {
                    "Close the current game session and return to SafeGame Guard? Game progress may not be saved by the website."
                } else {
                    "Tutup sesi game ini dan kembali ke SafeGame Guard? Progres game belum tentu tersimpan oleh situs."
                }
            )
            .setNegativeButton(if (englishLanguage) "Keep playing" else "Lanjut bermain") { dialog, _ ->
                dialog.dismiss()
            }
            .setPositiveButton(if (englishLanguage) "Exit game" else "Keluar dari game") { _, _ ->
                finish()
            }
            .show()
    }

    private fun makeExitButton(): TextView {
        return TextView(this).apply {
            text = if (englishLanguage) "✕  Exit" else "✕  Keluar"
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            background = GradientDrawable().apply {
                setColor(Color.argb(224, 16, 54, 68))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.argb(80, 255, 255, 255))
            }
            elevation = dp(8).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = if (englishLanguage) "Exit game" else "Keluar dari game"
            setOnClickListener { confirmExitGame() }
        }
    }

    private fun makeOnScreenControls(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(6), dp(7), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.argb(218, 16, 54, 68))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(100, 255, 255, 255))
            }
            elevation = dp(7).toFloat()
            contentDescription = if (englishLanguage) "On-screen game controls" else "Kontrol game di layar"
        }
        val controls = listOf(
            "↑" to "ArrowUp",
            "←" to "ArrowLeft",
            "↓" to "ArrowDown",
            "→" to "ArrowRight",
            "A" to "z",
            "B" to "x"
        )
        controls.forEach { (label, key) ->
            val control = TextView(this).apply {
                text = label
                textSize = 17f
                setTextColor(Color.WHITE)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                contentDescription = when (key) {
                    "ArrowUp" -> if (englishLanguage) "Move up" else "Atas"
                    "ArrowDown" -> if (englishLanguage) "Move down" else "Bawah"
                    "ArrowLeft" -> if (englishLanguage) "Move left" else "Kiri"
                    "ArrowRight" -> if (englishLanguage) "Move right" else "Kanan"
                    "z" -> "A"
                    else -> "B"
                }
                background = GradientDrawable().apply {
                    setColor(Color.argb(150, 0, 159, 199))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.argb(110, 255, 255, 255))
                }
                setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            dispatchMappedWebKey(key, true)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            dispatchMappedWebKey(key, false)
                            true
                        }
                        else -> true
                    }
                }
            }
            val params = LinearLayout.LayoutParams(dp(44), dp(44))
            if (panel.childCount > 0) params.leftMargin = dp(5)
            panel.addView(control, params)
        }
        return panel
    }

    private fun showLoading(message: String) {
        pageHasError = false
        errorPanel.visibility = View.GONE
        loadingText.text = message
        loadingPanel.visibility = View.VISIBLE
    }

    private fun showError(message: String) {
        pageHasError = true
        loadingPanel.visibility = View.GONE
        errorMessage.text = message
        errorPanel.visibility = View.VISIBLE
    }

    private fun buildScreen(): FrameLayout {
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(245, 247, 252))
        }

        loadingPanel = makePanel()
        loadingPanel.addView(ProgressBar(this), LinearLayout.LayoutParams(dp(44), dp(44)))
        loadingText = makeLabel("Menghubungkan ke game…", 15f, Color.rgb(46, 58, 82))
        loadingText.setPadding(0, dp(14), 0, 0)
        loadingPanel.addView(loadingText)

        errorPanel = makePanel()
        errorPanel.visibility = View.GONE
        errorPanel.addView(makeLabel("Halaman belum bisa dibuka", 19f, Color.rgb(31, 43, 67), true))
        errorMessage = makeLabel("Periksa koneksi internet, lalu coba lagi.", 14f, Color.rgb(85, 97, 119))
        errorMessage.setPadding(0, dp(10), 0, dp(16))
        errorPanel.addView(errorMessage)
        errorPanel.addView(Button(this).apply {
            text = "Coba lagi"
            setOnClickListener { recreate() }
        })
        errorPanel.addView(Button(this).apply {
            text = "Kembali ke SafeGame Guard"
            setOnClickListener { confirmExitGame() }
        })

        root.addView(
            loadingPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                leftMargin = dp(24)
                rightMargin = dp(24)
            }
        )
        root.addView(
            errorPanel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                leftMargin = dp(22)
                rightMargin = dp(22)
            }
        )
        return root
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keepScreenAwake = intent.getBooleanExtra(EXTRA_KEEP_SCREEN_ON, true)
        englishLanguage = intent.getBooleanExtra(EXTRA_ENGLISH_LANGUAGE, false)
        when (intent.getStringExtra(EXTRA_ORIENTATION)) {
            "Portrait" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "Landscape" -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        enableGameSessionMode()

        val dataSaver = intent.getBooleanExtra(EXTRA_DATA_SAVER, false)
        val performanceMode = intent.getStringExtra(EXTRA_PERFORMANCE) ?: "Normal"
        val economyMode = dataSaver || performanceMode == "Economy"
        val gameGenre = intent.getStringExtra(EXTRA_GENRE) ?: "Auto"
        val controlProfile = intent.getStringExtra(EXTRA_CONTROLS) ?: "Auto"
        val url = intent.getStringExtra(EXTRA_URL)
        val uri = runCatching { Uri.parse(url ?: "") }.getOrNull()
        if (uri?.scheme?.equals("https", ignoreCase = true) != true || uri.host.isNullOrBlank()) {
            Toast.makeText(this, "Tautan game tidak valid.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setContentView(buildScreen())
        showLoading("Menghubungkan ke game…")

        val view = WebView(this)
        gameWebView = view
        view.setBackgroundColor(Color.WHITE)
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.requestFocus()
        view.isVerticalScrollBarEnabled = true
        view.overScrollMode = View.OVER_SCROLL_NEVER
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = if (economyMode) WebSettings.LOAD_CACHE_ELSE_NETWORK else WebSettings.LOAD_DEFAULT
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
            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: android.net.http.SslError
            ) {
                // Never bypass certificate errors: cancel the connection.
                handler.cancel()
                showError("Sertifikat keamanan situs bermasalah. Koneksi dibatalkan demi melindungi perangkat.")
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                showLoading("Memuat halaman game…")
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!pageHasError) loadingPanel.visibility = View.GONE
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                if (request.url.scheme.equals("https", ignoreCase = true)) return false
                Toast.makeText(this@GameActivity, "Navigasi non-HTTPS diblokir demi keamanan.", Toast.LENGTH_SHORT).show()
                return true
            }

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                if (Uri.parse(url).scheme.equals("https", ignoreCase = true)) return false
                Toast.makeText(this@GameActivity, "Navigasi non-HTTPS diblokir demi keamanan.", Toast.LENGTH_SHORT).show()
                return true
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError
            ) {
                if (request.isForMainFrame) {
                    showError("Tidak dapat menghubungi situs game. Periksa koneksi internet atau coba lagi.")
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: android.webkit.WebResourceResponse
            ) {
                if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                    showError("Server situs mengirim respons HTTP " + errorResponse.statusCode + ". Coba lagi nanti.")
                }
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: android.webkit.RenderProcessGoneDetail
            ): Boolean {
                // A renderer that has exited must be detached and destroyed before retrying.
                (view.parent as? android.view.ViewGroup)?.removeView(view)
                view.stopLoading()
                view.destroy()
                if (gameWebView === view) gameWebView = null
                showError("Mesin tampilan web berhenti bekerja. Muat ulang sesi untuk mencoba kembali.")
                return true
            }
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (!pageHasError) {
                    if (newProgress < 100) {
                        loadingText.text = "Memuat game… " + newProgress + "%"
                        loadingPanel.visibility = View.VISIBLE
                    } else if (view.url != null) {
                        loadingPanel.visibility = View.GONE
                    }
                }
            }
        }

        view.setDownloadListener { _, _, _, _, _ ->
            Toast.makeText(this, "Unduhan dinonaktifkan di pembuka game.", Toast.LENGTH_SHORT).show()
        }
        root.addView(
            view,
            0,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        // Keep a small exit control above the game canvas so users can leave even
        // while the Android system bars are hidden for an immersive game session.
        root.addView(
            makeExitButton(),
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                dp(48),
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(16)
                rightMargin = dp(16)
            }
        )
        if (controlProfile == "On-screen D-pad + A/B") {
            root.addView(
                makeOnScreenControls(),
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                ).apply {
                    bottomMargin = dp(18)
                }
            )
        }
        // Genre is retained as per-game metadata; page controls remain owned by the game website.
        view.contentDescription = "Game session profile: $gameGenre; suggested controls: $controlProfile; responsive viewport enabled"
        view.loadUrl(uri.toString())

        // Use the AndroidX back dispatcher instead of overriding the deprecated
        // Activity callback; this also cooperates with modern predictive back.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val activeView = gameWebView
                if (activeView?.canGoBack() == true) {
                    activeView.goBack()
                } else {
                    confirmExitGame()
                }
            }
        })
    }

    // Optional per-game keyboard mapping for physical controllers. This sends
    // ordinary DOM key events; the target website still decides whether to handle them.
    private fun dispatchMappedWebKey(key: String, pressed: Boolean) {
        val view = gameWebView ?: return
        val quoted = org.json.JSONObject.quote(key)
        val type = if (pressed) "keydown" else "keyup"
        view.evaluateJavascript(
            "(function(){var k=$quoted;var c=k==='ArrowUp'?'ArrowUp':k==='ArrowDown'?'ArrowDown':k==='ArrowLeft'?'ArrowLeft':k==='ArrowRight'?'ArrowRight':k===' '?'Space':k==='Enter'?'Enter':k==='Escape'?'Escape':k.toUpperCase();var e=new KeyboardEvent('$type',{key:k,code:c,bubbles:true,cancelable:true});(document.activeElement||document).dispatchEvent(e);})();",
            null
        )
    }

    private fun mappedKeyFor(event: KeyEvent): String? = when (event.keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> "ArrowUp"
        KeyEvent.KEYCODE_DPAD_DOWN -> "ArrowDown"
        KeyEvent.KEYCODE_DPAD_LEFT -> "ArrowLeft"
        KeyEvent.KEYCODE_DPAD_RIGHT -> "ArrowRight"
        KeyEvent.KEYCODE_BUTTON_A -> "z"
        KeyEvent.KEYCODE_BUTTON_B -> "x"
        KeyEvent.KEYCODE_BUTTON_X -> " "
        KeyEvent.KEYCODE_BUTTON_Y -> "Enter"
        KeyEvent.KEYCODE_BUTTON_START -> "Escape"
        else -> null
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val isGameInput = event.isFromSource(InputDevice.SOURCE_GAMEPAD) ||
            event.isFromSource(InputDevice.SOURCE_DPAD)
        val controls = intent.getStringExtra(EXTRA_CONTROLS) ?: "Auto"
        if (isGameInput && controls == "Gamepad Keyboard Map") {
            val key = mappedKeyFor(event)
            if (key != null) {
                dispatchMappedWebKey(key, event.action == KeyEvent.ACTION_DOWN)
                return true
            }
        }
        if (isGameInput && gameWebView?.dispatchKeyEvent(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val isGameInput = event.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
            event.isFromSource(InputDevice.SOURCE_GAMEPAD)
        val controls = intent.getStringExtra(EXTRA_CONTROLS) ?: "Auto"
        if (isGameInput && controls == "Gamepad Keyboard Map") {
            val x = event.getAxisValue(MotionEvent.AXIS_X)
            val y = event.getAxisValue(MotionEvent.AXIS_Y)
            val next = mutableSetOf<String>()
            if (x < -0.5f) next.add("ArrowLeft")
            if (x > 0.5f) next.add("ArrowRight")
            if (y < -0.5f) next.add("ArrowUp")
            if (y > 0.5f) next.add("ArrowDown")
            (activeJoystickKeys - next).forEach { dispatchMappedWebKey(it, false) }
            (next - activeJoystickKeys).forEach { dispatchMappedWebKey(it, true) }
            activeJoystickKeys.clear()
            activeJoystickKeys.addAll(next)
            return true
        }
        if (isGameInput && gameWebView?.dispatchGenericMotionEvent(event) == true) return true
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onPause() {
        gameWebView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        gameWebView?.onResume()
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
        const val EXTRA_ORIENTATION = "game_orientation"
        const val EXTRA_PERFORMANCE = "game_performance"
        const val EXTRA_GENRE = "game_genre"
        const val EXTRA_CONTROLS = "game_controls"
        const val EXTRA_ENGLISH_LANGUAGE = "game_english_language"
    }
}