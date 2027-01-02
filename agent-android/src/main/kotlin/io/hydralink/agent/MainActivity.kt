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
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.Keep
import androidx.credentials.CredentialManager
import androidx.credentials.CredentialManagerCallback
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetCredentialResponse
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import androidx.webkit.WebMessageCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private var oauthPopupWebView: WebView? = null
    private val pendingSimStatusReplies: MutableList<PendingReply> = mutableListOf()
    private val pendingGuardReplies: MutableList<PendingReply> = mutableListOf()
    private var requestingSimPermission = false
    private var requestingNotificationPermission = false
    private val mainHandler: Handler = Handler(Looper.getMainLooper())
    private var connectionRetryCount = 0
    private var retryRunnable: Runnable? = null
    private var telemetryRunnable: Runnable? = null
    private var portalLoadFailed = false
    private var nativeBridgeInstalled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(7, 11, 20)
        window.navigationBarColor = Color.rgb(7, 11, 20)

        webView = createWebView()
        installNativeBridge()
        requestMissingRuntimePermissions()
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
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(true)
            settings.mixedContentMode =
                android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.userAgentString = settings.userAgentString.replace("; wv", "")
            settings.setGeolocationEnabled(false)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    if (!request.isForMainFrame) return false
                    updateNativeBridge(request.url)
                    return !isWebUrl(request.url)
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError
                ) {
                    if (request.isForMainFrame && !hasValidatedNetwork()) {
                        portalLoadFailed = true
                        showOfflineScreen()
                        if (isTransientConnectionError(error)) {
                            scheduleConnectionRetry(view)
                        }
                    }
                }

                override fun onReceivedSslError(
                    view: WebView,
                    handler: SslErrorHandler,
                    error: android.net.http.SslError
                ) {
                    handler.cancel()
                }

                override fun onPageStarted(
                    view: WebView,
                    url: String,
                    favicon: android.graphics.Bitmap?
                ) {
                    updateNativeBridge(Uri.parse(url))
                }

                override fun onPageFinished(view: WebView, url: String) {
                    if (isNativeBridgeOrigin(Uri.parse(url)) && !portalLoadFailed) {
                        retryRunnable?.let(mainHandler::removeCallbacks)
                        telemetryRunnable?.let(mainHandler::removeCallbacks)
                        retryRunnable = null
                        connectionRetryCount = 0
                        startTelemetryUpdates(view)
                        showPortal()
                    }
                }
            }
            webChromeClient = createOAuthWebChromeClient()
        }

    private fun createOAuthWebChromeClient(): WebChromeClient = object : WebChromeClient() {
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: android.os.Message
        ): Boolean {
            if (!isUserGesture) return false
            oauthPopupWebView?.let(::closeOAuthPopup)
            val popup: WebView = WebView(this@MainActivity).apply {
                setBackgroundColor(Color.rgb(7, 11, 20))
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.javaScriptCanOpenWindowsAutomatically = true
                settings.setSupportMultipleWindows(true)
                settings.userAgentString = settings.userAgentString.replace("; wv", "")
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest
                    ): Boolean = !isWebUrl(request.url)
                }
                webChromeClient = createOAuthWebChromeClient()
            }
            oauthPopupWebView = popup
            setContentView(popup)
            (resultMsg.obj as WebView.WebViewTransport).webView = popup
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView) {
            if (window === oauthPopupWebView) closeOAuthPopup(window)
        }
    }

    private fun closeOAuthPopup(popup: WebView) {
        if (oauthPopupWebView !== popup) return
        oauthPopupWebView = null
        popup.stopLoading()
        popup.destroy()
        if (!isFinishing && !isDestroyed) showPortal()
    }

    private fun requestMissingRuntimePermissions() {
        val permissions = buildList {
            add(Manifest.permission.READ_PHONE_STATE)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.filter {
            checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (permissions.isNotEmpty()) {
            requestPermissions(permissions.toTypedArray(), REQUEST_STARTUP_PERMISSIONS)
        }
    }

    private fun installNativeBridge() {
        webView.addJavascriptInterface(HydraLinkNativeBridge(), NATIVE_BRIDGE_NAME)
        nativeBridgeInstalled = true
    }

    private fun updateNativeBridge(uri: Uri) {
        if (isNativeBridgeOrigin(uri) == nativeBridgeInstalled) return
        if (isNativeBridgeOrigin(uri)) {
            webView.addJavascriptInterface(HydraLinkNativeBridge(), NATIVE_BRIDGE_NAME)
            nativeBridgeInstalled = true
        } else {
            webView.removeJavascriptInterface(NATIVE_BRIDGE_NAME)
            nativeBridgeInstalled = false
        }
    }

    @Keep
    inner class HydraLinkNativeBridge {
        @Keep
        @JavascriptInterface
        fun getDeviceTelemetry(): String =
            NetworkTelemetry.snapshot(
                this@MainActivity,
                HydraLinkGuardService.isGuardActive(this@MainActivity)
            ).toString()

        @Keep
        @JavascriptInterface
        fun setBackgroundGuard(enabled: Boolean): Boolean {
            return try {
                HydraLinkGuardService.setEnabled(this@MainActivity, enabled)
                if (enabled) {
                    val intent = Intent(this@MainActivity, HydraLinkGuardService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(intent)
                    } else {
                        startService(intent)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        runOnUiThread {
                            if (!requestingNotificationPermission) {
                                requestingNotificationPermission = true
                                requestPermissions(
                                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                                    REQUEST_NOTIFICATIONS
                                )
                            }
                        }
                    }
                } else {
                    stopService(Intent(this@MainActivity, HydraLinkGuardService::class.java))
                }
                true
            } catch (error: RuntimeException) {
                if (enabled) HydraLinkGuardService.setEnabled(this@MainActivity, false)
                android.util.Log.e(TAG, "Could not update the background guard state.", error)
                false
            }
        }

        @Keep
        @JavascriptInterface
        fun startBackgroundGuard(): Boolean = setBackgroundGuard(true)

        @Keep
        @JavascriptInterface
        fun stopBackgroundGuard(): Boolean = setBackgroundGuard(false)

        @Keep
        @JavascriptInterface
        fun signInWithGoogle(webClientId: String?) {
            startGoogleSignIn(webClientId)
        }

        @Keep
        @JavascriptInterface
        fun signInWithGoogle() {
            startGoogleSignIn(null)
        }

        @Keep
        @JavascriptInterface
        fun openSimSettings() {
            val intent = try {
                Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
            } catch (_: RuntimeException) {
                Intent(Settings.ACTION_WIRELESS_SETTINGS)
            }.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                try {
                    startActivity(
                        Intent(Settings.ACTION_WIRELESS_SETTINGS).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                } catch (_: ActivityNotFoundException) {
                    // The settings app is unavailable.
                }
            }
        }
    }

    private fun startGoogleSignIn(webClientId: String?) {
        val clientId = webClientId?.takeIf(String::isNotBlank)
            ?: BuildConfig.GOOGLE_WEB_CLIENT_ID.takeIf(String::isNotBlank)
            ?: DEFAULT_GOOGLE_WEB_CLIENT_ID
        runOnUiThread { requestGoogleCredential(clientId, useAccountPicker = false) }
    }

    private fun requestGoogleCredential(clientId: String, useAccountPicker: Boolean) {
        try {
            val requestBuilder = GetCredentialRequest.Builder()
            if (useAccountPicker) {
                requestBuilder.addCredentialOption(
                    GetSignInWithGoogleOption.Builder(clientId).build()
                )
            } else {
                requestBuilder.addCredentialOption(
                    GetGoogleIdOption.Builder()
                        .setFilterByAuthorizedAccounts(false)
                        .setAutoSelectEnabled(false)
                        .setServerClientId(clientId)
                        .build()
                )
            }
            CredentialManager.create(this).getCredentialAsync(
                this,
                requestBuilder.build(),
                null,
                java.util.concurrent.Executor { command -> mainHandler.post(command) },
                object : CredentialManagerCallback<
                    GetCredentialResponse,
                    GetCredentialException
                > {
                    override fun onResult(result: GetCredentialResponse) {
                        try {
                            val credential = result.credential
                            if (credential !is CustomCredential ||
                                credential.type !=
                                GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                            ) {
                                throw IllegalStateException(
                                    "Google sign-in returned an unsupported credential."
                                )
                            }
                            val idToken = GoogleIdTokenCredential
                                .createFrom(credential.data)
                                .idToken
                            dispatchGoogleIdToken(idToken)
                        } catch (error: Exception) {
                            dispatchGoogleAuthError(
                                error.message ?: "Google sign-in failed."
                            )
                        }
                    }

                    override fun onError(e: GetCredentialException) {
                        if (!useAccountPicker && e is NoCredentialException) {
                            requestGoogleCredential(clientId, useAccountPicker = true)
                        } else {
                            dispatchGoogleAuthError(
                                e.message ?: "Google sign-in was cancelled or failed."
                            )
                        }
                    }
                }
            )
        } catch (error: Exception) {
            if (!useAccountPicker && error is NoCredentialException) {
                requestGoogleCredential(clientId, useAccountPicker = true)
            } else {
                dispatchGoogleAuthError(error.message ?: "Google sign-in failed.")
            }
        }
    }

    private fun dispatchGoogleIdToken(idToken: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed || !::webView.isInitialized) return@runOnUiThread
            showPortal()
            val token = JSONObject.quote(idToken)
            webView.evaluateJavascript(
                """
                (() => {
                  const idToken = $token;
                  window.dispatchEvent(new CustomEvent("hydralink:google-id-token", {
                    detail: { idToken }
                  }));
                  window.onHydraLinkGoogleToken?.(idToken);
                })();
                """.trimIndent(),
                null
            )
        }
    }

    private fun dispatchGoogleAuthError(message: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed || !::webView.isInitialized) return@runOnUiThread
            showPortal()
            val errorMessage = JSONObject.quote(message)
            webView.evaluateJavascript(
                """
                window.dispatchEvent(new CustomEvent("hydralink:google-auth-error", {
                  detail: { message: $errorMessage }
                }));
                """.trimIndent(),
                null
            )
        }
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
            HydraLinkGuardService.isGuardActive(this)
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
        val update: Runnable = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed || view !== webView || portalLoadFailed) return
                val telemetry = NetworkTelemetry.snapshot(
                    this@MainActivity,
                    HydraLinkGuardService.isGuardActive(this@MainActivity)
                )
                view.evaluateJavascript(
                    """
                    (() => {
                      const detail = JSON.parse(${JSONObject.quote(telemetry.toString())});
                      window.dispatchEvent(new CustomEvent("hydralink:telemetry", { detail }));
                      window.dispatchEvent(new CustomEvent("hydralink:guard-status", {
                        detail: { active: detail.guardActive }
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
            REQUEST_STARTUP_PERMISSIONS -> Unit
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
            error.errorCode == WebViewClient.ERROR_HOST_LOOKUP ||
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

    private fun isNativeBridgeOrigin(uri: Uri): Boolean =
        uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals(PORTAL_HOST, ignoreCase = true) &&
            (uri.port == -1 || uri.port == 443) &&
            uri.userInfo == null

    private fun isWebUrl(uri: Uri): Boolean =
        uri.scheme.equals("http", ignoreCase = true) ||
            uri.scheme.equals("https", ignoreCase = true)

    @Deprecated("Use the WebView history when available.")
    override fun onBackPressed() {
        if (oauthPopupWebView?.canGoBack() == true) {
            oauthPopupWebView?.goBack()
        } else if (oauthPopupWebView != null) {
            oauthPopupWebView?.let(::closeOAuthPopup)
        } else if (::webView.isInitialized && webView.canGoBack()) {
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
        oauthPopupWebView?.let {
            it.stopLoading()
            it.destroy()
            oauthPopupWebView = null
        }
        super.onDestroy()
    }

    private companion object {
        const val REQUEST_PHONE_STATE = 1001
        const val REQUEST_NOTIFICATIONS = 1002
        const val REQUEST_STARTUP_PERMISSIONS = 1003
        const val PORTAL_HOST = "hydralink-protocol-portal.vercel.app"
        const val TRUSTED_ORIGIN = "https://hydralink-protocol-portal.vercel.app"
        const val PORTAL_URL = "$TRUSTED_ORIGIN/partner"
        const val NATIVE_BRIDGE_NAME = "HydraLinkNative"
        const val DEFAULT_GOOGLE_WEB_CLIENT_ID =
            "869059105301-v3r1jcdn88m243nche2o2s3f5tefeme1.apps.googleusercontent.com"
        const val TAG = "MainActivity"
        const val MAX_CONNECTION_RETRIES = 2
        const val CONNECTION_RETRY_DELAY_MS = 1_500L
        const val TELEMETRY_UPDATE_INTERVAL_MS = 2_000L
    }
}
