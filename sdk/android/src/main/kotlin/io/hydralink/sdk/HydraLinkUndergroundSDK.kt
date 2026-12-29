package io.hydralink.sdk

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.*
import okhttp3.CertificatePinner
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class TrafficClass {
    REALTIME_VOICE_VIDEO,
    CRITICAL_TRANSACTION,
    BULK_STREAM_DOWNLOAD,
    BACKGROUND_SYNC
}

data class SocketPipe(
    val id: String,
    val network: Network,
    val transport: String,
    val pool: ConnectionPool,
    val client: OkHttpClient,
    @Volatile var rttMs: Long = 35L,
    @Volatile var healthScore: Int = 100,
    @Volatile var weightPct: Int = 100,
    @Volatile var isSuspendedByCallOrUssd: Boolean = false,
    @Volatile var securityClean: Boolean = true,
    @Volatile var rebootCount: Int = 0
)

interface HydraLinkEventListener {
    fun onLowDataWarning(usedMb: Long, thresholdMb: Long)
    fun onInterfaceRebooted(ifaceId: String, recoveryMs: Long)
    fun onCallOrUssdPauseDetected(ifaceId: String, paused: Boolean)
    fun onMaliciousLinkBlocked(url: String, reason: String)
    fun onFailOpenBypass(txUuid: String, reason: String)
    fun onSubscriptionSuspended(reason: String)
    fun onNodeTerminatedRevoked()
}

class HydraLinkUndergroundSDK(
    private val context: Context,
    private val apiKey: String,
    private val hmacSecret: String,
    private val relayUrl: String,
    private val listener: HydraLinkEventListener? = null,
    private val pinnedSha256: String? = null
) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val pipes = ConcurrentHashMap<Network, SocketPipe>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ifaceCounter = AtomicInteger(0)
    private val activeCriticalCalls = AtomicInteger(0)
    private val lastNetworkActivityMs = AtomicLong(System.currentTimeMillis())
    private val coolerMode = AtomicReference("NORMAL")

    private val appPackageId: String = context.packageName
    private val deviceFingerprint: String by lazy {
        val raw = "${Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)}:$appPackageId"
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(24)
    }

    private val prefs by lazy {
        context.getSharedPreferences("hl_sdk_secure_state", Context.MODE_PRIVATE)
    }

    @Volatile private var lowDataAlertSent = false
    @Volatile private var isSuspendedUnpaid = false
    private val isTerminatedRevoked = AtomicBoolean(false)

    companion object {
        private const val MAX_MTU_SHARD_BYTES = 1150
        private const val STALL_THRESHOLD_MS = 150L
    }

    init {
        if (prefs.getBoolean("node_terminated_revoked", false)) {
            isTerminatedRevoked.set(true)
        }
    }

    fun startEngine(
        lowDataAutoRenewEnabled: Boolean = false,
        dataAlertThresholdMb: Long = 150L
    ) {
        if (isTerminatedRevoked.get()) {
            listener?.onNodeTerminatedRevoked()
            return
        }
        createNotificationChannel()
        discoverAndBindAllGlobalTransports()
        startEventDrivenWatchdog(lowDataAutoRenewEnabled, dataAlertThresholdMb)
    }

    private fun buildInterfaceClient(network: Network, pool: ConnectionPool): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .connectionPool(pool)
            .connectTimeout(1500L, TimeUnit.MILLISECONDS)
            .readTimeout(2500L, TimeUnit.MILLISECONDS)
            .writeTimeout(2500L, TimeUnit.MILLISECONDS)
            .socketFactory(network.socketFactory)

        val parsedHost = relayUrl.toHttpUrlOrNull()?.host
        if (!pinnedSha256.isNullOrBlank() && !parsedHost.isNullOrBlank()) {
            val pinner = CertificatePinner.Builder()
                .add(parsedHost, pinnedSha256)
                .build()
            builder.certificatePinner(pinner)
        }
        return builder.build()
    }

    private fun discoverAndBindAllGlobalTransports() {
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (isTerminatedRevoked.get()) return
                val caps = cm.getNetworkCapabilities(network)
                val type = when {
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "CELLULAR_SIM"
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "WIFI_ROUTER"
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ETHERNET_STARLINK"
                    Build.VERSION.SDK_INT >= 35 && caps?.hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE) == true -> "LEO_SATELLITE"
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_USB) == true -> "USB_TETHER"
                    caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "BONDED_VPN"
                    else -> "GLOBAL_PIPE"
                }
                val pool = ConnectionPool(6, 30, TimeUnit.SECONDS)
                val client = buildInterfaceClient(network, pool)
                val nextId = "IFACE_${ifaceCounter.getAndIncrement()}"
                val pipe = SocketPipe(nextId, network, type, pool, client)
                pipes[network] = pipe
                lastNetworkActivityMs.set(System.currentTimeMillis())
                scope.launch { probeAndHealPipe(pipe) }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val pipe = pipes[network] ?: return
                val suspended = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
                if (suspended && !pipe.isSuspendedByCallOrUssd) {
                    pipe.isSuspendedByCallOrUssd = true
                    pipe.healthScore = 0
                    pipe.pool.evictAll()
                    listener?.onCallOrUssdPauseDetected(pipe.id, true)
                    rebalanceWeights()
                } else if (!suspended && pipe.isSuspendedByCallOrUssd) {
                    pipe.isSuspendedByCallOrUssd = false
                    pipe.healthScore = 95
                    listener?.onCallOrUssdPauseDetected(pipe.id, false)
                    scope.launch { probeAndHealPipe(pipe) }
                }
            }

            override fun onLost(network: Network) {
                pipes.remove(network)?.pool?.evictAll()
                rebalanceWeights()
            }
        })
    }

    private suspend fun probeAndHealPipe(pipe: SocketPipe) {
        if (pipe.isSuspendedByCallOrUssd) return
        val healthUrl = relayUrl.toHttpUrlOrNull()?.newBuilder()?.addPathSegments("api/health")?.build()
            ?: return
        val t0 = System.nanoTime()
        try {
            val req = Request.Builder().url(healthUrl).head().build()
            pipe.client.newCall(req).execute().use { resp ->
                val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                pipe.rttMs = elapsedMs
                if (resp.isSuccessful && elapsedMs <= STALL_THRESHOLD_MS) {
                    pipe.healthScore = (100 - (elapsedMs / 3).toInt()).coerceIn(65, 100)
                } else {
                    evictAndHealStalledPipe(pipe, elapsedMs)
                }
            }
        } catch (_: Exception) {
            evictAndHealStalledPipe(pipe, 999L)
        }
        rebalanceWeights()
    }

    private fun evictAndHealStalledPipe(pipe: SocketPipe, stalledMs: Long) {
        val t0 = System.nanoTime()
        pipe.pool.evictAll()
        pipe.rebootCount += 1
        pipe.healthScore = if (stalledMs >= 999L) 15 else 55
        val recoveryMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(8L)
        listener?.onInterfaceRebooted(pipe.id, recoveryMs)
    }

    private fun startEventDrivenWatchdog(lowDataAutoRenewEnabled: Boolean, thresholdMb: Long) {
        scope.launch {
            while (isActive && !isTerminatedRevoked.get()) {
                val idleMs = System.currentTimeMillis() - lastNetworkActivityMs.get()
                delay(if (idleMs > 15_000L) 10_000L else 1_500L)
                if (!isSuspendedUnpaid && pipes.isNotEmpty()) {
                    pipes.values.forEach { pipe ->
                        if (idleMs <= 15_000L || pipe.healthScore < 70) {
                            launch { probeAndHealPipe(pipe) }
                        }
                    }
                    if (lowDataAutoRenewEnabled) {
                        checkCellularDataUsage(thresholdMb)
                    }
                }
            }
        }
    }

    private fun rebalanceWeights() {
        val active = pipes.values.filter { it.securityClean && !it.isSuspendedByCallOrUssd && it.healthScore > 0 }
        val total = active.sumOf { it.healthScore }.coerceAtLeast(1)
        pipes.values.forEach { p ->
            p.weightPct = if (p.securityClean && !p.isSuspendedByCallOrUssd && p.healthScore > 0) {
                ((p.healthScore * 100.0) / total).toInt()
            } else 0
        }
    }

    // LANE 1: REAL-TIME VOICE / VIDEO / GAMING UDP MIRRORING (<40ms)
    fun sendRealtimeMediaFrame(targetHost: String, targetPort: Int, rtpFrameBytes: ByteArray) {
        if (isTerminatedRevoked.get() || isSuspendedUnpaid) return
        lastNetworkActivityMs.set(System.currentTimeMillis())
        val activePipes = pipes.values.filter { it.weightPct > 0 }.sortedByDescending { it.weightPct }
        if (activePipes.isEmpty()) return

        val lanes = if (activePipes.size >= 2) {
            listOf(activePipes[0], activePipes[1])
        } else {
            listOf(activePipes[0], activePipes[0])
        }

        scope.launch {
            val addr = InetAddress.getByName(targetHost)
            lanes.forEach { pipe ->
                launch {
                    try {
                        DatagramSocket().use { udp ->
                            pipe.network.bindSocket(udp)
                            udp.send(DatagramPacket(rtpFrameBytes, rtpFrameBytes.size, addr, targetPort))
                        }
                    } catch (_: Exception) {}
                }
            }
        }
    }

    // LANE 2 & 4: CRITICAL TRANSACTIONS & BACKGROUND PAYLOADS
    fun sendProtectedPayload(
        sector: String,
        payload: String,
        txValueAmount: Double,
        fallbackDirectUrl: String,
        trafficClass: TrafficClass = TrafficClass.CRITICAL_TRANSACTION
    ) {
        lastNetworkActivityMs.set(System.currentTimeMillis())
        val txUuid = "HL-${UUID.randomUUID()}"
        val idempotencyKey = "IDEMP-$txUuid"

        if (isTerminatedRevoked.get()) {
            listener?.onNodeTerminatedRevoked()
            dispatchDirectFallback(txUuid, idempotencyKey, fallbackDirectUrl, payload)
            return
        }
        if (isSuspendedUnpaid) {
            listener?.onFailOpenBypass(txUuid, "TENANT_SUSPENDED_402_DIRECT_FALLBACK")
            dispatchDirectFallback(txUuid, idempotencyKey, fallbackDirectUrl, payload)
            return
        }

        val ingestUrl = relayUrl.toHttpUrlOrNull()?.newBuilder()?.addPathSegments("v1/bond/ingest")?.build()
        val activePipes = pipes.values.filter { it.weightPct > 0 }.sortedByDescending { it.weightPct }
        if (activePipes.isEmpty() || ingestUrl == null) {
            listener?.onFailOpenBypass(txUuid, "ZERO_ACTIVE_IP_PIPES_FALLBACK")
            dispatchDirectFallback(txUuid, idempotencyKey, fallbackDirectUrl, payload)
            return
        }

        dispatchDirectFallback(txUuid, idempotencyKey, fallbackDirectUrl, payload)

        val utf8Bytes = payload.toByteArray(Charsets.UTF_8)
        val laneCount = when {
            coolerMode.get() == "ADAPTIVE" -> 2
            activePipes.size == 1 -> 4
            else -> activePipes.size.coerceIn(2, 4)
        }
        val chunkSize = (utf8Bytes.size / laneCount).coerceIn(1, MAX_MTU_SHARD_BYTES)
        val shardBytesList = utf8Bytes.toList().chunked(chunkSize).map { it.toByteArray() }

        scope.launch {
            if (trafficClass == TrafficClass.BACKGROUND_SYNC && activeCriticalCalls.get() > 0) {
                delay(350L)
            }
            if (trafficClass == TrafficClass.CRITICAL_TRANSACTION) activeCriticalCalls.incrementAndGet()

            try {
                val settled = AtomicBoolean(false)
                val jobs = shardBytesList.mapIndexed { idx, shardBytes ->
                    async {
                        val pipe = activePipes[idx % activePipes.size]
                        val ts = System.currentTimeMillis().toString()
                        val nonce = UUID.randomUUID().toString()
                        val shardHash = sha256Hex(shardBytes)
                        val shardBase64 = android.util.Base64.encodeToString(shardBytes, android.util.Base64.NO_WRAP)

                        val rawJson = JSONObject().apply {
                            put("tx_uuid", txUuid)
                            put("idempotency_key", idempotencyKey)
                            put("sector", sector)
                            put("traffic_class", trafficClass.name)
                            put("chunk_index", idx + 1)
                            put("total_chunks", shardBytesList.size)
                            put("chunk_byte_length", shardBytes.size)
                            put("chunk_sha256", shardHash)
                            put("chunk_data_b64", shardBase64)
                            put("tx_value_ngn", txValueAmount)
                            put("iface_used", if (activePipes.size == 1) "${pipe.id}_LANE_${idx + 1}" else pipe.id)
                            put("carrier_type", pipe.transport)
                        }.toString()

                        val rawBodyBytes = rawJson.toByteArray(Charsets.UTF_8)
                        val req = Request.Builder()
                            .url(ingestUrl)
                            .addHeader("Idempotency-Key", idempotencyKey)
                            .addHeader("x-hydralink-key", apiKey)
                            .addHeader("x-hl-app-id", appPackageId)
                            .addHeader("x-hl-device-fp", deviceFingerprint)
                            .addHeader("x-hl-timestamp", ts)
                            .addHeader("x-hl-nonce", nonce)
                            .addHeader("x-hl-hmac", signRawBody(ts, nonce, rawBodyBytes))
                            .post(rawBodyBytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
                            .build()

                        val t0 = System.nanoTime()
                        try {
                            pipe.client.newCall(req).execute().use { resp ->
                                val rtt = (System.nanoTime() - t0) / 1_000_000L
                                pipe.rttMs = rtt
                                if (rtt > STALL_THRESHOLD_MS) evictAndHealStalledPipe(pipe, rtt)
                                resp.header("X-HL-Cooler-Mode")?.let { coolerMode.set(it) }

                                when (resp.code) {
                                    410 -> { triggerPermanentKillSwitch(); false }
                                    402 -> {
                                        isSuspendedUnpaid = true
                                        listener?.onSubscriptionSuspended("HTTP_402_TENANT_SUSPENDED")
                                        false
                                    }
                                    in 200..299 -> {
                                        val bodyStr = resp.body?.string().orEmpty()
                                        if (bodyStr.contains("STITCHED")) settled.set(true)
                                        true
                                    }
                                    else -> false
                                }
                            }
                        } catch (_: Exception) {
                            evictAndHealStalledPipe(pipe, 999L)
                            false
                        }
                    }
                }

                for (job in jobs) {
                    job.await()
                    if (settled.get() || isTerminatedRevoked.get() || isSuspendedUnpaid) {
                        jobs.forEach { if (it.isActive) it.cancel() }
                        break
                    }
                }
                if (settled.get()) {
                    WorkManager.getInstance(context).cancelUniqueWork(txUuid)
                }
            } finally {
                if (trafficClass == TrafficClass.CRITICAL_TRANSACTION) activeCriticalCalls.decrementAndGet()
            }
        }
    }

    // LANE 3: DIRECT-TO-ORIGIN BULK DOWNLOAD STRIPING (O(0) BACKEND LOAD)
    suspend fun downloadBulkRangeBonded(fileUrl: String, totalBytes: Long): ByteArray? =
        withContext(Dispatchers.IO) {
            lastNetworkActivityMs.set(System.currentTimeMillis())
            val activePipes = pipes.values.filter { it.weightPct > 0 }.sortedByDescending { it.weightPct }

            if (activePipes.isEmpty() || totalBytes <= 0L) return@withContext null

            val stripeCount = if (activePipes.size == 1) 4 else activePipes.size.coerceIn(2, 8)
            val partSize = totalBytes / stripeCount
            val parts = (0 until stripeCount).map { idx ->
                async {
                    val start = idx * partSize
                    val end = if (idx == stripeCount - 1) totalBytes - 1 else (start + partSize - 1)
                    val pipe = activePipes[idx % activePipes.size]
                    val req = Request.Builder()
                        .url(fileUrl)
                        .addHeader("Range", "bytes=$start-$end")
                        .build()
                    pipe.client.newCall(req).execute().use { it.body?.bytes() ?: ByteArray(0) }
                }
            }.awaitAll()

            val output = ByteArray(parts.sumOf { it.size })
            var offset = 0
            for (part in parts) {
                System.arraycopy(part, 0, output, offset, part.size)
                offset += part.size
            }
            output
        }

    // PROACTIVE MALICIOUS-LINK & PHISHING GUARD (<3ms)
    suspend fun checkUrlSafety(targetUrl: String): Boolean = withContext(Dispatchers.IO) {
        val checkEndpoint = relayUrl.toHttpUrlOrNull()?.newBuilder()
            ?.addPathSegments("api/sentinel/check-link")?.build()
            ?: return@withContext true
        val pipe = pipes.values.firstOrNull { it.weightPct > 0 } ?: return@withContext true
        try {
            val body = JSONObject().put("url", targetUrl).toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url(checkEndpoint)
                .addHeader("x-hydralink-key", apiKey)
                .post(body)
                .build()
            pipe.client.newCall(req).execute().use { resp ->
                val json = JSONObject(resp.body?.string().orEmpty())
                val safe = json.optBoolean("safe", true)
                if (!safe) {
                    val reason = json.optString("reason", "MALICIOUS_PHISHING_DOMAIN")
                    postSentinelNotification("HydraLink Cyber Sentinel Blocked Dangerous Link", "$targetUrl ($reason)")
                    listener?.onMaliciousLinkBlocked(targetUrl, reason)
                }
                safe
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun checkCellularDataUsage(thresholdMb: Long) {
        if (lowDataAlertSent || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val nsm = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
            val now = System.currentTimeMillis()
            val bucket = nsm.querySummaryForDevice(
                ConnectivityManager.TYPE_MOBILE,
                null,
                now - TimeUnit.HOURS.toMillis(24),
                now
            )
            val usedMb = (bucket.rxBytes + bucket.txBytes) / (1024L * 1024L)
            if (usedMb >= thresholdMb) {
                lowDataAlertSent = true
                postSentinelNotification("HydraLink Low-Data Threshold", "Mobile SIM used ${usedMb}MB today.")
                listener?.onLowDataWarning(usedMb, thresholdMb)
            }
        } catch (_: Exception) {}
    }

    private fun postSentinelNotification(title: String, text: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(context, "hydralink_sentinel")
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        nm.notify((System.currentTimeMillis() % 10000).toInt(), notif)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    "hydralink_sentinel",
                    "HydraLink Network & Cyber Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun signRawBody(timestamp: String, nonce: String, rawBodyBytes: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update("$timestamp:$nonce:".toByteArray(Charsets.UTF_8))
        return mac.doFinal(rawBodyBytes).joinToString("") { "%02x".format(it) }
    }

    private fun triggerPermanentKillSwitch() {
        if (isTerminatedRevoked.compareAndSet(false, true)) {
            prefs.edit().putBoolean("node_terminated_revoked", true).apply()
            pipes.values.forEach { it.pool.evictAll() }
            pipes.clear()
            WorkManager.getInstance(context).cancelAllWorkByTag("hydralink_bond")
            scope.cancel()
            listener?.onNodeTerminatedRevoked()
        }
    }

    private fun dispatchDirectFallback(txUuid: String, idempotencyKey: String, url: String, payload: String) {
        val backupWork = OneTimeWorkRequestBuilder<CrashProofWorker>()
            .addTag("hydralink_bond")
            .setInputData(workDataOf("url" to url, "payload" to payload, "idempotency_key" to idempotencyKey))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(txUuid, ExistingWorkPolicy.KEEP, backupWork)
    }
}

class CrashProofWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val url = inputData.getString("url") ?: return Result.failure()
        val payload = inputData.getString("payload") ?: return Result.failure()
        val idempotencyKey = inputData.getString("idempotency_key") ?: ""
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            if (idempotencyKey.isNotEmpty()) reqBuilder.addHeader("Idempotency-Key", idempotencyKey)
            val client = OkHttpClient.Builder().connectionSpecs(listOf(ConnectionSpec.MODERN_TLS)).build()
            if (client.newCall(reqBuilder.build()).execute().use { it.isSuccessful }) Result.success() else Result.retry()
        } catch (_: Exception) {
            Result.retry()
        }
    }
}
