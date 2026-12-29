package io.hydralink.sdk

import android.net.Network
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.TlsVersion
import org.json.JSONObject

data class ErasureDispatchResult(
    val settled: Boolean,
    val status: String,
    val settlementProofHash: String?,
    val erasureRecovered: Boolean,
    val elapsedMs: Double,
    val failOpenTriggered: Boolean,
    val httpStatus: Int,
)

/**
 * Splits serialized payloads into N equal-padded UTF-8/Base64 data shards + 1 XOR parity shard,
 * signs every HTTP payload strictly over "timestamp:nonce:rawBody" with HMAC-SHA256,
 * binds OkHttpClient directly to each OS Network.socketFactory with a 2500ms callTimeout,
 * and auto-syncs clock drift using the x-hl-server-time response header.
 */
class ErasurePacketEngine {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val serverClockOffsetMs = AtomicLong(0L)
    private val tlsSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
        .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
        .build()

    fun buildBoundClient(network: Network?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .callTimeout(2500, TimeUnit.MILLISECONDS)
            .connectTimeout(1200, TimeUnit.MILLISECONDS)
            .readTimeout(2000, TimeUnit.MILLISECONDS)
            .writeTimeout(2000, TimeUnit.MILLISECONDS)
            .connectionPool(ConnectionPool(4, 90, TimeUnit.SECONDS))
            .connectionSpecs(listOf(tlsSpec, ConnectionSpec.CLEARTEXT))

        if (network != null) {
            builder.socketFactory(network.socketFactory)
        }
        return builder.build()
    }

    /**
     * Generates N data shards + 1 XOR parity recovery shard (index N + 1).
     */
    fun shardWithParity(payloadUtf8: String, dataShardCount: Int): List<Pair<Int, String>> {
        val safeN = dataShardCount.coerceIn(1, 15)
        if (safeN == 1) {
            val rawBytes = payloadUtf8.toByteArray(StandardCharsets.UTF_8)
            val b64 = Base64.encodeToString(rawBytes, Base64.NO_WRAP)
            return listOf(1 to b64, 2 to b64) // Mirror shard acts as N+1 parity when N=1
        }

        val totalLen = payloadUtf8.length
        val step = (totalLen + safeN - 1) / safeN
        val rawSlices = ArrayList<ByteArray>(safeN)
        var maxByteLen = 1

        for (i in 0 until safeN) {
            val start = (i * step).coerceAtMost(totalLen)
            val end = ((i + 1) * step).coerceAtMost(totalLen)
            val sliceBytes = payloadUtf8.substring(start, end).toByteArray(StandardCharsets.UTF_8)
            rawSlices.add(sliceBytes)
            if (sliceBytes.size > maxByteLen) maxByteLen = sliceBytes.size
        }

        val parityBytes = ByteArray(maxByteLen)
        val out = ArrayList<Pair<Int, String>>(safeN + 1)

        for (i in 0 until safeN) {
            val padded = ByteArray(maxByteLen)
            val src = rawSlices[i]
            System.arraycopy(src, 0, padded, 0, src.size)
            for (b in 0 until maxByteLen) {
                parityBytes[b] = (parityBytes[b].toInt() xor padded[b].toInt()).toByte()
            }
            out.add((i + 1) to Base64.encodeToString(padded, Base64.NO_WRAP))
        }

        out.add((safeN + 1) to Base64.encodeToString(parityBytes, Base64.NO_WRAP))
        return out
    }

    suspend fun dispatchBondedErasure(
        endpointUrl: String,
        apiKey: String,
        hmacSecret: String,
        idempotencyKey: String,
        payloadJson: String,
        pipes: List<HydraLinkUndergroundSDK.BondedPipe>,
    ): ErasureDispatchResult = coroutineScope {
        val startedNs = System.nanoTime()
        val dataShardCount = pipes.size.coerceIn(1, 15)
        val totalChunks = dataShardCount + 1
        val shards = shardWithParity(payloadJson, dataShardCount)

        val responses = Collections.synchronizedList(ArrayList<ErasureDispatchResult>())
        val deferred = shards.mapIndexed { idx, (chunkIndex, b64Chunk) ->
            val pipe = pipes[idx % pipes.size]
            val isParity = chunkIndex == totalChunks
            async(Dispatchers.IO) {
                val res = sendSingleShard(
                    client = pipe.client,
                    ifaceName = pipe.ifaceId,
                    endpointUrl = endpointUrl,
                    apiKey = apiKey,
                    hmacSecret = hmacSecret,
                    idempotencyKey = idempotencyKey,
                    chunkIndex = chunkIndex,
                    totalChunks = totalChunks,
                    dataShards = dataShardCount,
                    isParity = isParity,
                    payloadChunk = b64Chunk,
                )
                responses.add(res)
                res
            }
        }

        val results = deferred.awaitAll()
        val totalElapsedMs = (System.nanoTime() - startedNs) / 1_000_000.0
        val settled = results.firstOrNull { it.settled }
        if (settled != null) {
            return@coroutineScope settled.copy(elapsedMs = totalElapsedMs)
        }

        val failOpen = results.firstOrNull { it.failOpenTriggered }
        if (failOpen != null) {
            return@coroutineScope failOpen.copy(elapsedMs = totalElapsedMs)
        }

        val last = results.lastOrNull()
        ErasureDispatchResult(
            settled = false,
            status = last?.status ?: "DISPATCH_FAILED",
            settlementProofHash = null,
            erasureRecovered = false,
            elapsedMs = totalElapsedMs,
            failOpenTriggered = false,
            httpStatus = last?.httpStatus ?: 0,
        )
    }

    private fun sendSingleShard(
        client: OkHttpClient,
        ifaceName: String,
        endpointUrl: String,
        apiKey: String,
        hmacSecret: String,
        idempotencyKey: String,
        chunkIndex: Int,
        totalChunks: Int,
        dataShards: Int,
        isParity: Boolean,
        payloadChunk: String,
    ): ErasureDispatchResult {
        val rawBody = JSONObject().apply {
            put("idempotency_key", idempotencyKey)
            put("chunk_index", chunkIndex)
            put("total_chunks", totalChunks)
            put("payload_chunk", payloadChunk)
            put("is_parity", isParity)
            put("data_shards", dataShards)
            put("erasure_encoding", "base64")
            put("iface", ifaceName)
        }.toString()

        val syncedEpochSec = ((System.currentTimeMillis() + serverClockOffsetMs.get()) / 1000L).toString()
        val nonce = UUID.randomUUID().toString()
        val signature = hmacSha256Hex(hmacSecret, "$syncedEpochSec:$nonce:$rawBody")

        val req = Request.Builder()
            .url(endpointUrl)
            .addHeader("Content-Type", "application/json")
            .addHeader("x-hydralink-key", apiKey)
            .addHeader("x-hl-timestamp", syncedEpochSec)
            .addHeader("x-hl-nonce", nonce)
            .addHeader("x-hl-hmac", signature)
            .addHeader("x-hl-iface", ifaceName)
            .post(rawBody.toRequestBody(jsonMediaType))
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                resp.header("x-hl-server-time")?.toLongOrNull()?.let { serverMs ->
                    serverClockOffsetMs.set(serverMs - System.currentTimeMillis())
                }
                val bodyStr = resp.body?.string().orEmpty()
                val json = if (bodyStr.startsWith("{")) JSONObject(bodyStr) else JSONObject()
                val status = json.optString("status", if (resp.isSuccessful) "OK" else "ERR_${resp.code}")
                val settled = status == "STITCHED_AND_SETTLED" || status == "DUPLICATE_DROPPED_ZERO_DOUBLE_DEBIT"
                ErasureDispatchResult(
                    settled = settled,
                    status = status,
                    settlementProofHash = json.optString("settlement_proof_hash").ifBlank { null },
                    erasureRecovered = json.optBoolean("erasure_recovered", false),
                    elapsedMs = json.optDouble("stitch_elapsed_ms", 0.0),
                    failOpenTriggered = json.optBoolean("fail_open_triggered", false),
                    httpStatus = resp.code,
                )
            }
        }.getOrElse { err ->
            ErasureDispatchResult(
                settled = false,
                status = "PIPE_TIMEOUT:${err.javaClass.simpleName}",
                settlementProofHash = null,
                erasureRecovered = false,
                elapsedMs = 2500.0,
                failOpenTriggered = false,
                httpStatus = 0,
            )
        }
    }

    fun hmacSha256Hex(secret: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(message.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
