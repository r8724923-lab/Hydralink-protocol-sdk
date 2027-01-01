package io.hydralink.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class HydraLinkGuardService : Service() {
    private val connectivityManager by lazy {
        getSystemService(ConnectivityManager::class.java)
    }
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var telemetryExecutor: ScheduledExecutorService? = null
    private var telemetryPushExecutor: ScheduledExecutorService? = null
    private var telemetryPushTask: ScheduledFuture<*>? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startInForeground()
        isRunning = true
        registerNetworkMonitor()
        NetworkTelemetry.snapshot(this, isGuardActive(this))
        telemetryExecutor = Executors.newSingleThreadScheduledExecutor().also { executor ->
            executor.scheduleAtFixedRate(
                { NetworkTelemetry.snapshot(this, isGuardActive(this)) },
                TELEMETRY_SAMPLE_INTERVAL_SECONDS,
                TELEMETRY_SAMPLE_INTERVAL_SECONDS,
                TimeUnit.SECONDS
            )
        }
        telemetryPushExecutor = Executors.newSingleThreadScheduledExecutor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        startInForeground()
        if (!isEnabled(this)) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        if (intent?.action == ACTION_START_TELEMETRY_PUSH) {
            val endpoint = intent.getStringExtra(EXTRA_TELEMETRY_ENDPOINT)
            val authToken = intent.getStringExtra(EXTRA_TELEMETRY_AUTH_TOKEN)
            if (endpoint == null || authToken == null ||
                !NetworkTelemetry.configurePush(endpoint, authToken)
            ) {
                NetworkTelemetry.clearPushConfiguration()
                Log.e(TAG, "Rejected invalid telemetry push configuration.")
                return START_STICKY
            }
            telemetryPushTask?.cancel(false)
            telemetryPushTask = telemetryPushExecutor?.scheduleAtFixedRate(
                { NetworkTelemetry.postSnapshot(this, isRunning) },
                TELEMETRY_PUSH_INTERVAL_SECONDS,
                TELEMETRY_PUSH_INTERVAL_SECONDS,
                TimeUnit.SECONDS
            )
        }
        updateNotification()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        networkCallback?.let(connectivityManager::unregisterNetworkCallback)
        networkCallback = null
        isRunning = false
        setEnabled(this, false)
        telemetryPushTask?.cancel(false)
        telemetryPushTask = null
        telemetryExecutor?.shutdownNow()
        telemetryExecutor = null
        telemetryPushExecutor?.shutdownNow()
        telemetryPushExecutor = null
        NetworkTelemetry.clearPushConfiguration()
        super.onDestroy()
    }

    private fun startInForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun registerNetworkMonitor() {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = updateNotification()
            override fun onLost(network: Network) = updateNotification()
            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) = updateNotification()
        }
        networkCallback = callback
        connectivityManager.registerDefaultNetworkCallback(callback)
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val capabilities = connectivityManager.getNetworkCapabilities(
            connectivityManager.activeNetwork
        )
        val cellularNeedsAttention =
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val settingsIntent = Intent(Settings.ACTION_WIRELESS_SETTINGS)
        val settingsPendingIntent = PendingIntent.getActivity(
            this,
            SETTINGS_REQUEST,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_guard)
            .setContentTitle("HydraLink Network Guard Active")
            .setContentText(
                if (cellularNeedsAttention) {
                    "Mobile data needs attention. Open SIM settings to switch networks."
                } else {
                    "Monitoring network connectivity."
                }
            )
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (cellularNeedsAttention) {
            notification.addAction(
                R.drawable.ic_stat_guard,
                "Switch SIM",
                settingsPendingIntent
            )
        }
        return notification.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "HydraLink Network Guard",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ongoing notification for the opt-in network guard."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    companion object {
        const val ACTION_START_TELEMETRY_PUSH =
            "io.hydralink.agent.action.START_TELEMETRY_PUSH"
        const val EXTRA_TELEMETRY_ENDPOINT = "telemetry_endpoint"
        const val EXTRA_TELEMETRY_AUTH_TOKEN = "telemetry_auth_token"

        private const val CHANNEL_ID = "hydralink_network_guard"
        private const val NOTIFICATION_ID = 4201
        private const val SETTINGS_REQUEST = 4202
        private const val PREFERENCES = "hydralink_guard"
        private const val ENABLED_KEY = "enabled"
        private const val TELEMETRY_SAMPLE_INTERVAL_SECONDS = 2L
        private const val TELEMETRY_PUSH_INTERVAL_SECONDS = 5L
        private const val TAG = "HydraLinkGuardService"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun setEnabled(context: Context, enabled: Boolean) {
            val saved = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(ENABLED_KEY, enabled)
                .commit()
            check(saved) { "Could not save the network guard preference." }
        }

        fun isEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(ENABLED_KEY, false)

        fun isGuardActive(context: Context): Boolean =
            isRunning && isEnabled(context)
    }
}
