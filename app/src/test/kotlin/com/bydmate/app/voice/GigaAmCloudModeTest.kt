package com.bydmate.app.voice

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class GigaAmCloudModeTest {

    private class FakeVadHandle(
        private val perFrame: List<FrameScript> = listOf(FrameScript(speech = false)),
    ) : VadHandle {
        data class FrameScript(val speech: Boolean, val segment: FloatArray? = null)

        private var idx = -1
        private var pendingSegment: FloatArray? = null
        var closed = false

        private fun current() = perFrame.getOrElse(idx) { perFrame.last() }

        override fun acceptWaveform(samples: FloatArray) {
            idx++
            current().segment?.let { pendingSegment = it }
        }

        override fun isSpeechDetected(): Boolean = current().speech
        override fun empty(): Boolean = pendingSegment == null
        override fun front(): FloatArray = pendingSegment!!
        override fun pop() { pendingSegment = null }
        override fun close() { closed = true }
    }

    private class FakeRecognizerHandle(private val text: String = "") : RecognizerHandle {
        var closed = false
        override fun decode(samples: FloatArray): String = text
        override fun close() { closed = true }
    }

    private fun vadOnlyManager(vadReady: Boolean = true): GigaAmModelManager =
        mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isVadReady() } returns vadReady
            every { it.isModelReady() } returns false
            every { it.isReady() } returns false
        }

    @Test
    fun `cloud mode decodes VAD segment via cloudDecode without invoking recognizerFactory`() = runTest {
        val segment = floatArrayOf(0.1f, 0.2f)
        val vad = FakeVadHandle(
            listOf(
                FakeVadHandle.FrameScript(speech = true),
                FakeVadHandle.FrameScript(speech = false, segment = segment),
            ),
        )
        var decodedSamples: FloatArray? = null
        val engine = GigaAmAsrEngine(
            modelManager = vadOnlyManager(vadReady = true),
            recognizerFactory = { throw AssertionError("recognizerFactory must not be called in cloud mode") },
            vadFactory = { vad },
            cloudDecode = { samples ->
                decodedSamples = samples
                Result.success("открой окно")
            },
        )

        engine.warmUp()
        val events = engine.transcribe(List(2) { ShortArray(320) }.asFlow()).toList()

        assertSame(segment, decodedSamples)
        assertEquals(listOf(ContinuousAsrEvent.Utterance("открой окно")), events.filterIsInstance<ContinuousAsrEvent.Utterance>())
    }

    @Test
    fun `cloud mode emits DecodeFailed on failure and continues decoding next segment`() = runTest {
        val vad = FakeVadHandle(
            listOf(
                FakeVadHandle.FrameScript(speech = true),
                FakeVadHandle.FrameScript(speech = false, segment = floatArrayOf(0.1f)),
                FakeVadHandle.FrameScript(speech = true),
                FakeVadHandle.FrameScript(speech = false, segment = floatArrayOf(0.2f)),
            ),
        )
        var call = 0
        val engine = GigaAmAsrEngine(
            modelManager = vadOnlyManager(vadReady = true),
            recognizerFactory = { throw AssertionError("recognizerFactory must not be called in cloud mode") },
            vadFactory = { vad },
            cloudDecode = {
                if (call++ == 0) Result.failure(IOException("timeout"))
                else Result.success("закрой окно")
            },
        )

        val events = engine.transcribe(List(4) { ShortArray(320) }.asFlow()).toList()

        val decodeAndUtterances = events.filter {
            it is ContinuousAsrEvent.DecodeFailed || it is ContinuousAsrEvent.Utterance
        }
        assertEquals(2, decodeAndUtterances.size)
        val failed = decodeAndUtterances[0] as ContinuousAsrEvent.DecodeFailed
        assertTrue(failed.reason.isNotBlank())
        assertEquals(ContinuousAsrEvent.Utterance("закрой окно"), decodeAndUtterances[1])
    }

    @Test
    fun `cloud mode emits no Utterance when cloudDecode returns empty string`() = runTest {
        val vad = FakeVadHandle(
            listOf(
                FakeVadHandle.FrameScript(speech = true),
                FakeVadHandle.FrameScript(speech = false, segment = floatArrayOf(0.1f)),
            ),
        )
        val engine = GigaAmAsrEngine(
            modelManager = vadOnlyManager(vadReady = true),
            recognizerFactory = { throw AssertionError("recognizerFactory must not be called in cloud mode") },
            vadFactory = { vad },
            cloudDecode = { Result.success("") },
        )

        val events = engine.transcribe(List(2) { ShortArray(320) }.asFlow()).toList()

        assertTrue(events.filterIsInstance<ContinuousAsrEvent.Utterance>().isEmpty())
        assertTrue(events.filterIsInstance<ContinuousAsrEvent.DecodeFailed>().isEmpty())
    }

    @Test
    fun `cloud mode isReady depends only on vadReady and cloudReady without model files`() {
        var vadReady = true
        var cloudConfigured = true
        val manager = mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isVadReady() } answers { vadReady }
            every { it.isModelReady() } returns false
            every { it.isReady() } returns false
        }
        val engine = GigaAmAsrEngine(
            modelManager = manager,
            recognizerFactory = { throw AssertionError("recognizerFactory must not be called in cloud mode") },
            vadFactory = { FakeVadHandle() },
            cloudDecode = { Result.success("") },
            cloudReady = { cloudConfigured },
        )

        assertTrue(engine.isReady())

        cloudConfigured = false
        assertFalse(engine.isReady())

        cloudConfigured = true
        vadReady = false
        assertFalse(engine.isReady())
    }

    @Test
    fun `offline engine release closes cached recognizer and next warmUp builds a new one`() = runTest {
        val recognizers = mutableListOf<FakeRecognizerHandle>()
        val manager = mockk<GigaAmModelManager>(relaxed = true).also {
            every { it.isReady() } returns true
        }
        val engine = GigaAmAsrEngine(
            modelManager = manager,
            recognizerFactory = { FakeRecognizerHandle().also { recognizers += it } },
            vadFactory = { FakeVadHandle() },
        )

        engine.warmUp()
        assertEquals(1, recognizers.size)
        assertFalse(recognizers[0].closed)

        engine.release()
        assertTrue(recognizers[0].closed)

        engine.warmUp()
        assertEquals(2, recognizers.size)
        assertFalse(recognizers[1].closed)

        // Ensure transcribe still works cleanly after re-warming.
        engine.transcribe(flowOf(ShortArray(160))).toList()
        assertEquals(2, recognizers.size)
    }
}
