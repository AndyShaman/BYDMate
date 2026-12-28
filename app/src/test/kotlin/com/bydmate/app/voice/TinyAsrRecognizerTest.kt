package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TinyAsrRecognizerTest {

    private class FakeTinyAsrBackend(
        private val response: (String, FloatArray, Int) -> String = { _, _, _ -> "[]" },
    ) : TinyAsrBackend {
        var loadedAsrPath: String? = null
        var loadedVadPath: String? = null
        val freedHandles = mutableListOf<Long>()
        val calls = mutableListOf<Triple<String, FloatArray, Int>>()

        override fun loadFile(asrPath: String, vadPath: String): Long {
            loadedAsrPath = asrPath
            loadedVadPath = vadPath
            return 42L
        }

        override fun transcribeFile(handle: Long, lang: String, pcm: FloatArray, beam: Int): String {
            check(handle == 42L) { "unexpected handle $handle" }
            calls += Triple(lang, pcm, beam)
            return response(lang, pcm, beam)
        }

        override fun free(handle: Long) {
            freedHandles += handle
        }
    }

    @Test
    fun `parseTinyAsrWordsJson joins words with spaces and respects join=true`() {
        val json = """
            [
              {"text":"Abrimos","start":0.1,"end":0.4},
              {"text":"la","start":0.4,"end":0.5},
              {"text":"ventana","start":0.5,"end":0.9},
              {"text":",","start":0.9,"end":0.95,"join":true},
              {"text":"por","start":1.0,"end":1.2},
              {"text":"favor","start":1.2,"end":1.5},
              {"text":".","start":1.5,"end":1.55,"join":true}
            ]
        """.trimIndent()
        assertEquals("Abrimos la ventana, por favor.", parseTinyAsrWordsJson(json))
        assertEquals("", parseTinyAsrWordsJson("[]"))
        assertEquals("", parseTinyAsrWordsJson(""))
    }

    @Test
    fun `normalizeTinyAsrText converts proposed Uzbek reform letters to official Uzbek Latin only for uz`() {
        assertEquals(
            "Shahar, Chiroq, Oʻzbekiston, Gʻarb: shahar, choy, oʻng, gʻildirak",
            normalizeTinyAsrText("Şahar, Çiroq, Özbekiston, Ğarb: şahar, çoy, öng, ğildirak", "uz-Latn"),
        )
        assertEquals(
            "oʻchirib qoʻy",
            normalizeTinyAsrText("öçirib qöy", "uz"),
        )
        // Turkish and German must keep their own ş/ç/ö/ğ letters untouched!
        assertEquals("Şimdi sağa dön, üç ışık aç", normalizeTinyAsrText("Şimdi sağa dön, üç ışık aç", "tr"))
        assertEquals("Öffne das Fenster", normalizeTinyAsrText("Öffne das Fenster", "de"))
    }

    @Test
    fun `prepareAudioForTinyAsr pads silence edges and boosts quiet speech without amplifying silence`() {
        val quiet = FloatArray(1000) { 0.01f }
        val boosted = prepareAudioForTinyAsr(quiet)
        val pad = TinyAsrRecognizerHandle.PAD_SAMPLES
        assertEquals(pad + 1000 + pad, boosted.size)
        assertEquals(0f, boosted[0], 0f)
        assertEquals(0f, boosted[pad - 1], 0f)
        assertEquals(0f, boosted[pad + 1000], 0f)
        assertEquals(0f, boosted.last(), 0f)
        // 0.01f * min(0.7 / 0.01, 16) = 0.16f
        assertEquals(0.16f, boosted[pad], 1e-4f)

        // Loud normal speech (>= 0.35 peak) stays unscaled.
        val loud = FloatArray(500) { 0.5f }
        val kept = prepareAudioForTinyAsr(loud)
        assertEquals(0.5f, kept[pad], 1e-5f)

        // Near-digital silence (< 0.002 peak) is NOT amplified into noise.
        val silence = FloatArray(500) { 0.0005f }
        val quietOut = prepareAudioForTinyAsr(silence)
        assertEquals(0.0005f, quietOut[pad], 1e-6f)

        // Non-finite samples become 0 without tainting peak calculation.
        val dirty = floatArrayOf(Float.NaN, 0.5f, Float.POSITIVE_INFINITY, -0.5f)
        val clean = prepareAudioForTinyAsr(dirty)
        assertEquals(0f, clean[pad], 0f)
        assertEquals(0.5f, clean[pad + 1], 1e-5f)
        assertEquals(0f, clean[pad + 2], 0f)
        assertEquals(-0.5f, clean[pad + 3], 1e-5f)
    }

    @Test
    fun `TinyAsrRecognizerHandle loads paths, normalizes Uzbek output, ignores short audio, and closes idempotently`() {
        val backend = FakeTinyAsrBackend { _, _, _ ->
            """[{"text":"Oynani","start":0.1,"end":0.4},{"text":"öç","start":0.5,"end":0.8}]"""
        }
        val handle = TinyAsrRecognizerHandle(
            asrPath = "/tmp/model.tzf",
            vadPath = "/tmp/tinyasr_silero_vad.onnx",
            lang = "uz-Latn",
            backend = backend,
        )
        assertEquals("/tmp/model.tzf", backend.loadedAsrPath)
        assertEquals("/tmp/tinyasr_silero_vad.onnx", backend.loadedVadPath)

        // Too-short slice returns empty without invoking native code.
        assertEquals("", handle.decode(FloatArray(100) { 0.2f }))
        assertTrue(backend.calls.isEmpty())

        val result = handle.decode(FloatArray(1600) { 0.05f })
        assertEquals("Oynani oʻch", result)
        assertEquals(1, backend.calls.size)
        val (lang, pcm, beam) = backend.calls.single()
        assertEquals("uz-Latn", lang)
        assertEquals(TinyAsrRecognizerHandle.DEFAULT_BEAM, beam)
        assertEquals(TinyAsrRecognizerHandle.PAD_SAMPLES * 2 + 1600, pcm.size)
        assertTrue(abs(pcm[TinyAsrRecognizerHandle.PAD_SAMPLES] - 0.7f) < 0.01f)

        // Close frees once; subsequent close and decode are safe no-ops.
        handle.close()
        handle.close()
        assertEquals(listOf(42L), backend.freedHandles)
        assertEquals("", handle.decode(FloatArray(1600) { 0.2f }))
        assertEquals(1, backend.calls.size)
    }

    @Test
    fun `GigaAmAsrEngine release closes cached recognizer and next warmUp builds a new one`() = runTest {
        val closedFlags = mutableListOf<Boolean>()
        val manager = mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isReady() } returns true
        }
        val engine = GigaAmAsrEngine(
            modelManager = manager,
            recognizerFactory = {
                val idx = closedFlags.size
                closedFlags += false
                object : RecognizerHandle {
                    override fun decode(samples: FloatArray): String = ""
                    override fun close() { closedFlags[idx] = true }
                }
            },
            vadFactory = {
                object : VadHandle {
                    override fun acceptWaveform(samples: FloatArray) = Unit
                    override fun isSpeechDetected(): Boolean = false
                    override fun empty(): Boolean = true
                    override fun front(): FloatArray = FloatArray(0)
                    override fun pop() = Unit
                    override fun close() = Unit
                }
            },
        )

        engine.warmUp()
        assertEquals(1, closedFlags.size)
        assertFalse(closedFlags[0])

        engine.release()
        assertTrue(closedFlags[0])

        engine.warmUp()
        assertEquals(2, closedFlags.size)
        assertFalse(closedFlags[1])

        engine.transcribe(flowOf(ShortArray(160))).toList()
        assertEquals(2, closedFlags.size)
    }
}
