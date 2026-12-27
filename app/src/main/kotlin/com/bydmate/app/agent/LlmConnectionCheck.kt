package com.bydmate.app.agent

import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.SettingsRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Stored connectivity-check state for one LLM connection slot. */
sealed interface CheckStatus {
    data object Unchecked : CheckStatus
    data class Ok(val atMs: Long) : CheckStatus
    data class Failed(val atMs: Long) : CheckStatus
}

/**
 * Verifies a configured LLM connection with a minimal prompt and persists the outcome per
 * connection id against a SHA-256 fingerprint of its credentials/endpoint, so any edit to
 * the key, URL, or model automatically invalidates the stored status back to [CheckStatus.Unchecked].
 */
@Singleton
class LlmConnectionCheck internal constructor(
    private val resolver: LlmConnectionResolver,
    private val client: OpenRouterClient,
    private val settingsRepository: SettingsRepository,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    @Inject
    constructor(
        resolver: LlmConnectionResolver,
        client: OpenRouterClient,
        settingsRepository: SettingsRepository,
    ) : this(resolver, client, settingsRepository, System::currentTimeMillis)

    private val mutex = Mutex()

    /** Signals [check] was called for a slot that is not configured (no network call was made). */
    class NotConfiguredException : IllegalStateException("Connection is not configured")

    /** Sends the probe prompt to [conn] without recording any status. */
    suspend fun probe(conn: LlmConnection): Result<Unit> {
        val messages = JSONArray().put(
            JSONObject().put("role", "user").put("content", PROBE_PROMPT)
        )
        return client.chatRaw(
            conn.baseUrl, conn.apiKey, conn.model, messages, null,
            extraHeaders = conn.extraHeaders,
        ).map { Unit }
    }

    /** Records [ok] against the exact [conn] that was probed. */
    suspend fun markChecked(conn: LlmConnection, ok: Boolean) {
        record(conn, ok = ok, atMs = nowMs())
    }

    /** Records [ok] against the currently stored credentials for [connId]; no-op when unconfigured. */
    suspend fun markChecked(connId: String, ok: Boolean) {
        val conn = resolver.get(connId) ?: return
        markChecked(conn, ok)
    }

    /** Sends the probe prompt to [id] and records the result. Fails with [NotConfiguredException] when unset. */
    suspend fun check(id: String): Result<Unit> {
        val conn = resolver.get(id) ?: return Result.failure(NotConfiguredException())
        val result = probe(conn)
        markChecked(conn, result.isSuccess)
        return result
    }

    /** Stored check status for [id], or [CheckStatus.Unchecked] if missing, unconfigured, or edited since. */
    suspend fun status(id: String): CheckStatus {
        val conn = resolver.get(id) ?: return CheckStatus.Unchecked
        val raw = settingsRepository.getString(SettingsRepository.KEY_LLM_CONNECTION_CHECKS, "")
        val root = parseRoot(raw)
        val entry = root.optJSONObject(id) ?: return CheckStatus.Unchecked
        if (entry.optString(FIELD_FP) != fingerprint(conn)) return CheckStatus.Unchecked
        val at = entry.optLong(FIELD_AT, -1L)
        if (at < 0L) return CheckStatus.Unchecked
        return if (entry.optBoolean(FIELD_OK)) CheckStatus.Ok(at) else CheckStatus.Failed(at)
    }

    private suspend fun record(conn: LlmConnection, ok: Boolean, atMs: Long) {
        mutex.withLock {
            val raw = settingsRepository.getString(SettingsRepository.KEY_LLM_CONNECTION_CHECKS, "")
            val root = parseRoot(raw)
            root.put(
                conn.id,
                JSONObject()
                    .put(FIELD_FP, fingerprint(conn))
                    .put(FIELD_OK, ok)
                    .put(FIELD_AT, atMs),
            )
            settingsRepository.setString(SettingsRepository.KEY_LLM_CONNECTION_CHECKS, root.toString())
        }
    }

    private fun parseRoot(raw: String): JSONObject =
        if (raw.isBlank()) JSONObject()
        else runCatching { JSONObject(raw) }.getOrElse { JSONObject() }

    private fun fingerprint(conn: LlmConnection): String {
        val input = "${conn.id}|${conn.baseUrl}|${conn.apiKey}|${conn.model}|${conn.extraHeaders}"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val PROBE_PROMPT = "Ответь одним словом: готов"
        private const val FIELD_FP = "fp"
        private const val FIELD_OK = "ok"
        private const val FIELD_AT = "at"
    }
}
