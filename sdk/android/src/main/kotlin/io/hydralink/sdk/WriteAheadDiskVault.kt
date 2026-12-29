package io.hydralink.sdk

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.json.JSONObject

data class VaultedTransaction(
    val idempotencyKey: String,
    val payloadJson: String,
    val endpointUrl: String,
    val originFallbackUrl: String,
    val apiKey: String,
    val hmacSecret: String,
    val createdAtEpochMs: Long,
    val sha256Checksum: String,
)

/**
 * Atomic Write-Ahead Disk Vault ensuring in-flight enterprise banking & fintech transactions
 * survive host app crashes, OOM kills, OS reboots, and prolonged carrier dead zones.
 */
class WriteAheadDiskVault(context: Context) {

    private val vaultDir: File = File(context.filesDir, "hydralink_wal_vault").apply {
        if (!exists()) mkdirs()
    }

    @Synchronized
    fun append(record: VaultedTransaction): Boolean {
        val checksum = sha256Hex("${record.idempotencyKey}:${record.payloadJson}")
        val envelope = JSONObject().apply {
            put("idempotencyKey", record.idempotencyKey)
            put("payloadJson", record.payloadJson)
            put("endpointUrl", record.endpointUrl)
            put("originFallbackUrl", record.originFallbackUrl)
            put("apiKey", record.apiKey)
            put("hmacSecret", record.hmacSecret)
            put("createdAtEpochMs", record.createdAtEpochMs)
            put("sha256Checksum", checksum)
        }

        val targetFile = File(vaultDir, "${sanitizeKey(record.idempotencyKey)}.wal")
        if (targetFile.exists()) {
            // Strict idempotency guard: preserve first committed WAL entry
            return true
        }

        val tempFile = File(vaultDir, "${sanitizeKey(record.idempotencyKey)}.wal.tmp")
        FileOutputStream(tempFile).use { fos ->
            fos.write(envelope.toString().toByteArray(StandardCharsets.UTF_8))
            fos.flush()
            fos.fd.sync()
        }
        return tempFile.renameTo(targetFile)
    }

    @Synchronized
    fun read(idempotencyKey: String): VaultedTransaction? {
        val targetFile = File(vaultDir, "${sanitizeKey(idempotencyKey)}.wal")
        if (!targetFile.exists()) return null
        return runCatching {
            val raw = targetFile.readText(StandardCharsets.UTF_8)
            val json = JSONObject(raw)
            val key = json.getString("idempotencyKey")
            val payload = json.getString("payloadJson")
            val storedChecksum = json.getString("sha256Checksum")
            val computed = sha256Hex("$key:$payload")
            if (storedChecksum != computed) {
                targetFile.delete()
                return null
            }
            VaultedTransaction(
                idempotencyKey = key,
                payloadJson = payload,
                endpointUrl = json.getString("endpointUrl"),
                originFallbackUrl = json.optString("originFallbackUrl", ""),
                apiKey = json.getString("apiKey"),
                hmacSecret = json.getString("hmacSecret"),
                createdAtEpochMs = json.getLong("createdAtEpochMs"),
                sha256Checksum = storedChecksum,
            )
        }.getOrNull()
    }

    @Synchronized
    fun listPendingKeys(): List<String> {
        return vaultDir.listFiles { _, name -> name.endsWith(".wal") }
            ?.sortedBy { it.lastModified() }
            ?.mapNotNull { file -> readByFile(file)?.idempotencyKey }
            ?: emptyList()
    }

    @Synchronized
    fun commitAndPurge(idempotencyKey: String): Boolean {
        val targetFile = File(vaultDir, "${sanitizeKey(idempotencyKey)}.wal")
        return if (targetFile.exists()) targetFile.delete() else true
    }

    private fun readByFile(file: File): VaultedTransaction? {
        return runCatching {
            val json = JSONObject(file.readText(StandardCharsets.UTF_8))
            VaultedTransaction(
                idempotencyKey = json.getString("idempotencyKey"),
                payloadJson = json.getString("payloadJson"),
                endpointUrl = json.getString("endpointUrl"),
                originFallbackUrl = json.optString("originFallbackUrl", ""),
                apiKey = json.getString("apiKey"),
                hmacSecret = json.getString("hmacSecret"),
                createdAtEpochMs = json.getLong("createdAtEpochMs"),
                sha256Checksum = json.getString("sha256Checksum"),
            )
        }.getOrNull()
    }

    private fun sanitizeKey(raw: String): String =
        raw.replace(Regex("[^a-zA-Z0-9._:-]"), "_").take(96)

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
