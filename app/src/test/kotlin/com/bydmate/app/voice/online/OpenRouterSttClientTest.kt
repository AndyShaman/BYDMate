package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Base64

class OpenRouterSttClientTest {

    private val connections = mockk<LlmConnectionResolver>()
    private val sampleUtterance = floatArrayOf(0f, 0.25f, -0.25f, 0.5f)

    private fun stubConnection(
        baseUrl: String = "https://example.test/api/v1",
        apiKey: String = "k",
    ) {
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns
            LlmConnection(LlmConnectionResolver.ID_OPENROUTER, "OpenRouter", baseUrl, apiKey, "unused-model")
    }

    private fun jsonResponse(chain: Interceptor.Chain, code: Int, body: String): Response =
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Error")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun clientWith(interceptor: Interceptor): Pair<OpenRouterSttClient, OkHttpClient> {
        val http = OkHttpClient.Builder().addInterceptor(interceptor).build()
        return OpenRouterSttClient(http, connections) to http
    }

    @Test
    fun `transcribe posts base64 WAV and returns trimmed text`() = runTest {
        stubConnection()
        val capturedRequests = mutableListOf<Triple<String, String?, JSONObject>>()
        val (client, _) = clientWith { chain ->
            val req = chain.request()
            val buf = Buffer()
            req.body!!.writeTo(buf)
            capturedRequests += Triple(req.url.toString(), req.header("Authorization"), JSONObject(buf.readUtf8()))
            assertEquals("POST", req.method)
            jsonResponse(chain, 200, """{"text":"  Mach das Fenster auf. ","usage":{}}""")
        }

        val result = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.DE)

        assertTrue(result.isSuccess)
        assertEquals("Mach das Fenster auf.", result.getOrNull())
        assertEquals(1, capturedRequests.size)
        val (url, auth, body) = capturedRequests.single()
        assertEquals("https://example.test/api/v1/audio/transcriptions", url)
        assertEquals("Bearer k", auth)
        assertEquals(OpenRouterSttClient.STT_MODEL, body.getString("model"))
        assertEquals("de", body.getString("language"))
        val inputAudio = body.getJSONObject("input_audio")
        assertEquals("wav", inputAudio.getString("format"))
        assertEquals(
            Base64.getEncoder().encodeToString(WavCodec.encodeWav(sampleUtterance, 16_000)),
            inputAudio.getString("data"),
        )
    }

    @Test
    fun `transcribe returns empty string when text is empty or missing`() = runTest {
        stubConnection()
        val bodies = ArrayDeque(listOf("""{"text":""}""", """{"usage":{}}"""))
        val (client, _) = clientWith { chain ->
            jsonResponse(chain, 200, bodies.removeFirst())
        }

        val emptyText = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.DE)
        assertTrue(emptyText.isSuccess)
        assertEquals("", emptyText.getOrNull())

        val missingField = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.DE)
        assertTrue(missingField.isSuccess)
        assertEquals("", missingField.getOrNull())
    }

    @Test
    fun `transcribe returns failure containing status code on HTTP 401`() = runTest {
        stubConnection()
        val (client, _) = clientWith { chain ->
            jsonResponse(chain, 401, """{"error":{"message":"bad key"}}""")
        }

        val result = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.DE)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message?.contains("401") == true)
    }

    @Test
    fun `transcribe returns failure without throwing when interceptor throws IOException`() = runTest {
        stubConnection()
        val (client, _) = clientWith { _ -> throw IOException("network down") }

        val result = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.DE)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun `configured and transcribe reflect OpenRouter connection presence without sending requests`() = runTest {
        var requests = 0
        val (client, _) = clientWith { chain ->
            requests++
            jsonResponse(chain, 200, """{"text":"ok"}""")
        }

        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns null
        assertFalse(client.configured())
        val result = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.DE)
        assertTrue(result.isFailure)
        assertEquals(0, requests)

        stubConnection()
        assertTrue(client.configured())
    }

    @Test
    fun `STT_MODEL matches expected OpenRouter transcription model`() {
        assertEquals("google/gemini-3.5-transcribe", OpenRouterSttClient.STT_MODEL)
    }
}
