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
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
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
        val activeNetwork = connectivityManager.activeNetwork
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork)
        val cellularActive = capabilities?.hasTransport(
            NetworkCapabilities.TRANSPORT_CELLULAR
        ) == true
        val isOnline = capabilities != null &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && (
                cellularActive ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            )
        val transportName = when {
            !isOnline -> "Offline"
            cellularActive -> "Cellular"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
            else -> "Offline"
        }
        val carriers = activeCarriers(context, cellularActive)

        return JSONObject()
            .put("online", isOnline)
            .put("transport", transportName)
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

    fun activeCarriers(
        context: Context,
        cellularActive: Boolean = false
    ): Pair<String?, String?> {
        if (ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_STATE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return null to null
        }
        return try {
            val carriers = arrayOfNulls<String>(2)
            val subscriptionManager = context.getSystemService(
                Context.TELEPHONY_SUBSCRIPTION_SERVICE
            ) as? SubscriptionManager
            val subscriptions = subscriptionManager?.activeSubscriptionInfoList.orEmpty()
            val telephonyManager = context.getSystemService(
                Context.TELEPHONY_SERVICE
            ) as? TelephonyManager
            subscriptions.forEach { subscription ->
                val slot = subscription.simSlotIndex
                if (slot in carriers.indices && carriers[slot] == null) {
                    carriers[slot] = subscription.displayName?.toString()
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: subscription.carrierName?.toString()
                            ?.trim()
                            ?.takeIf(String::isNotEmpty)
                        ?: telephonyManager
                            ?.createForSubscriptionId(subscription.subscriptionId)
                            ?.networkOperatorName
                            ?.trim()
                            ?.takeIf(String::isNotEmpty)
                }
            }
            if (cellularActive && carriers[0] == null) {
                carriers[0] = telephonyManager?.networkOperatorName
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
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
