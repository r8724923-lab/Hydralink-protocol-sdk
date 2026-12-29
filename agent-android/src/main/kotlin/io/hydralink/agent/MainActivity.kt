package io.hydralink.agent

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private data class TransportCounts(val wifi: Int, val cellular: Int, val ethernet: Int) {
        val total: Int get() = wifi + cellular + ethernet

        override fun toString(): String =
            "Wi-Fi: $wifi, Cellular: $cellular, Ethernet: $ethernet"
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var heartbeatScheduler: ScheduledExecutorService? = null
    private var sessionToken: String? = null
    private var baseUrl: String? = null
    private lateinit var status: TextView
    private lateinit var root: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showLogin()
    }

    private fun showLogin() {
        root = newLayout()
        root.addView(label("HydraLink Agent"))
        root.addView(label("Sign in to your organization. Credentials are used once and are not stored."))

        val server = field("Server URL (https://...)")
        val organization = field("Organization Key")
        val passcode = field("Passcode", password = true)
        val trust = CheckBox(this).apply { text = "Trust This Device"; isChecked = false }
        status = label("Connection bonding will not start until you choose Start.")
        val login = Button(this).apply { text = "Sign In" }

        root.addView(server)
        root.addView(organization)
        root.addView(passcode)
        root.addView(trust)
        root.addView(login)
        root.addView(status)
        setContentView(scrollable(root))

        login.setOnClickListener {
            val url = server.text.toString().trim().trimEnd('/')
            val org = organization.text.toString().trim()
            val secret = passcode.text.toString()
            if (org.isBlank() || secret.isBlank() || !isSecureServerUrl(url)) {
                status.text = "Enter a valid HTTPS server URL, organization key, and passcode."
                return@setOnClickListener
            }
            login.isEnabled = false
            status.text = "Signing in..."
            executor.execute {
                val result = runCatching { postLogin(url, org, secret, trust.isChecked) }
                runOnUiThread {
                    login.isEnabled = true
                    passcode.text.clear()
                    result.onSuccess { token ->
                        baseUrl = url
                        sessionToken = token
                        showDashboard()
                    }.onFailure { error ->
                        status.text = "Sign-in failed: ${error.message ?: "server error"}"
                    }
                }
            }
        }
    }

    private fun showDashboard() {
        root = newLayout()
        root.addView(label("HydraLink Agent - connection status"))
        status = label("Signed in. Bonding is stopped.")
        root.addView(status)

        val start = Button(this).apply { text = "Start Connection Bonding" }
        val stop = Button(this).apply { text = "Stop & Sign Out"; isEnabled = false }
        root.addView(start)
        root.addView(stop)
        setContentView(scrollable(root))

        start.setOnClickListener {
            start.isEnabled = false
            stop.isEnabled = true
            status.text = "Bonding started. Connection status is shown locally."
            startHeartbeats()
        }
        stop.setOnClickListener {
            stopAndSignOut()
            showLogin()
        }
    }

    private fun startHeartbeats() {
        heartbeatScheduler?.shutdownNow()
        heartbeatScheduler = Executors.newSingleThreadScheduledExecutor().also { scheduler ->
            scheduler.scheduleAtFixedRate({
                val counts = activeTransportCounts()
                runOnUiThread { status.text = "Bonding active - $counts" }
                val url = baseUrl ?: return@scheduleAtFixedRate
                val token = sessionToken ?: return@scheduleAtFixedRate
                runCatching { postHeartbeat(url, token, counts.total) }
                    .onFailure { error ->
                        runOnUiThread {
                            status.text = "Bonding active - $counts - Sync failed: ${error.message}"
                        }
                    }
            }, 0, 5, TimeUnit.SECONDS)
        }
    }

    private fun activeTransportCounts(): TransportCounts {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        var wifi = 0
        var cellular = 0
        var ethernet = 0
        manager.allNetworks.forEach { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@forEach
            when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> wifi++
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> cellular++
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> ethernet++
            }
        }
        return TransportCounts(wifi, cellular, ethernet)
    }

    private fun postLogin(url: String, organization: String, passcode: String, trust: Boolean): String {
        val response = request(
            "$url/api/portal/login",
            JSONObject().put("organization_key", organization)
                .put("passcode", passcode)
                .put("trust_device", trust)
        )
        return response.optString("session_token").takeIf { it.isNotBlank() }
            ?: error("login response did not contain a session token")
    }

    private fun postHeartbeat(url: String, token: String, count: Int) {
        request(
            "$url/v1/bond/heartbeat",
            JSONObject().put("session_token", token).put("active_transport_count", count),
            token
        )
    }

    private fun request(url: String, body: JSONObject, token: String? = null): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("server returned HTTP $code")
            return if (response.isBlank()) JSONObject() else JSONObject(response)
        } finally {
            connection.disconnect()
        }
    }

    private fun stopAndSignOut() {
        heartbeatScheduler?.shutdownNow()
        heartbeatScheduler = null
        sessionToken = null
        baseUrl = null
    }

    private fun isSecureServerUrl(value: String): Boolean =
        runCatching {
            val url = URL(value)
            url.protocol == "https" || (url.protocol == "http" && url.host in setOf("localhost", "127.0.0.1"))
        }.getOrDefault(false)

    private fun newLayout() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(40, 48, 40, 32)
    }

    private fun field(hintText: String, password: Boolean = false) = EditText(this).apply {
        hint = hintText
        if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 16f
        setPadding(0, 12, 0, 12)
    }

    private fun scrollable(content: LinearLayout) = ScrollView(this).apply { addView(content) }

    override fun onDestroy() {
        stopAndSignOut()
        executor.shutdownNow()
        super.onDestroy()
    }
}
