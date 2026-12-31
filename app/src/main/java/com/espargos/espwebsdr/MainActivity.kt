package com.espargos.espwebsdr

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream

/**
 * Full-screen host for the bundled esp-web-sdr frontend.
 *
 * The page is served from a virtual HTTPS origin (WebViewAssetLoader) so it is a secure context
 * and localStorage works reliably. Its transport layer (serial-transport.js) is patched to talk
 * to the loopback WebSocket bridge in [SerialWebSocketServer] instead of Web Serial / WebUSB.
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var server: SerialWebSocketServer
    private var reloadOnNextStart = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyImmersiveMode()

        server = SerialWebSocketServer(applicationContext)
        server.start()

        configureWebView()
    }

    override fun onStart() {
        super.onStart()
        if (reloadOnNextStart) {
            reloadOnNextStart = false
            if (::webView.isInitialized) {
                // Reloading resets the page and triggers its automatic reconnect to the bridge.
                webView.loadUrl(APP_URL)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onStop() {
        super.onStop()
        if (!isFinishing && !isDestroyed && ::server.isInitialized) {
            // Do not keep streaming while the activity is in the background. The page is
            // reloaded on return, which auto-connects the remembered USB device again.
            if (server.disconnectActiveClient()) {
                reloadOnNextStart = true
            }
        }
    }

    override fun onDestroy() {
        if (::server.isInitialized) {
            try {
                server.shutdown()
            } catch (e: Exception) {
                Log.w(TAG, "Error shutting down WebSocket server", e)
            }
        }
        if (::webView.isInitialized) {
            try {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
            } catch (e: Exception) {
                Log.w(TAG, "Error destroying WebView", e)
            }
        }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val attributes = window.attributes
            attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = attributes
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        hideSystemBars()
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(ContextCompat.getColor(context, R.color.app_background))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val url = request?.url ?: return null
                    val response = assetLoader.shouldInterceptRequest(url)
                    if (response == null && url.host == APP_HOST) {
                        // Never let a missing bundled file fall through to the network.
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            404,
                            "Not Found",
                            emptyMap<String, String>(),
                            ByteArrayInputStream(ByteArray(0)),
                        )
                    }
                    return response
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val uri = request?.url ?: return false
                    return handleNavigation(uri)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    Log.d(
                        TAG,
                        "console: ${consoleMessage?.message()} " +
                            "(${consoleMessage?.sourceId()}:${consoleMessage?.lineNumber()})",
                    )
                    return true
                }
            }
        }
        setContentView(webView)
        webView.loadUrl(APP_URL)
    }

    /** Returns true when the URL was handled outside the WebView (or blocked). */
    private fun handleNavigation(uri: Uri): Boolean {
        if (uri.scheme == "https" && uri.host == APP_HOST) {
            return false
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https" || scheme == "mailto" || scheme == "tel") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "No activity available to open $uri")
            }
        }
        return true
    }

    private companion object {
        const val TAG = "MainActivity"
        const val APP_HOST = "appassets.androidplatform.net"
        const val APP_URL = "https://appassets.androidplatform.net/assets/index.html"
    }
}
