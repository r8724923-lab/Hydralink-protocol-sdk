package io.hydralink.agent

import android.app.Activity
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(7, 11, 20)
        window.navigationBarColor = Color.rgb(7, 11, 20)

        webView = createWebView()
        installNativeBridge()
        if (hasValidatedNetwork()) {
            showPortal()
            webView.loadUrl(PORTAL_URL)
        } else {
            showOfflineScreen()
        }
    }

    private fun createWebView(): WebView =
        WebView(this).apply {
            setBackgroundColor(Color.rgb(7, 11, 20))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setGeolocationEnabled(false)

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    if (isTrustedOrigin(request.url)) return false
                    showOfflineScreen("Navigation outside the HydraLink portal is blocked.")
                    return true
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame) showOfflineScreen()
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse
                ) {
                    if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                        showOfflineScreen("The HydraLink portal could not be loaded.")
                    }
                }

                override fun onReceivedSslError(
                    view: WebView,
                    handler: SslErrorHandler,
                    error: android.net.http.SslError
                ) {
                    handler.cancel()
                    showOfflineScreen("A secure connection to the portal could not be established.")
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (isTrustedOrigin(Uri.parse(url))) showPortal()
                }
            }
        }

    private fun installNativeBridge() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return

        WebViewCompat.addWebMessageListener(
            webView,
            NATIVE_BRIDGE_NAME,
            setOf(TRUSTED_ORIGIN)
        ) { _, message: WebMessageCompat, sourceOrigin, isMainFrame, replyProxy ->
            if (!isMainFrame || !isTrustedOrigin(sourceOrigin)) return@addWebMessageListener
            if (message.data == "getAppVersion") {
                replyProxy.postMessage(
                    JSONObject()
                        .put("type", "appVersion")
                        .put("version", BuildConfig.VERSION_NAME)
                        .toString()
                )
            }
        }
    }

    private fun showOfflineScreen(
        message: String = "Check your internet connection, then try again."
    ) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
            setBackgroundColor(Color.rgb(7, 11, 20))
        }
        content.addView(TextView(this).apply {
            text = "HydraLink portal unavailable"
            textSize = 22f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        content.addView(TextView(this).apply {
            text = message
            textSize = 16f
            setTextColor(Color.rgb(148, 163, 184))
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 24)
        })
        content.addView(Button(this).apply {
            text = "Retry"
            setTextColor(Color.rgb(16, 185, 129))
            setOnClickListener {
                if (!hasValidatedNetwork()) {
                    showOfflineScreen()
                } else {
                    showPortal()
                    webView.loadUrl(PORTAL_URL)
                }
            }
        })
        setContentView(content)
    }

    private fun showPortal() {
        if (webView.parent is ViewGroup) {
            (webView.parent as ViewGroup).removeView(webView)
        }
        setContentView(webView)
    }

    private fun hasValidatedNetwork(): Boolean {
        val connectivityManager = getSystemService(ConnectivityManager::class.java)
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun isTrustedOrigin(uri: Uri): Boolean =
        uri.scheme == "https" &&
            uri.host.equals(PORTAL_HOST, ignoreCase = true) &&
            (uri.port == -1 || uri.port == 443) &&
            uri.userInfo == null

    @Deprecated("Use the WebView history when available.")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    private companion object {
        const val PORTAL_HOST = "hydralink-protocol-portal.vercel.app"
        const val TRUSTED_ORIGIN = "https://hydralink-protocol-portal.vercel.app"
        const val PORTAL_URL = "$TRUSTED_ORIGIN/partner"
        const val NATIVE_BRIDGE_NAME = "HydraLinkNative"
    }
}
