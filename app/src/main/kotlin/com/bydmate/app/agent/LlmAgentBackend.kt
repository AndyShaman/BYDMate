package com.bydmate.app.agent

import android.util.Log
import com.bydmate.app.data.remote.LlmHttpException
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.diagnostics.Trace
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/** Backend failure with a short Russian message ready to be voiced to the driver. */
class LlmError(val userMessage: String, cause: Throwable? = null) : Exception(userMessage, cause)

/**
 * OpenAI-compatible [AgentBackend] over configurable connections (OpenRouter / Google /
 * custom). The primary connection is retried once on transient failures (timeout, 429,
 * 5xx); any remaining failure hands over to the fallback connection when one is set.
 * Both extra attempts are budgeted from the start of the turn ([RETRY_BUDGET_MS] /
 * [FALLBACK_BUDGET_MS]): an attempt that already burned its call timeout means a dead
 * network, and the driver must hear an honest failure instead of minutes of silence.
 */
@Singleton
class LlmAgentBackend @Inject constructor(
    private val client: OpenRouterClient,
    private val connections: LlmConnectionResolver,
) : AgentBackend {

    /** Test seam — deterministic clock for the retry/fallback budgets. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    override suspend fun isConfigured(): Boolean = connections.primary() != null

    override suspend fun prewarm() {
        connections.primary()?.let { client.prewarm(it.baseUrl) }
    }

    override suspend fun chat(
        messages: List<AgentMessage>,
        tools: JSONArray?,
        onDelta: ((String) -> Unit)?,
    ): Result<AgentReply> {
        val primary = connections.primary()
            ?: return Result.failure(LlmError(AgentOrchestrator.NOT_CONFIGURED_TEXT))
        var forwarded = false
        val guarded: ((String) -> Unit)? = onDelta?.let { cb -> { d -> forwarded = true; cb(d) } }

        val startedAt = nowMs()

        // The provider extras (reasoning off etc.) are a latency optimisation, not a
        // requirement: a model or upstream that rejects them with 400 gets the plain request
        // once, so a field the provider does not know can never silence the agent.
        suspend fun attempt(conn: LlmConnection): Result<AgentReply> {
            // The cache breakpoint is OpenRouter/Anthropic wire syntax; a custom endpoint or
            // Google direct gets the plain string content it understands. Gemini gets none either: there
            // the breakpoint creates the cache synchronously inside the request (+1.3 s to the
            // first token, measured 2026-09-25), the cache lives 5 minutes from that write, and a
            // read saves only ~60 ms over no cache at all, so every turn after a pause paid the write.
            val wire = toWire(messages, cacheStaticPrefix = cachesStaticPrefix(conn))
            val first = call(conn, wire, tools, guarded, withExtras = true)
            if (first.isSuccess || forwarded || !rejectedExtras(conn, first, guarded != null)) return first
            Log.w(TAG, "provider ${conn.id} rejected request extras (HTTP 400), retrying plain")
            // The plain retry drops cache_control too: it lives inside the message content, not
            // in the extras, so a model that rejects the breakpoint would fail the retry with
            // the identical body and the agent would go silent instead of losing caching only.
            return call(conn, toWire(messages), tools, guarded, withExtras = false)
        }

        // HTTP 200 with no text, no tool calls and finish_reason "error" is an upstream hiccup
        // (seen on OpenRouter/Gemini) wearing a success status, not a real answer: treated as
        // transient and retried like a 5xx/429 — but never once a delta already reached the
        // caller, same as the forwarded guard everywhere else in this method.
        fun isEmptyErrorReply(result: Result<AgentReply>): Boolean {
            val reply = result.getOrNull() ?: return false
            return !forwarded && reply.finishReason == FINISH_REASON_ERROR &&
                reply.content.isNullOrBlank() && reply.toolCalls.isEmpty()
        }

        var result = attempt(primary)
        if (result.isSuccess && !isEmptyErrorReply(result)) return result
        // Once a delta reached the caller the user has heard the beginning: replaying the
        // request (retry or fallback) would speak it twice. Fail fast instead.
        if (forwarded) return interrupted(result)
        val fallback = connections.fallback()
        // When primary already timed out (e.g. TTFB blackhole) and a fallback connection exists,
        // hand over to the fallback immediately instead of burning a second timeout on the same host.
        val skipRetryForTimeout = result.exceptionOrNull() is java.net.SocketTimeoutException && fallback != null
        val retryable = isTransient(result.exceptionOrNull()) || isEmptyErrorReply(result)
        if (!skipRetryForTimeout && retryable && nowMs() - startedAt < RETRY_BUDGET_MS) {
            if (isEmptyErrorReply(result)) Log.w(TAG, "empty reply with finish_reason=error, retrying")
            result = attempt(primary)
            if (result.isSuccess && !isEmptyErrorReply(result)) return result
            if (forwarded) return interrupted(result)
        }
        if (fallback != null && nowMs() - startedAt < FALLBACK_BUDGET_MS) {
            result = attempt(fallback)
            if (result.isSuccess && !isEmptyErrorReply(result)) return result
            if (forwarded) return interrupted(result)
        }
        // Still an empty/error reply after every attempt: hand it back as-is, success and all —
        // AgentOrchestrator turns a blank answer into "Пустой ответ модели" itself, same as
        // before this retry existed, instead of a new LlmError text here.
        if (result.isSuccess) return result
        val cause = result.exceptionOrNull()
        return Result.failure(LlmError(userMessage(cause), cause))
    }

    private fun interrupted(result: Result<AgentReply>): Result<AgentReply> =
        Result.failure(LlmError(ERR_INTERRUPTED, result.exceptionOrNull()))

    private suspend fun call(
        conn: LlmConnection,
        wire: JSONArray,
        tools: JSONArray?,
        onDelta: ((String) -> Unit)?,
        withExtras: Boolean,
    ): Result<AgentReply> {
        val startMs = nowMs()
        return (
            if (onDelta != null) client.chatStream(
                conn.baseUrl, conn.apiKey, conn.model, wire, tools,
                if (withExtras) providerExtras(conn, streaming = true) else null, onDelta,
            )
            else client.chatRaw(
                conn.baseUrl, conn.apiKey, conn.model, wire, tools,
                if (withExtras) providerExtras(conn, streaming = false) else null,
            )
        ).map { parseReply(it) }.also { result ->
            val tookMs = nowMs() - startMs
            if (result.isFailure || tookMs > Trace.SLOW_CALL_MS) {
                Trace.call("llm", conn.baseUrl.toHttpUrlOrNull()?.host ?: conn.id, tookMs, result.exceptionOrNull())
            }
        }
    }

    private fun rejectedExtras(conn: LlmConnection, result: Result<AgentReply>, streaming: Boolean): Boolean {
        val e = result.exceptionOrNull()
        return e is LlmHttpException && e.code == 400 && providerExtras(conn, streaming) != null
    }

    private fun isTransient(e: Throwable?): Boolean = when {
        e is LlmHttpException -> e.code == 429 || e.code >= 500
        e is java.io.IOException -> true
        else -> false
    }

    // Not an HTTP error (network, malformed body) maps to code 0 and lands in the generic text.
    private fun userMessage(e: Throwable?): String = when ((e as? LlmHttpException)?.code ?: 0) {
        401, 403 -> ERR_BAD_KEY
        429 -> ERR_RATE_LIMIT
        in 500..Int.MAX_VALUE -> ERR_SERVER_UNAVAILABLE
        402 -> ERR_NO_FUNDS
        404 -> ERR_MODEL_NOT_FOUND
        400 -> ERR_BAD_REQUEST
        else -> ERR_NO_CONNECTION
    }

    companion object {
        private const val TAG = "LlmAgentBackend"

        internal const val ERR_BAD_KEY = "Ключ подключения не подходит, проверь настройки"
        internal const val ERR_RATE_LIMIT = "Лимит запросов исчерпан, попробуй позже"
        internal const val ERR_SERVER_UNAVAILABLE = "Сервер модели недоступен, попробуй позже"
        internal const val ERR_NO_FUNDS = "У провайдера модели закончились средства: пополни баланс или лимит ключа"
        internal const val ERR_MODEL_NOT_FOUND =
            "Провайдер не нашёл модель или она не работает с инструментами, выбери другую в настройках"
        internal const val ERR_BAD_REQUEST =
            "Провайдер отклонил запрос: проверь название модели в настройках или выбери другую"
        internal const val ERR_NO_CONNECTION = AgentOrchestrator.NO_CONNECTION_TEXT
        internal const val ERR_INTERRUPTED = "Ответ оборвался, попробуй ещё раз"
        /** A retry only pays off while the turn is still young; past this the network is the
         *  problem, not the request. */
        internal const val RETRY_BUDGET_MS = 10_000L
        /** Hard cap for starting a fallback attempt, counted from the start of the turn. */
        internal const val FALLBACK_BUDGET_MS = 20_000L
        /** finish_reason value for an upstream hiccup reported as HTTP 200, no answer. */
        private const val FINISH_REASON_ERROR = "error"

        /** Provider-specific payload fields that cut latency: reasoning off where the provider
         *  supports switching it off, usage stats in the stream to check prompt caching in the
         *  field. A custom endpoint speaks an unknown dialect — it sends only what the user
         *  typed into the extra-parameters field (#167). */
        internal fun providerExtras(conn: LlmConnection, streaming: Boolean): JSONObject? = when (conn.id) {
            // "none" is rejected by models with mandatory reasoning (Gemini 3 Flash), "minimal" is not.
            LlmConnectionResolver.ID_OPENROUTER -> JSONObject()
                .put("reasoning", JSONObject().put("effort", "minimal").put("exclude", true))
                // Route to the fastest provider serving the model: the driver waits for the
                // first spoken word, and providers of the same model differ by seconds.
                .put("provider", JSONObject().put("sort", "latency"))
                // stream_options is only legal alongside stream=true; a non-streaming request
                // carrying it is rejected as an invalid request by OpenAI-compatible endpoints.
                .also { if (streaming) it.put("stream_options", JSONObject().put("include_usage", true)) }
            LlmConnectionResolver.ID_GOOGLE -> JSONObject()
                .put("reasoning_effort", "minimal")
                .also { if (streaming) it.put("stream_options", JSONObject().put("include_usage", true)) }
            LlmConnectionResolver.ID_CUSTOM -> parseExtraJson(conn.extraJson).also {
                if (it == null && conn.extraJson.isNotBlank()) Log.w(TAG, "custom extra params ignored: not a JSON object")
            }
            else -> null
        }

        /** User-typed extra request fields; anything but a JSON object is ignored (the field is
         *  edited by hand, so a half-typed value must not break the turn). */
        private val RESERVED_EXTRA_KEYS = listOf("model", "messages", "tools", "stream")

        internal fun parseExtraJson(raw: String): JSONObject? {
            val text = raw.trim()
            if (text.isEmpty()) return null
            return try {
                // Extras are merged last in buildPayload, so the core request fields must
                // stay ours — a typo like {"model": ...} would silently reroute the turn.
                JSONObject(text).also { obj -> RESERVED_EXTRA_KEYS.forEach { obj.remove(it) } }
            } catch (e: org.json.JSONException) {
                null
            }
        }

        /** Whether [conn] gets the cache breakpoint: OpenRouter only, and not for Gemini models
         *  (see the call site in chat()). */
        internal fun cachesStaticPrefix(conn: LlmConnection): Boolean =
            conn.id == LlmConnectionResolver.ID_OPENROUTER && !conn.model.startsWith(GEMINI_MODEL_PREFIX)

        private const val GEMINI_MODEL_PREFIX = "google/gemini"

        /**
         * OpenRouter wire encoding of the message history. With [cacheStaticPrefix] the FIRST
         * system message (the orchestrator puts the unchanging prompt there, everything that
         * moves in a second one) is sent as a content part carrying an ephemeral cache_control
         * breakpoint, so the provider can serve the tool schemas + prompt from its cache
         * instead of re-reading them on every turn.
         */
        internal fun toWire(messages: List<AgentMessage>, cacheStaticPrefix: Boolean = false): JSONArray = JSONArray().apply {
            var breakpointLeft = cacheStaticPrefix
            messages.forEach { m ->
                put(JSONObject().apply {
                    when (m) {
                        is AgentMessage.System -> {
                            put("role", "system")
                            put("content", systemContent(m.content, breakpointLeft))
                            breakpointLeft = false
                        }
                        is AgentMessage.User -> { put("role", "user"); put("content", m.content) }
                        is AgentMessage.Assistant -> {
                            put("role", "assistant")
                            put("content", m.content ?: JSONObject.NULL)
                            if (m.toolCalls.isNotEmpty()) {
                                put("tool_calls", JSONArray().apply {
                                    m.toolCalls.forEach { tc ->
                                        put(JSONObject().apply {
                                            put("id", tc.id)
                                            put("type", "function")
                                            put("function", JSONObject().apply {
                                                put("name", tc.name)
                                                put("arguments", tc.arguments)
                                            })
                                        })
                                    }
                                })
                            }
                        }
                        is AgentMessage.Tool -> {
                            put("role", "tool")
                            put("tool_call_id", m.toolCallId)
                            put("content", m.content)
                        }
                    }
                })
            }
        }

        /** System content: a plain string, or a single text part carrying the cache breakpoint. */
        private fun systemContent(content: String, withBreakpoint: Boolean): Any =
            if (!withBreakpoint) content
            else JSONArray().put(JSONObject()
                .put("type", "text")
                .put("text", content)
                .put("cache_control", JSONObject().put("type", "ephemeral")))

        /** Parses choices[0].message into [AgentReply]. */
        internal fun parseReply(message: JSONObject): AgentReply {
            val content = if (message.isNull("content")) null
                else message.optString("content").takeIf { it.isNotBlank() }
            val calls = mutableListOf<AgentToolCall>()
            message.optJSONArray("tool_calls")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val tc = arr.getJSONObject(i)
                    val fn = tc.getJSONObject("function")
                    calls += AgentToolCall(
                        id = tc.optString("id", "call_$i"),
                        name = fn.getString("name"),
                        arguments = fn.optString("arguments", "{}"),
                    )
                }
            }
            val finish = message.optString(OpenRouterClient.FINISH_REASON).takeIf { it.isNotBlank() }
            return AgentReply(content, calls, finish)
        }
    }
}
