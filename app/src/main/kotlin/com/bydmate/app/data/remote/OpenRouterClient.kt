package com.bydmate.app.data.remote

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** HTTP-level failure from an OpenAI-compatible endpoint; [code] lets callers tell auth/limit/server errors apart. */
class LlmHttpException(val code: Int) : IOException("LLM HTTP $code")

@Singleton
class OpenRouterClient @Inject constructor(
    private val httpClient: OkHttpClient
) {
    companion object {
        private const val TAG = "OpenRouterClient"
        private const val BASE_URL = "https://openrouter.ai/api/v1"
        private val JSON_MEDIA = "application/json".toMediaType()

        /** Key the choice's finish_reason is carried under, inside the message the agent parses. */
        internal const val FINISH_REASON = "finish_reason"

        private const val RAW_CALL_TIMEOUT_SEC = 15L
        private const val STREAM_CONNECT_TIMEOUT_SEC = 5L
        private const val STREAM_READ_TIMEOUT_SEC = 20L
        private const val STREAM_CALL_TIMEOUT_SEC = 45L

        /** Pre-first-byte (TTFB) deadline so a dead primary fails fast while fallback budget remains. */
        internal const val DEFAULT_TTFB_TIMEOUT_MS = 8_000L
    }

    /** Test seam for deterministic TTFB deadline tests. */
    internal var ttfbTimeoutMs: Long = DEFAULT_TTFB_TIMEOUT_MS

    /** Warms a pooled connection to the LLM host before the turn's first request, see [HttpPrewarm]. */
    fun prewarm(baseUrl: String) = HttpPrewarm.fire(httpClient, baseUrl)

    /**
     * Fetches a model list from any OpenAI-compatible endpoint (not just OpenRouter).
     * Parses {"data":[{"id":"..."},...]} and returns model ids.
     * Throws on network failure so the caller can map the exception to a user-readable message.
     */
    suspend fun fetchModelsFromUrl(baseUrl: String, apiKey: String): Result<List<String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = baseUrl.trimEnd('/') + "/models"
                val request = Request.Builder()
                    .url(url)
                    .addHeader("Authorization", "Bearer $apiKey")
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw LlmHttpException(response.code)
                    val body = response.body?.string().takeUnless { it.isNullOrBlank() }
                        ?: throw IOException("empty body")
                    val data = JSONObject(body).optJSONArray("data")
                        ?: return@use emptyList<String>()
                    (0 until data.length()).mapNotNull { i ->
                        data.getJSONObject(i).optString("id").takeUnless { it.isBlank() }
                    }
                }
            }
        }

    suspend fun fetchModels(apiKey: String): List<OpenRouterModel> = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$BASE_URL/models")
                .addHeader("Authorization", "Bearer $apiKey")
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: return@withContext emptyList()

                if (!response.isSuccessful) {
                    Log.w(TAG, "fetchModels HTTP ${response.code}")
                    return@withContext emptyList()
                }

                val json = JSONObject(body)
                val data = json.optJSONArray("data") ?: return@withContext emptyList()
                val models = mutableListOf<OpenRouterModel>()

                for (i in 0 until data.length()) {
                    val m = data.getJSONObject(i)
                    val id = m.optString("id", "")
                    val name = m.optString("name", id)
                    val pricing = m.optJSONObject("pricing")
                    val promptPrice = pricing?.optString("prompt", "0")?.toDoubleOrNull() ?: 0.0
                    // pricing.prompt is $/token, convert to $/1M tokens
                    val pricePerMillion = promptPrice * 1_000_000
                    models.add(OpenRouterModel(id = id, name = name, pricingPrompt = pricePerMillion))
                }

                // Sort: free first, then by price
                models.sortWith(compareBy({ it.pricingPrompt }, { it.name }))
                models
            }
        } catch (e: Exception) {
            Log.e(TAG, "fetchModels failed: ${e.message}")
            emptyList()
        }
    }

    /** Test seam: overrides the OpenRouter base URL. Production leaves it null. */
    internal var baseUrlForTest: String? = null

    /** Shared request body for [chatRaw] and [chatStream]. [extras] carries provider-specific
     *  fields (reasoning/thinking switches, stream_options) and is applied last, so a provider
     *  can override a base field too. */
    private fun buildPayload(
        modelId: String,
        messages: JSONArray,
        tools: JSONArray?,
        stream: Boolean,
        extras: JSONObject?,
    ): JSONObject = JSONObject().apply {
        put("model", modelId)
        put("messages", messages)
        if (tools != null && tools.length() > 0) put("tools", tools)
        put("temperature", 0.2)
        put("max_tokens", 1024)
        if (stream) put("stream", true)
        extras?.keys()?.forEach { put(it, extras.get(it)) }
    }

    /** POST [payload] to [baseUrl]/chat/completions with the OpenRouter headers; shared by
     *  [chatRaw] and [chatStream]. */
    private fun buildRequest(baseUrl: String, apiKey: String, payload: JSONObject): Request {
        val base = baseUrlForTest ?: baseUrl
        return Request.Builder()
            .url("$base/chat/completions")
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("HTTP-Referer", "https://github.com/AndyShaman/BYDMate")
            .addHeader("X-Title", "BYDMate")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
    }

    private val rawClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(STREAM_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(RAW_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Raw chat-completions call for the voice agent: full message history plus optional
     * tool schemas, against any OpenAI-compatible [baseUrl] (OpenRouter, Google, or a custom
     * endpoint). Returns choices[0].message (content and/or tool_calls). Enforces the same
     * [ttfbTimeoutMs] pre-response deadline as [chatStream] so a dead primary hands over to
     * fallback even when streaming is disabled (`onDelta == null`).
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun chatRaw(
        baseUrl: String,
        apiKey: String,
        modelId: String,
        messages: JSONArray,
        tools: JSONArray?,
        extras: JSONObject? = null,
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        val request = try {
            val payload = buildPayload(modelId, messages, tools, stream = false, extras = extras)
            buildRequest(baseUrl, apiKey, payload)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        val call = rawClient.newCall(request)
        val firstByteReceived = AtomicBoolean(false)
        val ttfbTimedOut = AtomicBoolean(false)
        val ttfbWatcher = if (!hasServerWebSearchTool(tools)) {
            launch {
                delay(ttfbTimeoutMs)
                if (firstByteReceived.compareAndSet(false, true)) {
                    ttfbTimedOut.set(true)
                    call.cancel()
                }
            }
        } else {
            null
        }
        val onFirstByte: () -> Unit = {
            if (firstByteReceived.compareAndSet(false, true)) ttfbWatcher?.cancel()
        }
        try {
            Result.success(awaitRawMessage(call, onFirstByte))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            val mapped = if (ttfbTimedOut.get()) {
                SocketTimeoutException("LLM TTFB timeout after ${ttfbTimeoutMs}ms")
            } else {
                e
            }
            Result.failure(mapped)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            ttfbWatcher?.cancel()
        }
    }

    /** Dedicated client for SSE: the shared 15s readTimeout is a between-token timeout and
     *  would cut long generations. Voice-tuned bounds: a between-token stall of 20s means the
     *  car's network degraded (OpenRouter sends keep-alive comments well within that), and
     *  45s is the worst-case hard cap for one voice round — a frozen orb for minutes is worse
     *  than an honest "не получилось". */
    private val streamClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .connectTimeout(STREAM_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(STREAM_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(STREAM_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    /** Streaming twin of chatRaw: same request shape plus stream=true, same result shape
     *  (choices[0].message equivalent), with content deltas forwarded to [onDelta] as they
     *  arrive. After the first tool_calls fragment content is no longer forwarded (a tool
     *  round must not be spoken), but it is still accumulated into the returned message. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun chatStream(
        baseUrl: String,
        apiKey: String,
        modelId: String,
        messages: JSONArray,
        tools: JSONArray?,
        extras: JSONObject? = null,
        onDelta: (String) -> Unit,
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        val call = try {
            val payload = buildPayload(modelId, messages, tools, stream = true, extras = extras)
            streamClient.newCall(buildRequest(baseUrl, apiKey, payload))
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }
        val firstByteReceived = AtomicBoolean(false)
        val ttfbTimedOut = AtomicBoolean(false)
        // A blocked call.execute()/readUtf8Line() never observes coroutine cancellation by itself.
        // A sibling watcher resumes on cancellation and cancels the OkHttp call immediately.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        val ttfbWatcher = launch {
            delay(ttfbTimeoutMs)
            if (firstByteReceived.compareAndSet(false, true)) {
                ttfbTimedOut.set(true)
                call.cancel()
            }
        }
        val onFirstByte: () -> Unit = {
            if (firstByteReceived.compareAndSet(false, true)) ttfbWatcher.cancel()
        }
        try {
            val message = call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    onFirstByte()
                    throw LlmHttpException(resp.code)
                }
                val body = resp.body ?: throw IOException("LLM: empty body")
                val source = body.source()
                // Wait for the first body byte under the TTFB deadline before handing off to readTimeout.
                source.request(1)
                onFirstByte()
                val isSse = body.contentType()?.subtype.orEmpty().contains("event-stream")
                if (isSse) readSse(source, onDelta) else parseWholeCompletion(body.string(), onDelta)
            }
            Result.success(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            val mapped = if (ttfbTimedOut.get()) {
                SocketTimeoutException("LLM TTFB timeout after ${ttfbTimeoutMs}ms")
            } else {
                e
            }
            Result.failure(mapped)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            ttfbWatcher.cancel()
            watcher.cancel()
        }
    }

    private fun readSse(source: BufferedSource, onDelta: (String) -> Unit): JSONObject {
        val content = StringBuilder()
        val toolCalls = LinkedHashMap<Int, JSONObject>()
        var forward = true
        var finishReason: String? = null
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (line.isBlank() || line.startsWith(":")) continue
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") break
            val chunkJson = runCatching { JSONObject(data) }.getOrNull() ?: continue
            chunkJson.optJSONObject("error")?.let { err ->
                throw IOException("LLM stream error: ${err.optString("message", "unknown")}")
            }
            // Last chunk when stream_options.include_usage is set: carries prompt_tokens_details
            // .cached_tokens, the only field that tells whether the provider reused the prompt cache.
            chunkJson.optJSONObject("usage")?.let { Log.i(TAG, "usage: $it") }
            val choices = chunkJson.optJSONArray("choices") ?: continue
            if (choices.length() == 0) continue
            val choice = choices.getJSONObject(0)
            // Why the model stopped: "length" means max_tokens cut the answer mid-sentence, and
            // the driver must be told instead of hearing a reply that simply stops.
            choice.optString("finish_reason").takeIf { it.isNotBlank() }?.let { finishReason = it }
            val delta = choice.optJSONObject("delta") ?: continue
            delta.optJSONArray("tool_calls")?.let { fragments ->
                forward = false
                mergeToolCallFragments(fragments, toolCalls)
            }
            if (!delta.isNull("content")) {
                val piece = delta.optString("content")
                if (piece.isNotEmpty()) {
                    content.append(piece)
                    if (forward) onDelta(piece)
                }
            }
        }
        val message = JSONObject()
        if (content.isNotEmpty()) message.put("content", content.toString())
        else message.put("content", JSONObject.NULL)
        if (toolCalls.isNotEmpty()) {
            val arr = JSONArray()
            toolCalls.values.forEach { arr.put(it) }
            message.put("tool_calls", arr)
        }
        finishReason?.let { message.put(FINISH_REASON, it) }
        return message
    }

    /** Tool calls arrive as fragments spread over chunks: merge them into [toolCalls] by index,
     *  appending the argument pieces in arrival order. */
    private fun mergeToolCallFragments(fragments: JSONArray, toolCalls: MutableMap<Int, JSONObject>) {
        for (i in 0 until fragments.length()) {
            val fragment = fragments.getJSONObject(i)
            val idx = fragment.optInt("index", i)
            val slot = toolCalls.getOrPut(idx) {
                JSONObject()
                    .put("type", "function")
                    .put("function", JSONObject().put("name", "").put("arguments", ""))
            }
            fragment.optString("id").takeIf { it.isNotBlank() }?.let { slot.put("id", it) }
            fragment.optJSONObject("function")?.let { fn ->
                val slotFn = slot.getJSONObject("function")
                fn.optString("name").takeIf { it.isNotBlank() }?.let { slotFn.put("name", it) }
                if (fn.has("arguments")) {
                    slotFn.put("arguments", slotFn.getString("arguments") + fn.optString("arguments"))
                }
            }
        }
    }
}

private fun JSONObject.withFinishReason(choice: JSONObject): JSONObject = apply {
    choice.optString("finish_reason").takeIf { it.isNotBlank() }?.let { put(OpenRouterClient.FINISH_REASON, it) }
}

private fun parseWholeCompletion(rawBody: String, onDelta: (String) -> Unit): JSONObject {
    val bodyStr = rawBody.takeUnless { it.isBlank() } ?: throw IOException("LLM: empty body")
    val choice = JSONObject(bodyStr).getJSONArray("choices").getJSONObject(0)
    val msg = choice.getJSONObject("message").withFinishReason(choice)
    if (!msg.isNull("content")) {
        msg.optString("content").takeIf { it.isNotEmpty() }?.let(onDelta)
    }
    return msg
}

@Suppress("TooGenericExceptionCaught") // OkHttp callback must surface any parse/IO error via continuation
private suspend fun awaitRawMessage(call: Call, onFirstByte: () -> Unit): JSONObject =
    suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val parsed = try {
                    readRawResponse(response, onFirstByte)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                    return
                }
                if (cont.isActive) cont.resume(parsed)
            }
        })
    }

private fun readRawResponse(response: Response, onFirstByte: () -> Unit): JSONObject =
    response.use { resp ->
        if (!resp.isSuccessful) {
            onFirstByte()
            throw LlmHttpException(resp.code)
        }
        val body = resp.body ?: throw IOException("LLM: empty body")
        // Keep the TTFB watcher armed until the first body byte arrives
        // (catches 200 OK headers followed by a stalled body).
        body.source().request(1)
        onFirstByte()
        val bodyStr = body.string().takeUnless { it.isNullOrBlank() } ?: throw IOException("LLM: empty body")
        val choice = JSONObject(bodyStr).getJSONArray("choices").getJSONObject(0)
        choice.getJSONObject("message").withFinishReason(choice)
    }

private fun hasServerWebSearchTool(tools: JSONArray?): Boolean {
    if (tools == null) return false
    for (i in 0 until tools.length()) {
        if (tools.optJSONObject(i)?.optString("type") == "openrouter:web_search") return true
    }
    return false
}
