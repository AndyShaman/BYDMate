package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.AudioCapture
import com.bydmate.app.voice.GigaAmAsrEngine
import com.bydmate.app.voice.VoiceLanguage
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
        assertEquals(OpenRouterSttClient.FAST_STT_MODEL, body.getString("model"))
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

    // Live check 2026-11-29 (48 synthetic clips + a real in-car recording): gpt-4o-mini-transcribe
    // answers in ~1.6 s against ~3 s for Gemini and is as exact on pl/ro/de/tr/ar; on uk it
    // garbles words, on kk it is far worse and it rejects the code "uz" with HTTP 400.
    @Test
    fun `fast model for pl ro de tr ar, Gemini for uk kk uz`() {
        assertEquals("openai/gpt-4o-mini-transcribe", OpenRouterSttClient.FAST_STT_MODEL)
        assertEquals("google/gemini-3.5-transcribe", OpenRouterSttClient.STT_MODEL)
        val fast = listOf(VoiceLanguage.PL, VoiceLanguage.RO, VoiceLanguage.DE, VoiceLanguage.TR, VoiceLanguage.AR)
        val gemini = listOf(VoiceLanguage.UK, VoiceLanguage.KK, VoiceLanguage.UZ)
        fast.forEach { assertEquals(it.code, OpenRouterSttClient.FAST_STT_MODEL, OpenRouterSttClient.modelFor(it)) }
        gemini.forEach { assertEquals(it.code, OpenRouterSttClient.STT_MODEL, OpenRouterSttClient.modelFor(it)) }
    }

    @Test
    fun `transcribe sends the per-language model`() = runTest {
        stubConnection()
        val models = mutableListOf<String>()
        val (client, _) = clientWith { chain ->
            val buf = Buffer()
            chain.request().body!!.writeTo(buf)
            models += JSONObject(buf.readUtf8()).getString("model")
            jsonResponse(chain, 200, """{"text":"ok"}""")
        }

        client.transcribe(sampleUtterance, 16_000, VoiceLanguage.UZ)
        client.transcribe(sampleUtterance, 16_000, VoiceLanguage.TR)

        assertEquals(listOf(OpenRouterSttClient.STT_MODEL, OpenRouterSttClient.FAST_STT_MODEL), models)
    }

    // The capture channel holds the frames spoken while a cloud request runs; trySend drops the
    // newest frames once it is full. It must hold the longest request plus the VAD's closing
    // silence, or a phrase said right after the previous one is lost.
    @Test
    fun `capture buffer outlasts the longest cloud request`() {
        val bufferMs = AudioCapture.CAPTURE_BUFFER_FRAMES * AudioCapture.READ_CHUNK_MS
        val needMs = OpenRouterSttClient.CALL_TIMEOUT_SEC * 1000 + (GigaAmAsrEngine.VAD_MIN_SILENCE_SEC * 1000).toLong()
        assertTrue("buffer ${bufferMs}ms < request ${needMs}ms", bufferMs > needMs)
    }

    @Test
    fun `transcribe HTTP error message includes status code and never leaks response body`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .setBody("""{"error":"secret-token-xyz"}"""),
            )
            stubConnection(baseUrl = server.url("/api/v1").toString().trimEnd('/'))
            val client = OpenRouterSttClient(OkHttpClient(), connections)

            val result = client.transcribe(sampleUtterance, 16_000, VoiceLanguage.DE)

            assertTrue(result.isFailure)
            val msg = result.exceptionOrNull()?.message.orEmpty()
            assertTrue("expected status code 401 in message: $msg", "401" in msg)
            assertFalse("error message leaked response body: $msg", "secret-token-xyz" in msg)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `cancelling transcribe cancels the underlying HTTP call promptly`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"text":"late"}""")
                    .setBodyDelay(5, TimeUnit.SECONDS),
            )
            stubConnection(baseUrl = server.url("/api/v1").toString().trimEnd('/'))
            val callCanceled = CountDownLatch(1)
            val http = OkHttpClient.Builder()
                .eventListener(object : EventListener() {
                    override fun canceled(call: Call) {
                        callCanceled.countDown()
                    }
                })
                .build()
            val client = OpenRouterSttClient(http, connections)

            val startNs = System.nanoTime()
            val job = launch(Dispatchers.IO) {
                client.transcribe(sampleUtterance, 16_000, VoiceLanguage.DE)
            }
            assertNotNull("server never received request", server.takeRequest(2, TimeUnit.SECONDS))
            delay(200)
            job.cancel()
            job.join()
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)

            assertTrue("expected job to finish in under 1.5s, took ${elapsedMs}ms", elapsedMs < 1_500L)
            assertTrue("expected OkHttp call to be cancelled", callCanceled.await(1, TimeUnit.SECONDS))
        } finally {
            server.shutdown()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `follow refreshes lastKnownConfigured on every emission without calling transcribe`() = runTest {
        var requests = 0
        val (client, _) = clientWith { chain ->
            requests++
            jsonResponse(chain, 200, """{"text":"ok"}""")
        }
        val changes = MutableStateFlow(0)
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns null

        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            client.follow(changes)
        }
        assertFalse(client.lastKnownConfigured)

        stubConnection()
        changes.value = 1
        assertTrue(client.lastKnownConfigured)

        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns null
        changes.value = 2
        assertFalse(client.lastKnownConfigured)
        assertEquals(0, requests)

        job.cancel()
    }
}
