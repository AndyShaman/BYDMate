package com.bydmate.app.perf

import com.bydmate.app.data.push.FidPushApplier
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.helper.push.FidPushEvent
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.dashboard.computeBitmapSampleSize
import com.bydmate.app.voice.VoicePrewarmPolicy
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Wave2PerfTest {

    @Test
    fun `patchBatch folds a window-travel burst into one snapshot update and one coalesced evaluate`() {
        val state = MutableStateFlow<DiParsData?>(diParsData(windowFL = 0, speed = 30))
        val events = (1..20).map { pct ->
            FidPushEvent(fid = 101, intValue = pct * 5, doubleValue = 0.0, tsElapsed = pct * 10L)
        }
        val result = FidPushApplier.patchBatch(
            flow = state,
            events = events,
            fieldFor = { fid -> if (fid == 101) "windowFL" else null },
            evaluateFields = TrackingService.PUSH_EVALUATE_FIELDS,
            coalesceFields = TrackingService.PUSH_COALESCE_FIELDS,
        )

        assertEquals("moving window burst must coalesce before apply (1 copy, not 20)", 1, result.appliedFields.size)
        assertEquals(100, state.value?.windowFL)
        assertEquals("moving window burst must coalesce to 1 automation evaluate", 1, result.evaluateSteps.size)
        assertEquals("windowFL", result.evaluateSteps.single().first)
        assertEquals(100, result.evaluateSteps.single().second.windowFL)
    }

    @Test
    fun `patchBatch preserves window state before a discrete door transition without phantom combinations`() {
        val state = MutableStateFlow<DiParsData?>(diParsData(doorFL = 0, windowFL = 0))
        // Window opens to 50% BEFORE door opens: automation must never observe (doorFL=1, windowFL=0).
        val events = listOf(
            FidPushEvent(fid = 101, intValue = 25, doubleValue = 0.0, tsElapsed = 10L),
            FidPushEvent(fid = 101, intValue = 50, doubleValue = 0.0, tsElapsed = 20L),
            FidPushEvent(fid = 201, intValue = 1, doubleValue = 0.0, tsElapsed = 30L),
        )
        val result = FidPushApplier.patchBatch(
            flow = state,
            events = events,
            fieldFor = { fid ->
                when (fid) {
                    201 -> "doorFL"
                    101 -> "windowFL"
                    else -> null
                }
            },
            evaluateFields = TrackingService.PUSH_EVALUATE_FIELDS,
            coalesceFields = TrackingService.PUSH_COALESCE_FIELDS,
        )

        assertEquals(2, result.evaluateSteps.size)
        assertEquals("windowFL", result.evaluateSteps[0].first)
        assertEquals(50, result.evaluateSteps[0].second.windowFL)
        assertEquals(0, result.evaluateSteps[0].second.doorFL)
        assertEquals("doorFL", result.evaluateSteps[1].first)
        assertEquals("door snapshot must carry preceding windowFL=50", 50, result.evaluateSteps[1].second.windowFL)
        assertEquals(1, result.evaluateSteps[1].second.doorFL)
    }

    @Test
    fun `patchBatch flushes coalesced window before non-evaluate exteriorTemp so earlier step sees prior temp`() {
        val state = MutableStateFlow<DiParsData?>(diParsData(doorFL = 0, windowFL = 0, exteriorTemp = 20))
        val events = listOf(
            FidPushEvent(fid = 101, intValue = 50, doubleValue = 0.0, tsElapsed = 10L), // windowFL=50
            FidPushEvent(fid = 301, intValue = 30, doubleValue = 0.0, tsElapsed = 20L), // exteriorTemp=30 (non-evaluate)
            FidPushEvent(fid = 201, intValue = 1, doubleValue = 0.0, tsElapsed = 30L),  // doorFL=1
        )
        val result = FidPushApplier.patchBatch(
            flow = state,
            events = events,
            fieldFor = { fid ->
                when (fid) {
                    101 -> "windowFL"
                    301 -> "exteriorTemp"
                    201 -> "doorFL"
                    else -> null
                }
            },
            evaluateFields = TrackingService.PUSH_EVALUATE_FIELDS,
            coalesceFields = TrackingService.PUSH_COALESCE_FIELDS,
        )

        assertEquals(2, result.evaluateSteps.size)
        assertEquals("windowFL", result.evaluateSteps[0].first)
        assertEquals(50, result.evaluateSteps[0].second.windowFL)
        assertEquals("windowFL step must see prior exteriorTemp=20, not later 30", 20, result.evaluateSteps[0].second.exteriorTemp)
        assertEquals("doorFL", result.evaluateSteps[1].first)
        assertEquals(50, result.evaluateSteps[1].second.windowFL)
        assertEquals(30, result.evaluateSteps[1].second.exteriorTemp)
        assertEquals(1, result.evaluateSteps[1].second.doorFL)
    }

    @Test
    fun `patchBatch preserves every discrete transition in order while coalescing window percent`() {
        val state = MutableStateFlow<DiParsData?>(diParsData(doorFL = 0, windowFL = 0))
        val events = listOf(
            FidPushEvent(fid = 201, intValue = 1, doubleValue = 0.0, tsElapsed = 10L), // door open
            FidPushEvent(fid = 101, intValue = 15, doubleValue = 0.0, tsElapsed = 15L),
            FidPushEvent(fid = 101, intValue = 25, doubleValue = 0.0, tsElapsed = 20L),
            FidPushEvent(fid = 201, intValue = 0, doubleValue = 0.0, tsElapsed = 30L), // door closed
            FidPushEvent(fid = 101, intValue = 40, doubleValue = 0.0, tsElapsed = 35L),
            FidPushEvent(fid = 101, intValue = 50, doubleValue = 0.0, tsElapsed = 40L),
        )
        val result = FidPushApplier.patchBatch(
            flow = state,
            events = events,
            fieldFor = { fid ->
                when (fid) {
                    201 -> "doorFL"
                    101 -> "windowFL"
                    else -> null
                }
            },
            evaluateFields = TrackingService.PUSH_EVALUATE_FIELDS,
            coalesceFields = TrackingService.PUSH_COALESCE_FIELDS,
        )

        assertEquals(0, state.value?.doorFL)
        assertEquals(50, state.value?.windowFL)
        // Each segment of window moves collapses to 1 step before the next discrete event:
        // (door=1, win=0) -> (win=25, door=1) -> (door=0, win=25) -> (win=50, door=0).
        assertEquals(4, result.evaluateSteps.size)
        assertEquals(Triple("doorFL", 1, 0), Triple(result.evaluateSteps[0].first, result.evaluateSteps[0].second.doorFL, result.evaluateSteps[0].second.windowFL))
        assertEquals(Triple("windowFL", 1, 25), Triple(result.evaluateSteps[1].first, result.evaluateSteps[1].second.doorFL, result.evaluateSteps[1].second.windowFL))
        assertEquals(Triple("doorFL", 0, 25), Triple(result.evaluateSteps[2].first, result.evaluateSteps[2].second.doorFL, result.evaluateSteps[2].second.windowFL))
        assertEquals(Triple("windowFL", 0, 50), Triple(result.evaluateSteps[3].first, result.evaluateSteps[3].second.doorFL, result.evaluateSteps[3].second.windowFL))
    }

    @Test
    fun `VoicePrewarmPolicy skips eager ONNX load on low-RAM head units and allows when RAM is sufficient`() {
        val mib = 1024L * 1024L
        assertFalse(VoicePrewarmPolicy.shouldPrewarm(lowMemory = true, availMemBytes = 512L * mib))
        assertFalse(VoicePrewarmPolicy.shouldPrewarm(lowMemory = false, availMemBytes = 200L * mib))
        assertTrue(VoicePrewarmPolicy.shouldPrewarm(lowMemory = false, availMemBytes = 300L * mib))
        assertTrue(VoicePrewarmPolicy.shouldPrewarm(lowMemory = false, availMemBytes = 600L * mib))
    }

    @Test
    fun `computeBitmapSampleSize caps oversized custom photos while keeping small photos full-res`() {
        assertEquals(1, computeBitmapSampleSize(1280, 720, maxEdgePx = 1280))
        assertEquals(1, computeBitmapSampleSize(1920, 1080, maxEdgePx = 1280))
        assertEquals(2, computeBitmapSampleSize(4000, 3000, maxEdgePx = 1280))
        assertEquals(4, computeBitmapSampleSize(8000, 6000, maxEdgePx = 1280))
        assertEquals(1, computeBitmapSampleSize(0, 0, maxEdgePx = 1280))
    }
}
