package io.hydralink.agent

import android.app.Activity
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.SubscriptionManager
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
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private val pendingSimStatusReplies = mutableListOf<PendingReply>()
    private val pendingGuardReplies = mutableListOf<PendingReply>()
    private var requestingSimPermission = false
    private var requestingNotificationPermission = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private var connectionRetryCount = 0
    private var retryRunnable: Runnable? = null
    private var telemetryRunnable: Runnable? = null
    private var portalLoadFailed = false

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
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode =
                android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.userAgentString = settings.userAgentString.replace("; wv", "")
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
                    if (request.isForMainFrame) {
                        portalLoadFailed = true
                        showOfflineScreen()
                        if (isTransientConnectionError(error)) {
                            scheduleConnectionRetry(view)
                        }
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse
                ) {
                    if (request.isForMainFrame && errorResponse.statusCode >= 400) {
                        portalLoadFailed = true
                        showOfflineScreen("The HydraLink portal could not be loaded.")
                    }
                }

                override fun onReceivedSslError(
                    view: WebView,
                    handler: SslErrorHandler,
                    error: android.net.http.SslError
                ) {
                    handler.cancel()
                    portalLoadFailed = true
                    showOfflineScreen("A secure connection to the portal could not be established.")
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (isTrustedOrigin(Uri.parse(url)) && !portalLoadFailed) {
                        retryRunnable?.let(mainHandler::removeCallbacks)
                        telemetryRunnable?.let(mainHandler::removeCallbacks)
                        retryRunnable = null
                        connectionRetryCount = 0
                        installNativeApi(view)
                        startTelemetryUpdates(view)
                        showPortal()
                    }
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
            val data = message.data ?: return@addWebMessageListener
            val request = if (data.startsWith("{")) {
                try {
                    JSONObject(data)
                } catch (_: org.json.JSONException) {
                    null
                }
            } else {
                null
            }
            val method = request?.optString("method")?.takeIf(String::isNotBlank) ?: data
            val requestId = request?.optString("requestId")?.takeIf(String::isNotBlank)
            when (method) {
                "getAppVersion" -> reply(
                    replyProxy,
                    JSONObject().put("type", "appVersion").put("version", BuildConfig.VERSION_NAME),
                    requestId
                )
                "startBackgroundGuard" -> startGuard(replyProxy, requestId)
                "stopBackgroundGuard" -> stopGuard(replyProxy, requestId)
                "getLiveTelemetry" -> getLiveTelemetry(replyProxy, requestId)
                "startTelemetryPush" -> startTelemetryPush(
                    replyProxy,
                    request?.optString("endpointUrl").orEmpty(),
                    request?.optString("authToken").orEmpty(),
                    requestId
                )
                "isBackgroundGuardRunning" -> reply(
                    replyProxy,
                    JSONObject().put("type", "backgroundGuard")
                        .put("running", HydraLinkGuardService.isEnabled(this)),
                    requestId
                )
                "getNetworkAndSimStatus" -> getNetworkAndSimStatus(replyProxy, requestId)
                "openSimSettings" -> openSimSettings(replyProxy, requestId)
                else -> replyError(replyProxy, "Unknown HydraLink native method.", requestId)
            }
        }
    }

    private fun installNativeApi(view: WebView) {
        view.evaluateJavascript(
            """
            (() => {
              const bridge = window.HydraLinkNative;
              if (!bridge || bridge.__hydralinkApiInstalled) return;
              const pending = new Map();
              let nextRequestId = 0;
              bridge.addEventListener("message", event => {
                let response;
                try {
                  response = JSON.parse(event.data);
                } catch (_) {
                  return;
                }
                const request = pending.get(response.requestId);
                if (!request) return;
                pending.delete(response.requestId);
                if (response.type === "error") request.reject(new Error(response.message));
                else request.resolve(response);
              });
              const call = (method, parameters = {}) => new Promise((resolve, reject) => {
                const requestId = String(++nextRequestId);
                pending.set(requestId, { resolve, reject });
                try {
                  bridge.postMessage(JSON.stringify({ method, requestId, ...parameters }));
                } catch (error) {
                  pending.delete(requestId);
                  reject(error);
                }
              });
              Object.defineProperties(bridge, {
                startBackgroundGuard: { value: () => call("startBackgroundGuard") },
                stopBackgroundGuard: { value: () => call("stopBackgroundGuard") },
                getLiveTelemetry: {
                  value: () => call("getLiveTelemetry").then(result => result.telemetryJson)
                },
                startTelemetryPush: {
                  value: (endpointUrl, authToken) =>
                    call("startTelemetryPush", { endpointUrl, authToken })
                },
                isBackgroundGuardRunning: { value: () => call("isBackgroundGuardRunning") },
                getNetworkAndSimStatus: { value: () => call("getNetworkAndSimStatus") },
                openSimSettings: { value: () => call("openSimSettings") },
                __hydralinkApiInstalled: { value: true }
              });
              window.HydraLinkAgent = bridge;
              window.AndroidBridge = bridge;
            })();
            """.trimIndent(),
            null
        )
    }

    private fun startGuard(replyProxy: JavaScriptReplyProxy, requestId: String?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingGuardReplies += PendingReply(replyProxy, requestId)
            if (!requestingNotificationPermission) {
                requestingNotificationPermission = true
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_NOTIFICATIONS
                )
            }
            return
        }
        launchGuard(replyProxy, requestId)
    }

    private fun launchGuard(replyProxy: JavaScriptReplyProxy, requestId: String?) {
        try {
            HydraLinkGuardService.setEnabled(this, true)
            val intent = Intent(this, HydraLinkGuardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
            reply(
                replyProxy,
                JSONObject().put("type", "backgroundGuard").put("running", true),
                requestId
            )
        } catch (error: RuntimeException) {
            HydraLinkGuardService.setEnabled(this, false)
            replyError(
                replyProxy,
                "Unable to start the background guard: ${error.message}",
                requestId
            )
        }
    }

    private fun stopGuard(replyProxy: JavaScriptReplyProxy, requestId: String?) {
        HydraLinkGuardService.setEnabled(this, false)
        stopService(Intent(this, HydraLinkGuardService::class.java))
        reply(
            replyProxy,
            JSONObject().put("type", "backgroundGuard").put("running", false),
            requestId
        )
    }

    private fun getNetworkAndSimStatus(
        replyProxy: JavaScriptReplyProxy,
        requestId: String?
    ) {
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            reply(replyProxy, networkAndSimStatus(), requestId)
            return
        }
        pendingSimStatusReplies += PendingReply(replyProxy, requestId)
        requestPhoneStatePermission()
    }

    private fun requestPhoneStatePermission() {
        if (!requestingSimPermission) {
            requestingSimPermission = true
            requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), REQUEST_PHONE_STATE)
        }
    }

    private fun getLiveTelemetry(replyProxy: JavaScriptReplyProxy, requestId: String?) {
        replyWithTelemetry(replyProxy, requestId)
    }

    private fun startTelemetryPush(
        replyProxy: JavaScriptReplyProxy,
        endpointUrl: String,
        authToken: String,
        requestId: String?
    ) {
        if (!HydraLinkGuardService.isEnabled(this)) {
            replyError(replyProxy, "Start the network guard before enabling telemetry push.", requestId)
            return
        }
        if (!NetworkTelemetry.isValidPushConfiguration(endpointUrl, authToken)) {
            replyError(
                replyProxy,
                "Use an HTTPS telemetry endpoint on the HydraLink portal and a valid auth token.",
                requestId
            )
            return
        }
        try {
            startService(
                Intent(this, HydraLinkGuardService::class.java)
                    .setAction(HydraLinkGuardService.ACTION_START_TELEMETRY_PUSH)
                    .putExtra(HydraLinkGuardService.EXTRA_TELEMETRY_ENDPOINT, endpointUrl)
                    .putExtra(HydraLinkGuardService.EXTRA_TELEMETRY_AUTH_TOKEN, authToken)
            )
            reply(
                replyProxy,
                JSONObject().put("type", "telemetryPush").put("enabled", true),
                requestId
            )
        } catch (error: RuntimeException) {
            replyError(
                replyProxy,
                "Unable to configure telemetry push: ${error.message}",
                requestId
            )
        }
    }

    private fun replyWithTelemetry(replyProxy: JavaScriptReplyProxy, requestId: String?) {
        val telemetryJson = NetworkTelemetry.snapshot(
            this,
            HydraLinkGuardService.isEnabled(this)
        ).toString()
        reply(
            replyProxy,
            JSONObject()
                .put("type", "liveTelemetry")
                .put("telemetryJson", telemetryJson),
            requestId
        )
    }

    private fun networkAndSimStatus(): JSONObject {
        val manager = getSystemService(ConnectivityManager::class.java)
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork)
        val connectionType = when {
            capabilities == null -> "OFFLINE"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "OTHER"
            else -> "OFFLINE"
        }
        val internetValidated = capabilities?.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_VALIDATED
        ) == true
        val phonePermissionGranted = checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        var primaryMobileDataDropped =
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                !internetValidated
        if (phonePermissionGranted) {
            val activeCarriers = NetworkTelemetry.activeCarriers(this)
            val carriers = JSONObject()
                .put("sim1", activeCarriers.first ?: JSONObject.NULL)
                .put("sim2", activeCarriers.second ?: JSONObject.NULL)
            val defaultDataSubscriptionId = SubscriptionManager.getDefaultDataSubscriptionId()
            if (defaultDataSubscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID &&
                connectionType != "WIFI"
            ) {
                primaryMobileDataDropped = getSystemService(
                    android.telephony.TelephonyManager::class.java
                )
                    .createForSubscriptionId(defaultDataSubscriptionId)
                    .dataState != android.telephony.TelephonyManager.DATA_CONNECTED
            }
            return JSONObject()
                .put("type", "networkAndSimStatus")
                .put("connectionType", connectionType)
                .put("activeCarriers", carriers)
                .put("internetValidated", internetValidated)
                .put("primaryMobileDataDropped", primaryMobileDataDropped)
                .put("phoneStatePermissionGranted", phonePermissionGranted)
        }
        val carriers = JSONObject().put("sim1", JSONObject.NULL).put("sim2", JSONObject.NULL)
        return JSONObject()
            .put("type", "networkAndSimStatus")
            .put("connectionType", connectionType)
            .put("activeCarriers", carriers)
            .put("internetValidated", internetValidated)
            .put("primaryMobileDataDropped", primaryMobileDataDropped)
            .put("phoneStatePermissionGranted", phonePermissionGranted)
    }

    private fun startTelemetryUpdates(view: WebView) {
        telemetryRunnable?.let(mainHandler::removeCallbacks)
        val update = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || view !== webView || portalLoadFailed) return
                val telemetry = NetworkTelemetry.snapshot(
                    this@MainActivity,
                    HydraLinkGuardService.isEnabled(this@MainActivity)
                )
                view.evaluateJavascript(
                    """
                    (() => {
                      const detail = JSON.parse(${JSONObject.quote(telemetry.toString())});
                      window.dispatchEvent(new CustomEvent("hydralink:telemetry", { detail }));
                      window.dispatchEvent(new CustomEvent("hydralink:guard-status", {
                        detail: { active: detail.isGuardRunning }
                      }));
                    })();
                    """.trimIndent(),
                    null
                )
                mainHandler.postDelayed(this, TELEMETRY_UPDATE_INTERVAL_MS)
            }
        }
        telemetryRunnable = update
        mainHandler.post(update)
    }

    private fun openSimSettings(replyProxy: JavaScriptReplyProxy, requestId: String?) {
        val networkOperatorSettings = Intent(Settings.ACTION_NETWORK_OPERATOR_SETTINGS)
        try {
            startActivity(networkOperatorSettings)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            } catch (error: ActivityNotFoundException) {
                replyError(replyProxy, "SIM and network settings are unavailable.", requestId)
                return
            }
        }
        reply(
            replyProxy,
            JSONObject().put("type", "simSettings").put("opened", true),
            requestId
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_PHONE_STATE -> {
                requestingSimPermission = false
                val status = networkAndSimStatus()
                pendingSimStatusReplies.toList().forEach {
                    reply(it.proxy, status, it.requestId)
                }
                pendingSimStatusReplies.clear()
            }
            REQUEST_NOTIFICATIONS -> {
                requestingNotificationPermission = false
                val granted = grantResults.firstOrNull() ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                pendingGuardReplies.toList().forEach { pending ->
                    if (granted) launchGuard(pending.proxy, pending.requestId)
                    else replyError(
                        pending.proxy,
                        "Notification permission is required for the visible guard.",
                        pending.requestId
                    )
                }
                pendingGuardReplies.clear()
            }
        }
    }

    private fun reply(
        replyProxy: JavaScriptReplyProxy,
        message: JSONObject,
        requestId: String? = null
    ) {
        val response = JSONObject(message.toString())
        if (requestId != null) response.put("requestId", requestId)
        replyProxy.postMessage(response.toString())
    }

    private fun replyError(
        replyProxy: JavaScriptReplyProxy,
        message: String,
        requestId: String? = null
    ) {
        reply(
            replyProxy,
            JSONObject().put("type", "error").put("message", message),
            requestId
        )
    }

    private fun isTransientConnectionError(error: WebResourceError): Boolean =
        error.errorCode == WebViewClient.ERROR_CONNECT ||
            error.errorCode == WebViewClient.ERROR_TIMEOUT ||
            error.description.toString().contains("ERR_CONNECTION_ABORTED")

    private fun scheduleConnectionRetry(view: WebView) {
        if (connectionRetryCount >= MAX_CONNECTION_RETRIES) return
        connectionRetryCount++
        retryRunnable?.let(mainHandler::removeCallbacks)
        retryRunnable = Runnable {
            retryRunnable = null
            if (!isFinishing && !isDestroyed) {
                portalLoadFailed = false
                view.loadUrl(PORTAL_URL)
            }
        }.also { mainHandler.postDelayed(it, CONNECTION_RETRY_DELAY_MS) }
    }

    private data class PendingReply(
        val proxy: JavaScriptReplyProxy,
        val requestId: String?
    )

    private fun showOfflineScreen(
        message: String = "Check your internet connection, then try again."
    ) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
            setBackgroundColor(Color.rgb(9, 13, 22))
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
            text = "Retry Connection"
            setTextColor(Color.rgb(9, 13, 22))
            backgroundTintList = ColorStateList.valueOf(Color.rgb(16, 185, 129))
            setOnClickListener {
                retryRunnable?.let(mainHandler::removeCallbacks)
                retryRunnable = null
                connectionRetryCount = 0
                if (!hasValidatedNetwork()) {
                    portalLoadFailed = true
                    showOfflineScreen()
                } else {
                    portalLoadFailed = false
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
        retryRunnable?.let(mainHandler::removeCallbacks)
        telemetryRunnable?.let(mainHandler::removeCallbacks)
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }

    private companion object {
        const val REQUEST_PHONE_STATE = 1001
        const val REQUEST_NOTIFICATIONS = 1002
        const val PORTAL_HOST = "hydralink-protocol-portal.vercel.app"
        const val TRUSTED_ORIGIN = "https://hydralink-protocol-portal.vercel.app"
        const val PORTAL_URL = "$TRUSTED_ORIGIN/partner"
        const val NATIVE_BRIDGE_NAME = "HydraLinkNative"
        const val MAX_CONNECTION_RETRIES = 2
        const val CONNECTION_RETRY_DELAY_MS = 1_500L
        const val TELEMETRY_UPDATE_INTERVAL_MS = 2_000L
    }
}
