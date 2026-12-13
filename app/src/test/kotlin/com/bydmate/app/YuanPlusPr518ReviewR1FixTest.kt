package com.bydmate.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.ContextWrapper
import android.database.ContentObserver
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.autoservice.AndroidAdbRestoreSystem
import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.data.nativestack.FidCatalog
import com.bydmate.app.data.nativestack.FidMap
import com.bydmate.app.data.nativestack.FidProbe
import com.bydmate.app.data.nativestack.FidProbeRequest
import com.bydmate.app.data.nativestack.FidResolution
import com.bydmate.app.data.nativestack.FidResolver
import com.bydmate.app.data.push.FidPushChannel
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.helper.HelperBinderProtocol
import com.bydmate.app.helper.push.FID_PUSH_OK
import com.bydmate.app.helper.push.FidPushResult
import com.bydmate.app.helper.push.FidPushSub
import com.bydmate.app.voice.ContinuousAsrEvent
import com.bydmate.app.voice.GigaAmAsrEngine
import com.bydmate.app.voice.GigaAmModelManager
import com.bydmate.app.voice.RecognizerHandle
import com.bydmate.app.voice.VadHandle
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Failing (RED) unit tests for PR #518 Codex Round 1 review findings:
 * Y1, Y2, Y4, Y7, and Y15.
 */
@Suppress("LargeClass", "TooManyFunctions")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class YuanPlusPr518ReviewR1FixTest {

    private val ours = HelperBinderProtocol.ACCESSIBILITY_SERVICE_COMPONENT

    @Before
    fun setUp() {
        FidAddresses.resetToConstants()
    }

    @After
    fun tearDown() {
        FidAddresses.resetToConstants()
    }

    private fun restoreSystem(context: Context): AndroidAdbRestoreSystem =
        AndroidAdbRestoreSystem(
            context,
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
            mockk(relaxed = true),
        )

    private fun pcmFrame(rms: Short, size: Int = 1600): ShortArray =
        ShortArray(size) { if (it % 2 == 0) rms else (-rms).toShort() }

    private fun di150VcpCatalog(extra: Map<String, Int> = emptyMap()): FidCatalog = FidCatalog(
        mapOf(
            "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE" to 1246781456,
            "Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE" to 1246781468,
            "Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE" to 1246781480,
            "Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE" to 1246781492,
        ) + extra,
        mapOf("TYRE" to 1016, "INSTRUMENT" to 1007),
    )

    // ─── Y1: skip removal-pause window when our component is not listed ─────────

    @Test
    fun `Y1a cold boot null setting writes our component directly without pause or empty write`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cr = ctx.contentResolver
        Settings.Secure.putString(cr, KEY_ENABLED_A11Y_SERVICES, null)
        Settings.Secure.putInt(cr, KEY_ACCESSIBILITY_ENABLED, 0)

        val observed = mutableListOf<String?>()
        val observer = object : ContentObserver(null) {
            override fun onChange(selfChange: Boolean) {
                observed += Settings.Secure.getString(cr, KEY_ENABLED_A11Y_SERVICES)
            }
        }
        cr.registerContentObserver(Settings.Secure.getUriFor(KEY_ENABLED_A11Y_SERVICES), false, observer)
        try {
            var pauseCalls = 0
            val sys = restoreSystem(ctx).apply { rebindPause = { pauseCalls++ } }
            val ok = sys.enableAccessibilityServiceInProcess()

            assertTrue(ok)
            assertEquals("rebindPause must not run when setting starts null", 0, pauseCalls)
            assertFalse("Must not write empty string before adding our component", "" in observed)
            val after = Settings.Secure.getString(cr, KEY_ENABLED_A11Y_SERVICES).orEmpty().split(':')
            assertTrue("Expected $ours in $after", ours in after)
        } finally {
            cr.unregisterContentObserver(observer)
        }
    }

    @Test
    fun `Y1b unlisted component skips pause and keeps existing services`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cr = ctx.contentResolver
        Settings.Secure.putString(cr, KEY_ENABLED_A11Y_SERVICES, "com.other/.Reader")
        Settings.Secure.putInt(cr, KEY_ACCESSIBILITY_ENABLED, 0)

        var pauseCalls = 0
        val sys = restoreSystem(ctx).apply { rebindPause = { pauseCalls++ } }
        val ok = sys.enableAccessibilityServiceInProcess()

        assertTrue(ok)
        assertEquals("rebindPause must not run when our component is not listed", 0, pauseCalls)
        val after = Settings.Secure.getString(cr, KEY_ENABLED_A11Y_SERVICES).orEmpty().split(':')
        assertTrue("com.other/.Reader" in after)
        assertTrue(ours in after)
    }

    // ─── Y2: second read after rebindPause fails closed on null ─────────────────

    @Test
    fun `Y2a second read null with another active service fails closed and does not restore stale list`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cr = ctx.contentResolver
        Settings.Secure.putString(cr, KEY_ENABLED_A11Y_SERVICES, "com.old/.Reader:$ours")

        var activeServices: List<AccessibilityServiceInfo> = emptyList()
        val mockAm = mockk<AccessibilityManager> {
            every { getEnabledAccessibilityServiceList(any()) } answers { activeServices }
        }
        val wrappedCtx = object : ContextWrapper(ctx) {
            override fun getSystemService(name: String): Any? =
                if (name == ACCESSIBILITY_SERVICE) mockAm else super.getSystemService(name)
        }
        val otherService = mockk<AccessibilityServiceInfo>(relaxed = true) {
            every { id } returns "com.new/.Reader"
        }
        val sys = restoreSystem(wrappedCtx).apply {
            rebindPause = {
                Settings.Secure.putString(cr, KEY_ENABLED_A11Y_SERVICES, null)
                activeServices = listOf(otherService)
            }
        }

        assertFalse(
            "Second read returning null with another active service must fail closed",
            sys.enableAccessibilityServiceInProcess(),
        )
        assertNull(
            "Must not write stale snapshot when failing closed on second read",
            Settings.Secure.getString(cr, KEY_ENABLED_A11Y_SERVICES),
        )
    }

    @Test
    fun `Y2b second read null with zero active services writes only ours without resurrecting stale others`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cr = ctx.contentResolver
        Settings.Secure.putString(cr, KEY_ENABLED_A11Y_SERVICES, "com.old/.Reader:$ours")

        val mockAm = mockk<AccessibilityManager> {
            every { getEnabledAccessibilityServiceList(any()) } returns emptyList()
        }
        val wrappedCtx = object : ContextWrapper(ctx) {
            override fun getSystemService(name: String): Any? =
                if (name == ACCESSIBILITY_SERVICE) mockAm else super.getSystemService(name)
        }
        val sys = restoreSystem(wrappedCtx).apply {
            rebindPause = {
                Settings.Secure.putString(cr, KEY_ENABLED_A11Y_SERVICES, null)
            }
        }

        assertTrue(sys.enableAccessibilityServiceInProcess())
        assertEquals(
            "Must not resurrect stale com.old/.Reader when second read is null",
            ours,
            Settings.Secure.getString(cr, KEY_ENABLED_A11Y_SERVICES),
        )
    }

    // ─── Y4: partial dump without device id & fallback to moved entry.symbol ────

    @Test
    fun `Y4a partial catalog without INSTRUMENT device id never probes Instrument fids on Tyre device`() = runTest {
        val instrumentFids = setOf(1246781456, 1246781468, 1246781480, 1246781492)
        val partialCatalog = FidCatalog(
            mapOf(
                "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE" to 1246781456,
                "Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE" to 1246781468,
                "Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE" to 1246781480,
                "Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE" to 1246781492,
            ),
            mapOf("TYRE" to 1016),
        )
        val recorded = mutableListOf<FidProbeRequest>()
        val probe = FidProbe { requests ->
            recorded += requests
            requests.map { 245 }
        }

        val outcome = FidResolver.resolve(FidMap.all, partialCatalog, probe, "test")

        assertFalse(
            "Must not probe Instrument pressure fids on Tyre device 1016 when INSTRUMENT is absent",
            recorded.any { it.device == 1016 && it.fid in instrumentFids },
        )
        listOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR").forEach { field ->
            val entry = FidMap.byField.getValue(field)
            assertEquals("device for $field", 1016, outcome.table.device(field))
            assertEquals("fid for $field", entry.fid, outcome.table.fid(field))
        }
    }

    @Test
    fun `Y4b silent Instrument falls back to moved Tyre symbol from catalog`() = runTest {
        val catalog = di150VcpCatalog(
            mapOf("Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT" to 111111),
        )
        val probe = FidProbe { requests ->
            requests.map { req ->
                when {
                    req.device == 1007 -> null
                    req.device == 1016 && req.fid == 111111 -> 245
                    else -> null
                }
            }
        }

        val outcome = FidResolver.resolve(FidMap.all, catalog, probe, "test")

        assertEquals(1016, outcome.table.device("tirePressFL"))
        assertEquals(111111, outcome.table.fid("tirePressFL"))
        assertFalse(outcome.probeTransportDead)
        val note = outcome.table.notes.first { it.field == "tirePressFL" }
        assertEquals(FidResolution.CATALOG, note.outcome)
        assertEquals("Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT", note.symbol)
    }

    @Test
    fun `Y4c out-of-range Instrument falls back to moved Tyre symbol from catalog`() = runTest {
        val catalog = di150VcpCatalog(
            mapOf("Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT" to 111111),
        )
        val probe = FidProbe { requests ->
            requests.map { req ->
                when {
                    req.device == 1007 -> 700
                    req.device == 1016 && req.fid == 111111 -> 245
                    else -> null
                }
            }
        }

        val outcome = FidResolver.resolve(FidMap.all, catalog, probe, "test")

        assertEquals(1016, outcome.table.device("tirePressFL"))
        assertEquals(111111, outcome.table.fid("tirePressFL"))
        val note = outcome.table.notes.first { it.field == "tirePressFL" }
        assertEquals(FidResolution.CATALOG, note.outcome)
    }

    // ─── Y7: FidPushChannel re-subscribes when FidAddresses moves mid-call ─────

    @Test
    @Config(sdk = [29])
    fun `Y7 resubscribe runs a second pass when FidAddresses updates mid-call even with no ADAS catalog`() = runTest {
        val resolvedTable = FidResolver.resolve(
            FidMap.all,
            di150VcpCatalog(),
            // Di150VCP Tyre returns corrupted high-byte word (1025), falling back to Instrument (245 kPa, #513/#539)
            FidProbe { reqs -> reqs.map { req -> if (req.device == 1016) 1025 else 245 } },
            "test",
        ).table

        val helper: HelperClient = mockk(relaxed = true)
        val calls = mutableListOf<List<FidPushSub>>()
        coEvery { helper.pushSubscribe(any(), any()) } answers {
            val subs = secondArg<List<FidPushSub>>()
            calls += subs
            if (calls.size == 1) {
                val firstTire = subs.first { it.fid == -1728052956 }
                assertEquals(1016, firstTire.device)
                FidAddresses.install(resolvedTable)
            }
            subs.map { FidPushResult(it.fid, it.device, FID_PUSH_OK) }
        }

        val channel = FidPushChannel(helper)
        channel.resubscribe("binder accepted") { null }

        assertEquals("pushSubscribe must be called twice when FidAddresses moved", 2, calls.size)
        assertEquals(2, channel.resubscribes)
        assertTrue(
            "2nd pass must subscribe tirePressFL at Instrument (1007, 1246781456)",
            calls[1].any { it.device == 1007 && it.fid == 1246781456 },
        )
        assertEquals("tirePressFL", channel.fieldFor(1246781456))
        assertNull(channel.fieldFor(-1728052956))
    }

    // ─── Y15: SpeechStart must not be suppressed on flush frame when !speaking ─

    @Test
    fun `Y15 SpeechStart is not suppressed on flush frame when inSpeech is true and speaking is false`() = runTest {
        val queued = ArrayDeque<Pair<Long, FloatArray>>()
        var frame = 0
        var inSpeech = false
        val vad = object : VadHandle {
            override fun acceptWaveform(samples: FloatArray) {
                frame++
                if (frame == 13) inSpeech = true
                // Intermediate segment emitted right before the flush frame resets speaking = false
                // while Silero VAD still reports isSpeechDetected() == true.
                if (frame == 25) {
                    queued.addLast(19_200L to FloatArray(1600) { 0.2f })
                }
            }

            override fun isSpeechDetected(): Boolean = inSpeech
            override fun empty(): Boolean = queued.isEmpty()
            override fun front(): FloatArray = queued.first().second
            override fun frontWithStart(): Pair<Long, FloatArray> = queued.first()
            override fun pop() { queued.removeFirst() }
            override fun flush() {
                queued.addLast(20_800L to FloatArray(1600) { 0.1f })
            }

            override fun reset() {
                inSpeech = false
            }

            override fun close() = Unit
        }

        val recognizer = object : RecognizerHandle {
            override fun decode(samples: FloatArray): String = "ок"
            override fun close() = Unit
        }
        val manager = mockk<GigaAmModelManager> { every { isReady() } returns true }

        val pcm = flow {
            repeat(12) { emit(pcmFrame(280)) } // noisy cabin floor
            repeat(6) { emit(pcmFrame(700)) }  // 600 ms loud speech
            repeat(8) { emit(pcmFrame(280)) }  // 800 ms quiet tail -> triggers FLUSH on frame 26
        }

        val events = GigaAmAsrEngine(
            modelManager = manager,
            recognizerFactory = { recognizer },
            vadFactory = { vad },
        ).transcribe(pcm).toList()

        assertEquals(
            "SpeechStart must be emitted for the new inSpeech span on the flush frame",
            2,
            events.count { it is ContinuousAsrEvent.SpeechStart },
        )
    }

    private companion object {
        const val KEY_ENABLED_A11Y_SERVICES = "enabled_accessibility_services"
        const val KEY_ACCESSIBILITY_ENABLED = "accessibility_enabled"
    }
}
