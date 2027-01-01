package io.hydralink.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.Uri
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal object NetworkTelemetry {
    private const val SAMPLE_INTERVAL_MS = 2_000L
    private const val MAX_ENDPOINT_LENGTH = 2_048
    private const val MAX_TOKEN_LENGTH = 4_096
    private const val TAG = "NetworkTelemetry"

    private var previousSampleTime = 0L
    private var previousRxBytes = TrafficStats.UNSUPPORTED.toLong()
    private var previousTxBytes = TrafficStats.UNSUPPORTED.toLong()
    private var rxMbps = 0.0
    private var txMbps = 0.0

    @Volatile
    private var pushConfiguration: PushConfiguration? = null

    @Synchronized
    fun initializeTrafficBaseline() {
        previousSampleTime = SystemClock.elapsedRealtime()
        previousRxBytes = TrafficStats.getTotalRxBytes()
        previousTxBytes = TrafficStats.getTotalTxBytes()
        rxMbps = 0.0
        txMbps = 0.0
    }

    @Synchronized
    fun snapshot(context: Context, isGuardRunning: Boolean): JSONObject {
        val nowElapsed = SystemClock.elapsedRealtime()
        val rxBytes = TrafficStats.getTotalRxBytes()
        val txBytes = TrafficStats.getTotalTxBytes()
        if (previousSampleTime == 0L) {
            previousSampleTime = nowElapsed
            previousRxBytes = rxBytes
            previousTxBytes = txBytes
        } else if (nowElapsed - previousSampleTime >= SAMPLE_INTERVAL_MS) {
            val elapsedSeconds = (nowElapsed - previousSampleTime) / 1_000.0
            rxMbps = throughputMbps(previousRxBytes, rxBytes, elapsedSeconds)
            txMbps = throughputMbps(previousTxBytes, txBytes, elapsedSeconds)
            previousSampleTime = nowElapsed
            previousRxBytes = rxBytes
            previousTxBytes = txBytes
        }

        val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = connectivityManager.getNetworkCapabilities(
            connectivityManager.activeNetwork
        )
        val online = capabilities?.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_INTERNET
        ) == true && (
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
        val transport = when {
            !online -> "Offline"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Cellular"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
            else -> "Offline"
        }
        val carriers = activeCarriers(context)

        return JSONObject()
            .put("online", online)
            .put("transport", transport)
            .put("sim1Carrier", carriers.first ?: JSONObject.NULL)
            .put("sim2Carrier", carriers.second ?: JSONObject.NULL)
            .put("rxMbps", rxMbps)
            .put("txMbps", txMbps)
            .put("latencyMs", JSONObject.NULL)
            .put("guardActive", isGuardRunning)
    }

    fun isAllowedEndpoint(endpoint: String): Boolean {
        if (endpoint.length !in 1..MAX_ENDPOINT_LENGTH) return false
        val uri = Uri.parse(endpoint)
        return uri.scheme == "https" &&
            uri.host.equals(PORTAL_HOST, ignoreCase = true) &&
            (uri.port == -1 || uri.port == 443) &&
            uri.userInfo == null &&
            uri.fragment == null
    }

    fun isValidPushConfiguration(endpoint: String, authToken: String): Boolean =
        isAllowedEndpoint(endpoint) &&
            authToken.isNotBlank() &&
            authToken.length <= MAX_TOKEN_LENGTH &&
            authToken.all { it.code in 0x21..0x7e }

    fun configurePush(endpoint: String, authToken: String): Boolean {
        if (!isValidPushConfiguration(endpoint, authToken)) return false
        pushConfiguration = PushConfiguration(endpoint, authToken)
        return true
    }

    fun clearPushConfiguration() {
        pushConfiguration = null
    }

    fun postSnapshot(context: Context, isGuardRunning: Boolean) {
        val configuration = pushConfiguration ?: return
        var connection: HttpURLConnection? = null
        try {
            connection = URL(configuration.endpoint).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty(
                "Authorization",
                "Bearer ${configuration.authToken}"
            )
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.bufferedWriter(Charsets.UTF_8).use {
                it.write(snapshot(context, isGuardRunning).toString())
            }
            val statusCode = connection.responseCode
            if (statusCode !in 200..299) {
                Log.w(TAG, "Telemetry endpoint returned HTTP $statusCode.")
            }
        } catch (error: IOException) {
            Log.w(TAG, "Could not post network telemetry.", error)
        } finally {
            connection?.disconnect()
        }
    }

    private fun throughputMbps(previousBytes: Long, currentBytes: Long, elapsedSeconds: Double) =
        if (previousBytes < 0 || currentBytes < previousBytes || elapsedSeconds <= 0.0) {
            0.0
        } else {
            ((currentBytes - previousBytes) * 8.0) / elapsedSeconds / 1_000_000.0
        }

    fun activeCarriers(context: Context): Pair<String?, String?> {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null to null
        }
        return try {
            val carriers = arrayOfNulls<String>(2)
            val subscriptionManager = SubscriptionManager.from(context)
            val subscriptions = subscriptionManager.activeSubscriptionInfoList.orEmpty()
            subscriptions.forEach { subscription ->
                val slot = subscription.simSlotIndex
                if (slot in carriers.indices && carriers[slot] == null) {
                    carriers[slot] = subscription.displayName?.toString()
                        ?.takeIf(String::isNotBlank)
                        ?: subscription.carrierName?.toString()
                            ?.takeIf(String::isNotBlank)
                }
            }
            if (subscriptions.size <= 1) {
                val telephonyManager = context.getSystemService(
                    android.telephony.TelephonyManager::class.java
                )
                carriers.indices.forEach { slot ->
                    if (carriers[slot] == null) {
                        val subscription = subscriptionManager
                            .getActiveSubscriptionInfoForSimSlotIndex(slot)
                            ?: subscriptions.firstOrNull { it.simSlotIndex == slot }
                        carriers[slot] = subscription?.let {
                            telephonyManager.createForSubscriptionId(it.subscriptionId)
                                .networkOperatorName
                                ?.takeIf(String::isNotBlank)
                        }
                    }
                }
            }
            carriers[0] to carriers[1]
        } catch (error: SecurityException) {
            Log.w(TAG, "SIM carrier names are unavailable without phone-state access.", error)
            null to null
        }
    }

    private data class PushConfiguration(
        val endpoint: String,
        val authToken: String
    )

    private const val PORTAL_HOST = "hydralink-protocol-portal.vercel.app"
}
