package com.bydmate.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.autoservice.AndroidAdbRestoreSystem
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.voice.ContinuousAsrEvent
import com.bydmate.app.voice.GigaAmAsrEngine
import com.bydmate.app.voice.GigaAmModelManager
import com.bydmate.app.voice.RecognizerHandle
import com.bydmate.app.voice.SpeechPreRoll
import com.bydmate.app.voice.VadHandle
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Reproducers and contract checks for the Yuan Plus DiLink 5.0 field bugs:
 * - 1a: `enableAccessibilityServiceInProcess` when `enabled_accessibility_services` is `null` after cold boot.
 * - 1b: `GigaAmAsrEngine` road-noise `vad.flush()` + empty-segment / sub-frame crashes and pre-roll reset.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class YuanPlusFieldBugsTest {

    private fun restoreSystem(context: Context): AndroidAdbRestoreSystem =
        AndroidAdbRestoreSystem(
            context,
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
        ).apply { rebindPause = {} }

    private fun readyManager(): GigaAmModelManager =
        mockk { every { isReady() } returns true }

    private fun pcmFrame(rms: Short, size: Int = 1600): ShortArray =
        ShortArray(size) { if (it % 2 == 0) rms else (-rms).toShort() }

    private fun gigaAmSource(): String {
        val relative = "voice/GigaAmAsrEngine.kt"
        val candidates = listOf(
            File("src/main/kotlin/com/bydmate/app/$relative"),
            File("app/src/main/kotlin/com/bydmate/app/$relative"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relative from ${File("").absolutePath}")
        return file.readText()
    }

    @Test
    fun `1a enableAccessibilityServiceInProcess recovers when setting is null and no active services exist, but refuses when another service is active`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cr = ctx.contentResolver
        Settings.Secure.putString(cr, KEY_ENABLED_A11Y_SERVICES, null)
        Settings.Secure.putInt(cr, KEY_ACCESSIBILITY_ENABLED, 0)
        assertNull(Settings.Secure.getString(cr, KEY_ENABLED_A11Y_SERVICES))

        // Guard invariant: if Settings.Secure returns null while another service is actively bound, refuse to overwrite.
        val otherService = mockk<AccessibilityServiceInfo>(relaxed = true) {
            every { id } returns "com.other/.OtherService"
        }
        val activeAm = mockk<AccessibilityManager> {
            every { getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK) } returns listOf(otherService)
        }
        val wrappedCtx = object : ContextWrapper(ctx) {
            override fun getSystemService(name: String): Any? =
                if (name == ACCESSIBILITY_SERVICE) activeAm else super.getSystemService(name)
        }
        assertFalse(
            "Must refuse to write when enabled_accessibility_services is null and another service is active",
            restoreSystem(wrappedCtx).enableAccessibilityServiceInProcess(),
        )
        assertNull(
            "Must not write enabled_accessibility_services when refusing due to another active service",
            Settings.Secure.getString(cr, KEY_ENABLED_A11Y_SERVICES),
        )

        // Cold-boot recovery: setting is null and AccessibilityManager confirms zero active services.
        val realAm = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        assertTrue(realAm.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).isEmpty())

        assertTrue(
            "Cold-boot recovery must succeed when setting is null and no active a11y services exist",
            restoreSystem(ctx).enableAccessibilityServiceInProcess(),
        )
        val services = Settings.Secure.getString(cr, KEY_ENABLED_A11Y_SERVICES).orEmpty().split(':')
        assertTrue(
            "Expected ${HelperBinderProtocol.ACCESSIBILITY_SERVICE_COMPONENT} in $services",
            HelperBinderProtocol.ACCESSIBILITY_SERVICE_COMPONENT in services,
        )
        assertEquals(1, Settings.Secure.getInt(cr, KEY_ACCESSIBILITY_ENABLED, 0))
    }

    @Test
    fun `1b noisy cabin flush does not throw empty-tensor RuntimeException and declares VAD and preRoll reset`() = runTest {
        // Mirrors sherpa-onnx/csrc/voice-activity-detector.cc: Flush() emits the in-progress
        // segment without clearing SileroVadModel's triggered state, so a subsequent frame
        // can produce an empty CircularBuffer slice before reset().
        val queued = ArrayDeque<Pair<Long, FloatArray>>()
        var frame = 0
        var stuckTriggered = false
        var flushed = false
        var resetCalls = 0
        var afterReset = false
        var postResetFrames = 0
        val vad = object : VadHandle {
            override fun acceptWaveform(samples: FloatArray) {
                frame++
                if (!afterReset) {
                    if (frame >= 11) stuckTriggered = true
                    if (flushed && stuckTriggered) {
                        queued.addLast(0L to FloatArray(0))
                    }
                } else {
                    postResetFrames++
                    if (postResetFrames == 3) stuckTriggered = true
                    if (postResetFrames == 5) {
                        queued.addLast(3200L to FloatArray(1600) { 0.4f })
                        stuckTriggered = false
                    }
                }
            }

            override fun isSpeechDetected(): Boolean = stuckTriggered
            override fun empty(): Boolean = queued.isEmpty()
            override fun front(): FloatArray = queued.first().second
            override fun frontWithStart(): Pair<Long, FloatArray> = queued.first()
            override fun pop() { queued.removeFirst() }
            override fun flush() {
                flushed = true
                queued.addLast(16_000L to FloatArray(1600) { 0.1f })
            }

            override fun reset() {
                resetCalls++
                stuckTriggered = false
                flushed = false
                postResetFrames = 0
                afterReset = true
            }

            override fun close() = Unit
        }

        val recognizer = object : RecognizerHandle {
            val decoded = mutableListOf<FloatArray>()
            @Suppress("TooGenericExceptionThrown")
            override fun decode(samples: FloatArray): String {
                if (samples.isEmpty()) throw RuntimeException("empty input tensor")
                decoded.add(samples)
                return "включи климат"
            }

            override fun close() = Unit
        }

        val pcm = flow {
            repeat(12) { emit(pcmFrame(280)) } // >= 10 frames noise floor (~280 RMS -> noisy=true)
            repeat(6) { emit(pcmFrame(700)) }  // 600 ms >= 400 ms loud speech
            repeat(8) { emit(pcmFrame(280)) }  // 800 ms >= 800 ms quiet tail -> vad.flush()
            repeat(2) { emit(pcmFrame(280)) }  // post-flush road noise frames
            repeat(2) { emit(pcmFrame(100)) }  // quiet post-reset frames
            repeat(3) { emit(pcmFrame(900)) }  // 2nd utterance speech frames
        }

        val events = GigaAmAsrEngine(
            modelManager = readyManager(),
            recognizerFactory = { recognizer },
            vadFactory = { vad },
            preRollMs = 400,
        ).transcribe(pcm).toList()

        assertEquals(1, resetCalls)
        assertEquals(2, recognizer.decoded.size)
        assertTrue(
            "2nd utterance must include post-reset pre-roll samples",
            recognizer.decoded[1].size > 1600,
        )
        assertEquals(
            listOf("включи климат", "включи климат"),
            events.filterIsInstance<ContinuousAsrEvent.Utterance>().map { it.text },
        )
        assertTrue(
            "VadHandle must declare reset() so post-flush triggered state is cleared",
            VadHandle::class.java.declaredMethods.any { it.name == "reset" },
        )
        assertTrue(
            "SpeechPreRoll must declare reset() so post-flush prefix buffer is cleared",
            SpeechPreRoll::class.java.declaredMethods.any { it.name == "reset" },
        )
    }

    @Test
    fun `1b empty native VAD segment with 400 ms pre-roll never prepends noise and decodes`() = runTest {
        val queued = ArrayDeque<Pair<Long, FloatArray>>()
        var frame = 0
        val vad = object : VadHandle {
            override fun acceptWaveform(samples: FloatArray) {
                frame++
                if (frame == 4) queued.addLast(3200L to FloatArray(0))
            }

            override fun isSpeechDetected(): Boolean = frame == 2
            override fun empty(): Boolean = queued.isEmpty()
            override fun front(): FloatArray = queued.first().second
            override fun frontWithStart(): Pair<Long, FloatArray> = queued.first()
            override fun pop() { queued.removeFirst() }
            override fun close() = Unit
        }

        val recognizer = object : RecognizerHandle {
            var decodeCalls = 0
            override fun decode(samples: FloatArray): String {
                decodeCalls++
                return "noise"
            }

            override fun close() = Unit
        }

        val pcm = flow {
            repeat(4) { emit(ShortArray(1600) { 100 }) }
        }

        GigaAmAsrEngine(
            modelManager = readyManager(),
            recognizerFactory = { recognizer },
            vadFactory = { vad },
            preRollMs = 400,
        ).transcribe(pcm).toList()

        assertEquals(
            "Empty native VAD segment must be skipped before SpeechPreRoll.finish prepends noise",
            0,
            recognizer.decodeCalls,
        )
    }

    @Test
    fun `1b GigaAmAsrEngine resets VAD and preRoll after noise flush and guards sub-400-sample decode`() {
        val source = gigaAmSource()

        val collectStart = source.indexOf("private suspend fun FlowCollector<ContinuousAsrEvent>.collectFrames")
        assertTrue("Expected collectFrames in GigaAmAsrEngine.kt", collectStart >= 0)
        val popStart = source.indexOf("private fun popSegment", startIndex = collectStart)
        assertTrue("Expected popSegment after collectFrames in GigaAmAsrEngine.kt", popStart > collectStart)
        val collectFrames = source.substring(collectStart, popStart)

        val flushIdx = collectFrames.indexOf("vad.flush()")
        assertTrue("Expected vad.flush() inside collectFrames in GigaAmAsrEngine.kt", flushIdx >= 0)
        val afterFlush = collectFrames.substring(flushIdx)
        assertTrue(
            "Expected vad.reset() after vad.flush() inside collectFrames in GigaAmAsrEngine.kt",
            afterFlush.contains("vad.reset()"),
        )
        assertTrue(
            "Expected preRoll?.reset() after vad.flush() inside collectFrames in GigaAmAsrEngine.kt",
            Regex("""preRoll\??\.reset\(\)""").containsMatchIn(afterFlush),
        )

        val realClassStart = source.indexOf("private class RealRecognizerHandle")
        assertTrue("Expected RealRecognizerHandle in GigaAmAsrEngine.kt", realClassStart >= 0)
        val realClass = source.substring(realClassStart, source.indexOf("private class RealVadHandle"))
        val decodeStart = realClass.indexOf("override fun decode(samples: FloatArray): String")
        assertTrue("Expected decode(samples: FloatArray) in RealRecognizerHandle", decodeStart >= 0)
        val decodeBody = realClass.substring(decodeStart)
        val createStreamIdx = decodeBody.indexOf("recognizer.createStream()")
        assertTrue("Expected recognizer.createStream() in RealRecognizerHandle.decode", createStreamIdx >= 0)
        val beforeCreateStream = decodeBody.substring(0, createStreamIdx)

        val sizeGuard = Regex("""samples\.size\s*<\s*(\w+)""").find(beforeCreateStream)
        assertTrue(
            "RealRecognizerHandle.decode must guard sub-frame inputs (samples.size < 400) before createStream()",
            sizeGuard != null && beforeCreateStream.contains("return \"\""),
        )
        val thresholdToken = sizeGuard!!.groupValues[1]
        val has400 = thresholdToken == "400" ||
            Regex("""val\s+$thresholdToken\s*=\s*400\b""").containsMatchIn(source)
        assertTrue(
            "Minimum fbank frame sample guard must be 400 samples (25 ms at 16 kHz), found $thresholdToken",
            has400,
        )
    }

    private companion object {
        const val KEY_ENABLED_A11Y_SERVICES = "enabled_accessibility_services"
        const val KEY_ACCESSIBILITY_ENABLED = "accessibility_enabled"
    }
}
