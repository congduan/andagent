package com.dc.andagent.lume

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader

/**
 * Standalone WebView host for the Lume Playground (mobile examples runner).
 *
 * Completely isolated from MainActivity and AgentBridge: serves static assets
 * under assets/lume/ via WebViewAssetLoader and exposes only [LumeBridge].
 */
class LumePlaygroundActivity : ComponentActivity() {

    private lateinit var assetLoader: WebViewAssetLoader
    private lateinit var webView: WebView
    private lateinit var lumeBridge: LumeBridge
    private var safeTopCssPx: Float = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        lumeBridge = LumeBridge(applicationContext)

        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(BG_COLOR)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.textZoom = 100
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            addJavascriptInterface(lumeBridge, LumeBridge.JS_NAME)
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean = request.url.host != SHELL_HOST

                override fun onPageFinished(view: WebView, url: String) {
                    injectSafeTop(view)
                }
            }
        }

        val container = FrameLayout(this).apply {
            setBackgroundColor(BG_COLOR)
            addView(webView)
        }
        setContentView(container)
        configureSystemBars(container)

        webView.loadUrl(buildLaunchUrl(extractRequestedApp(intent)))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::webView.isInitialized) {
            val requested = extractRequestedApp(intent)
            if (requested != null) {
                webView.loadUrl(buildLaunchUrl(requested))
            }
        }
    }

    override fun onPause() {
        if (::webView.isInitialized) webView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) webView.onResume()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.removeJavascriptInterface(LumeBridge.JS_NAME)
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun configureSystemBars(container: View) {
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = BG_COLOR
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        )
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val topTypes = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            val topPx = insets.getInsets(topTypes).top.toFloat()
            safeTopCssPx = (topPx / resources.displayMetrics.density).coerceAtLeast(0f)
            if (::webView.isInitialized) injectSafeTop(webView)
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            if (view.paddingBottom != bottom) {
                view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottom)
            }
            insets
        }
        ViewCompat.requestApplyInsets(container)
    }

    private fun injectSafeTop(view: WebView) {
        val px = kotlin.math.round(safeTopCssPx.coerceAtLeast(0f) * 100f) / 100f
        val script = "document.documentElement&&document.documentElement.style.setProperty('--safe-top','${px}px')"
        runCatching { view.evaluateJavascript(script, null) }
    }

    companion object {
        const val ACTION_LUME_PLAYGROUND = "com.dc.andagent.action.LUME_PLAYGROUND"
        const val EXTRA_APP = "app"
        const val SHELL_HOST = "appassets.androidplatform.net"
        const val SHELL_ORIGIN = "https://$SHELL_HOST"
        const val ENTRY_URL = "$SHELL_ORIGIN/assets/lume/index.html"

        private val BG_COLOR = Color.parseColor("#05080c")
        private val APP_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

        internal fun extractRequestedApp(intent: Intent?): String? {
            if (intent == null) return null
            val fromExtra = intent.getStringExtra(EXTRA_APP)?.trim()
            if (!fromExtra.isNullOrEmpty()) return fromExtra
            val fromQuery = intent.data?.getQueryParameter("app")?.trim()
            return fromQuery?.takeIf { it.isNotEmpty() }
        }

        internal fun buildLaunchUrl(requestedApp: String?): String {
            val candidate = requestedApp?.trim()
            if (candidate.isNullOrEmpty() || !APP_ID_PATTERN.matches(candidate)) {
                return ENTRY_URL
            }
            return "$ENTRY_URL?app=$candidate"
        }
    }
}
