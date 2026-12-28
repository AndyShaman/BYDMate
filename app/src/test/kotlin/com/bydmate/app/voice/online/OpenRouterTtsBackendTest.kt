package com.bydmate.app.voice.online

import com.bydmate.app.agent.LlmConnection
import com.bydmate.app.agent.LlmConnectionResolver
import com.bydmate.app.voice.TtsGender
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class OpenRouterTtsBackendTest {

    private lateinit var server: MockWebServer
    private val connections = mockk<LlmConnectionResolver>()
    private lateinit var backend: OpenRouterTtsBackend

    @Before fun setUp() {
        server = MockWebServer(); server.start()
        backend = OpenRouterTtsBackend(
            id = "gemini",
            model = "google/gemini-3.8-flash-tts",
            voiceFor = { if (it == TtsGender.MALE) "Charon" else "Kore" },
            http = OkHttpClient(),
            connections = connections,
        )
    }

    @After fun tearDown() { server.shutdown() }

    private fun stubConnection(
        baseUrl: String = server.url("/api/v1").toString().trimEnd('/'),
        apiKey: String = "sk-test",
    ) {
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns
            LlmConnection(LlmConnectionResolver.ID_OPENROUTER, "OpenRouter", baseUrl, apiKey, "unused-model")
    }

    private fun leInt(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    private fun leShort(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()

    /** Raw headerless PCM16LE mono -- [numSamples] int16 frames; 200 frames = 400 bytes > MIN_AUDIO_BYTES. */
    private fun rawPcm16(numSamples: Int = 200): ByteArray {
        val buf = ByteBuffer.allocate(numSamples * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(numSamples) { i -> buf.putShort((i * 100 % Short.MAX_VALUE).toShort()) }
        return buf.array()
    }

    /** Minimal valid mono PCM16 WAV (16kHz, 2 samples) -- just enough for WavCodec.decodeWav. */
    private fun minimalWav(): ByteArray {
        val data = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(1000).putShort(-1000).array()
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(leInt(4 + (8 + 16) + (8 + data.size)))
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        out.write(leInt(16))
        out.write(leShort(1)) // PCM
        out.write(leShort(1)) // mono
        out.write(leInt(16_000))
        out.write(leInt(16_000 * 2))
        out.write(leShort(2))
        out.write(leShort(16))
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(leInt(data.size))
        out.write(data)
        return out.toByteArray()
    }

    @Test
    fun `configured is true when OpenRouter connection is resolved`() = runTest {
        stubConnection()
        assertTrue(backend.configured())
    }

    @Test
    fun `prewarm sends one HEAD to the OpenRouter connection host`() = runTest {
        stubConnection()
        server.enqueue(MockResponse().setResponseCode(404))
        backend.prewarm()
        val head = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals("HEAD", head?.method)
        assertEquals("/api/v1", head?.path)
    }

    @Test
    fun `configured is false when OpenRouter is not set up`() = runTest {
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns null
        assertFalse(backend.configured())
    }

    @Test
    fun `synthesize posts model, male voice and pcm format to audio-speech`() = runTest {
        stubConnection(apiKey = "sk-abc")
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/pcm;rate=24000;channels=1")
            .setBody(Buffer().write(rawPcm16())))
        backend.synthesize("привет", TtsGender.MALE)
        val req = server.takeRequest()
        assertEquals("/api/v1/audio/speech", req.path)
        assertEquals("Bearer sk-abc", req.getHeader("Authorization"))
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("google/gemini-3.8-flash-tts", sent.getString("model"))
        assertEquals("привет", sent.getString("input"))
        assertEquals("Charon", sent.getString("voice"))
        assertEquals("pcm", sent.getString("response_format"))
    }

    @Test
    fun `synthesize uses the female voice for FEMALE gender`() = runTest {
        stubConnection()
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/pcm;rate=24000;channels=1")
            .setBody(Buffer().write(rawPcm16())))
        backend.synthesize("привет", TtsGender.FEMALE)
        val sent = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("Kore", sent.getString("voice"))
    }

    @Test
    fun `synthesize decodes a pcm response into TtsPcm`() = runTest {
        stubConnection()
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/pcm;rate=22050;channels=1")
            .setBody(Buffer().write(rawPcm16(200))))
        val pcm = backend.synthesize("привет", TtsGender.MALE)
        assertEquals(22_050, pcm.sampleRate)
        assertEquals(200, pcm.samples.size)
    }

    /** Mono PCM16 WAV of [numSamples] frames at [rate] Hz, large enough to pass MIN_AUDIO_BYTES. */
    private fun wavOf(numSamples: Int, rate: Int): ByteArray {
        val data = rawPcm16(numSamples)
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(leInt(4 + (8 + 16) + (8 + data.size)))
        out.write("WAVE".toByteArray(Charsets.US_ASCII))
        out.write("fmt ".toByteArray(Charsets.US_ASCII))
        out.write(leInt(16))
        out.write(leShort(1)) // PCM
        out.write(leShort(1)) // mono
        out.write(leInt(rate))
        out.write(leInt(rate * 2))
        out.write(leShort(2))
        out.write(leShort(16))
        out.write("data".toByteArray(Charsets.US_ASCII))
        out.write(leInt(data.size))
        out.write(data)
        return out.toByteArray()
    }

    // The Gemini 3.8 TTS family can hand back a WAV container where the 3.1 preview sent raw PCM;
    // played as raw PCM the 44-byte header is an audible click and the header's rate is ignored.
    @Test
    fun `synthesize decodes a WAV container returned for the pcm format`() = runTest {
        stubConnection()
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/wav")
            .setBody(Buffer().write(wavOf(numSamples = 200, rate = 22_050))))
        val pcm = backend.synthesize("привет", TtsGender.MALE)
        assertEquals(22_050, pcm.sampleRate)
        assertEquals(200, pcm.samples.size)
    }

    @Test
    fun `non-2xx response throws with the http code and error body in the message`() = runTest {
        stubConnection()
        server.enqueue(MockResponse()
            .setResponseCode(400)
            .setBody("""{"error":{"message":"ZodError: invalid response_format"}}"""))
        try {
            backend.synthesize("привет", TtsGender.MALE)
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue("message should contain 400", e.message!!.contains("400"))
            assertTrue("message should contain ZodError", e.message!!.contains("ZodError"))
        }
    }

    @Test
    fun `non-2xx response keeps the whole error text, not a 200-char cut`() = runTest {
        stubConnection()
        // Synthetic body: the old code cut the text at 200 characters and hid the reason.
        val body = "x".repeat(1_200) + "TAIL_MARKER"
        server.enqueue(MockResponse().setResponseCode(404).setBody(body))
        try {
            backend.synthesize("привет", TtsGender.MALE)
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            assertTrue("message should contain 404", e.message!!.contains("404"))
            assertTrue("message should contain the tail of the body", e.message!!.contains("TAIL_MARKER"))
        }
    }

    @Test
    fun `synthesize throws without a network call when OpenRouter is not configured`() = runTest {
        coEvery { connections.get(LlmConnectionResolver.ID_OPENROUTER) } returns null
        try {
            backend.synthesize("привет", TtsGender.MALE)
            fail("expected synthesize to throw")
        } catch (e: IOException) {
            // expected
        }
        assertEquals(0, server.requestCount)
    }

    // --- TDD tests for pcm format, rate header, empty-audio guard ---

    @Test
    fun `synthesize parses rate from content type`() = runTest {
        stubConnection()
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/pcm;rate=22050;channels=1")
            .setBody(Buffer().write(rawPcm16())))
        val pcm = backend.synthesize("тест", TtsGender.MALE)
        assertEquals(22_050, pcm.sampleRate)
    }

    @Test
    fun `synthesize parses rate when spaces surround equals in content type`() = runTest {
        stubConnection()
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/pcm; rate = 22050; channels=1")
            .setBody(Buffer().write(rawPcm16())))
        val pcm = backend.synthesize("тест", TtsGender.MALE)
        assertEquals(22_050, pcm.sampleRate)
    }

    @Test
    fun `synthesize defaults to 24000 without rate`() = runTest {
        stubConnection()
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "application/octet-stream")
            .setBody(Buffer().write(rawPcm16())))
        val pcm = backend.synthesize("тест", TtsGender.MALE)
        assertEquals(24_000, pcm.sampleRate)
    }

    @Test
    fun `synthesize throws on empty audio body`() = runTest {
        stubConnection()
        val tiny = ByteArray(100) { it.toByte() }
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/pcm;rate=24000;channels=1")
            .setBody(Buffer().write(tiny)))
        try {
            backend.synthesize("тест", TtsGender.MALE)
            fail("expected IOException for audio smaller than MIN_AUDIO_BYTES")
        } catch (e: IOException) {
            assertTrue("message should mention 'empty audio'", e.message!!.contains("empty audio"))
        }
    }

    // Switching the voice in settings must apply to the very next spoken sentence without rebuilding the backend.
    @Test
    fun `synthesize reads voiceFor on every call so voice changes apply immediately`() = runTest {
        stubConnection()
        var male = "Charon"
        val dynamicBackend = OpenRouterTtsBackend(
            id = "gemini",
            model = "google/gemini-3.8-flash-tts",
            voiceFor = { if (it == TtsGender.MALE) male else "Kore" },
            http = OkHttpClient(),
            connections = connections,
        )
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/pcm;rate=24000;channels=1")
            .setBody(Buffer().write(rawPcm16())))
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/pcm;rate=24000;channels=1")
            .setBody(Buffer().write(rawPcm16())))

        dynamicBackend.synthesize("раз", TtsGender.MALE)
        val firstSent = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("Charon", firstSent.getString("voice"))

        male = "Puck"
        dynamicBackend.synthesize("два", TtsGender.MALE)
        val secondSent = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("Puck", secondSent.getString("voice"))
    }

    // Stale voiceIdentity would make the phrase cache replay audio synthesized with the previous voice.
    @Test
    fun `voiceIdentity tracks current voiceFor result and contains the model`() = runTest {
        var male = "Charon"
        val model = "google/gemini-3.8-flash-tts"
        val dynamicBackend = OpenRouterTtsBackend(
            id = "gemini",
            model = model,
            voiceFor = { if (it == TtsGender.MALE) male else "Kore" },
            http = OkHttpClient(),
            connections = connections,
        )

        val before = dynamicBackend.voiceIdentity(TtsGender.MALE)
        male = "Puck"
        val after = dynamicBackend.voiceIdentity(TtsGender.MALE)

        assertNotEquals(before, after)
        assertTrue(before.contains(model))
        assertTrue(after.contains(model))
    }

    // Seed uses the OpenRouter speech endpoint and returns 24 kHz headerless PCM that must play at the right pitch.
    @Test
    fun `seed backend posts seed model and voice id and decodes 24 kHz PCM`() = runTest {
        stubConnection()
        val seedVoice = "multi_male_pavel_v3_uranus_bigtts"
        val seedBackend = OpenRouterTtsBackend(
            id = OnlineVoiceCatalog.SEED,
            model = OnlineVoiceCatalog.SEED_MODEL,
            voiceFor = { seedVoice },
            http = OkHttpClient(),
            connections = connections,
        )
        server.enqueue(MockResponse()
            .addHeader("Content-Type", "audio/pcm;rate=24000;channels=1")
            .setBody(Buffer().write(rawPcm16(200))))

        val pcm = seedBackend.synthesize("привет", TtsGender.MALE)

        val req = server.takeRequest()
        assertEquals("/api/v1/audio/speech", req.path)
        val sent = JSONObject(req.body.readUtf8())
        assertEquals("bytedance-seed/seed-tts-3-0", sent.getString("model"))
        assertEquals(seedVoice, sent.getString("voice"))
        assertEquals(24_000, pcm.sampleRate)
        assertEquals(200, pcm.samples.size)
    }

    @Test
    fun `barge-in cancellation aborts hung synthesis socket in under 100 ms and propagates CancellationException`() =
        runBlocking {
            stubConnection()
            val arrived = CountDownLatch(1)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.countDown()
                    return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
            }
            val caught = AtomicReference<Throwable?>()
            val job = async(Dispatchers.IO) {
                try {
                    backend.synthesize("длинная фраза", TtsGender.MALE)
                } catch (e: Throwable) {
                    caught.set(e)
                    throw e
                }
            }
            assertTrue("Server must receive TTS request", arrived.await(2, TimeUnit.SECONDS))
            val t0 = System.nanoTime()
            job.cancel()
            job.join()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("Cancel took ${elapsedMs}ms, expected < 100ms", elapsedMs < 100.0)
            assertTrue("Expected CancellationException, got ${caught.get()}", caught.get() is CancellationException)
        }
}
