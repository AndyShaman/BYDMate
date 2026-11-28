package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.VoiceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * OpenRouter speech-to-text client (`POST <baseUrl>/audio/transcriptions`) for online voice
 * languages, authenticated with the user's OpenRouter connection.
 */
class OpenRouterSttClient(
    http: OkHttpClient,
    private val connections: LlmConnectionResolver,
    private val model: String = STT_MODEL,
) {
    // Dedicated client with a per-utterance wall-clock cap so one slow/stalled upload never
    // hangs the continuous voice session.
    private val sttHttp = http.newBuilder().callTimeout(CALL_TIMEOUT_SEC, TimeUnit.SECONDS).build()

    /** Non-blocking availability cache read by the cloud ASR engine's [cloudReady] gate. */
    @Volatile
    var lastKnownConfigured: Boolean = true
        private set

    suspend fun configured(): Boolean =
        (connections.get(LlmConnectionResolver.ID_OPENROUTER) != null).also {
            lastKnownConfigured = it
        }

    suspend fun transcribe(
        samples: FloatArray,
        sampleRate: Int,
        language: VoiceLanguage,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val connection = connections.get(LlmConnectionResolver.ID_OPENROUTER)
            if (connection == null) {
                lastKnownConfigured = false
                throw IOException("OpenRouter STT: connection not configured")
            }
            lastKnownConfigured = true
            val wav = WavCodec.encodeWav(samples, sampleRate)
            val payload = JSONObject().apply {
                put("model", model)
                put(
                    "input_audio",
                    JSONObject().apply {
                        put("data", Base64.getEncoder().encodeToString(wav))
                        put("format", "wav")
                    },
                )
                put("language", language.code)
            }
            val url = "${connection.baseUrl.trimEnd('/')}/audio/transcriptions"
            val request = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer ${connection.apiKey}")
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            sttHttp.newCall(request).execute().use { resp ->
                val rawBody = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                if (!resp.isSuccessful) {
                    val snippet = rawBody.take(MAX_ERROR_CHARS).trim()
                    throw IOException(
                        if (snippet.isEmpty()) "OpenRouter STT HTTP ${resp.code}"
                        else "OpenRouter STT HTTP ${resp.code}: $snippet",
                    )
                }
                val json = JSONObject(rawBody)
                if (json.isNull("text")) "" else json.optString("text", "").trim()
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    companion object {
        const val STT_MODEL = "google/gemini-3.5-transcribe"
        private const val CALL_TIMEOUT_SEC = 10L
        private const val MAX_ERROR_CHARS = 500
        private val JSON_MEDIA = "application/json".toMediaType()
    }
}
