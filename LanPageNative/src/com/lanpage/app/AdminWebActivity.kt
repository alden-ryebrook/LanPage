package com.lanpage.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 2.7.0: in-app browser for the LanPage web admin panel.
 *
 * The admin password is NOT passed to this activity: MainActivity copies it
 * to the clipboard right before opening, and the user pastes it manually into
 * the login form (as requested). External links (GitHub token pages, deployed
 * sites ...) leave the WebView and open in the system browser; self-signed
 * HTTPS errors are accepted only for the local LanPage host.
 */
class AdminWebActivity : Activity() {
    private lateinit var webView: WebView
    private var localHost: String = ""
    private var initialUrl: String = ""

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        I18n.ensureAndroid(this)
        val bg = 0xFFF5F2EB.toInt()
        val card = 0xFFFFFDF9.toInt()
        val green = 0xFF1E6B58.toInt()
        val ink = 0xFF18231F.toInt()
        val muted = 0xFF64706A.toInt()

        initialUrl = intent?.getStringExtra("url")?.trim().orEmpty()
        if (initialUrl.isEmpty()) {
            finish()
            return
        }
        localHost = try {
            Uri.parse(initialUrl).host ?: ""
        } catch (_: Throwable) {
            ""
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }

        // ---- top bar ----
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(card)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        fun barText(label: String, size: Float, color: Int, bold: Boolean, onClick: (() -> Unit)?): TextView =
            TextView(this).apply {
                text = I18n.tr(label)
                textSize = size
                setTextColor(color)
                if (bold) typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(8), dp(6), dp(8), dp(6))
                if (onClick != null) {
                    isClickable = true
                    setOnClickListener { onClick() }
                }
            }
        val backBtn = barText("← 返回", 14f, green, true) { finish() }
        bar.addView(backBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        val title = barText("管理后台（应用内）", 15f, ink, true, null)
        bar.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(6)
        })
        val reloadBtn = barText("刷新", 14f, green, true) {
            try {
                webView.reload()
            } catch (_: Throwable) {
            }
        }
        bar.addView(reloadBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(bar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // ---- hint banner ----
        val banner = TextView(this).apply {
            text = I18n.tr("后台密码已自动复制到剪贴板。到登录页后，点一下“密码”输入框 → 长按 → 粘贴，再点登录即可（需要你手动粘贴，不会自动填充）。")
            textSize = 12f
            setTextColor(0xFF7A5318.toInt())
            setBackgroundColor(0xFFFBF1DD.toInt())
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        root.addView(banner, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        // ---- divider ----
        val divider = GradientDrawable().apply { setColor(0xFFE5DFD3.toInt()) }
        root.addView(android.view.View(this).apply { background = divider }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(1)
        ))

        // ---- web view ----
        webView = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                loadsImagesAutomatically = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = false
                displayZoomControls = false
                mediaPlaybackRequiresUserGesture = true
                cacheMode = WebSettings.LOAD_DEFAULT
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP) {
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                }
            }
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: ""
                    if (scheme != "http" && scheme != "https") {
                        return try {
                            startActivity(Intent(Intent.ACTION_VIEW, uri))
                            true
                        } catch (_: Throwable) {
                            true
                        }
                    }
                    val host = uri.host ?: ""
                    if (isLocalHost(host)) return false
                    // Anything else (GitHub token page, deployed public site, docs ...) opens in the system browser.
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        true
                    } catch (_: Throwable) {
                        true
                    }
                }

                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    val host = try {
                        Uri.parse(error?.url ?: "").host ?: ""
                    } catch (_: Throwable) {
                        ""
                    }
                    // Only the local LanPage server uses a self-signed certificate; accept that one.
                    if (host.isNotEmpty() && isLocalHost(host)) {
                        handler?.proceed()
                    } else {
                        handler?.cancel()
                    }
                }
            }
            loadUrl(initialUrl)
        }
        root.addView(webView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        setContentView(root)
    }

    private fun isLocalHost(host: String): Boolean {
        val h = host.lowercase()
        if (h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "[::1]") return true
        return localHost.isNotEmpty() && h == localHost.lowercase()
    }

    @Deprecated("Deprecated in Android")
    override fun onBackPressed() {
        try {
            if (this::webView.isInitialized && webView.canGoBack()) {
                webView.goBack()
                return
            }
        } catch (_: Throwable) {
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        try {
            if (this::webView.isInitialized) {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.destroy()
            }
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}