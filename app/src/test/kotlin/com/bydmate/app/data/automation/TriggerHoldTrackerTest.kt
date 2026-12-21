package com.bydmate.app.data.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TriggerHoldTrackerTest {

    private fun rainTrigger(holdSeconds: Int = 10) = TriggerDef(
        param = "Rain",
        chineseName = "",
        operator = ">",
        value = "0",
        displayName = "Rain",
        kind = "param",
        holdSeconds = holdSeconds,
    )

    private fun createEngineFixture(
        rule: RuleEntity,
        elapsed: AtomicLong,
    ): Pair<AutomationEngine, RuleDao> {
        val ruleDao = mockk<RuleDao>(relaxed = true) {
            coEvery { getEnabled() } returns listOf(rule)
            coEvery { getById(rule.id) } returns rule
        }
        val ruleLogDao = mockk<RuleLogDao>(relaxed = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true) {
            coEvery { dispatch(any(), any()) } returns DispatchResult(true)
        }
        val netMon = mockk<NetworkAvailableMonitor> {
            every { lastAvailableAt } returns 0L
            every { probePending } returns false
            every { isOnline } returns false
        }
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val engine = AutomationEngine(
            ruleDao = ruleDao,
            ruleLogDao = ruleLogDao,
            actionDispatcher = dispatcher,
            placeRepository = mockk<PlaceRepository> { coEvery { getAllSnapshot() } returns emptyList() },
            networkAvailableMonitor = netMon,
            context = ctx,
            appStrings = AppStrings(ctx),
            powerOffWiper = PowerOffWiperRule(),
        ).apply {
            interactiveProvider = { true }
            elapsedMs = { elapsed.get() }
        }
        return engine to ruleDao
    }

    @Test
    fun `TriggerDef omits holdSeconds from JSON when 0 and round-trips positive values`() {
        val zero = rainTrigger(holdSeconds = 0)
        val zeroJson = zero.toJson()
        assertFalse(zeroJson.has("holdSeconds"))
        assertEquals(0, TriggerDef.fromJson(zeroJson).holdSeconds)

        val positive = rainTrigger(holdSeconds = 15)
        val positiveJson = positive.toJson()
        assertEquals(15, positiveJson.getInt("holdSeconds"))
        assertEquals(15, TriggerDef.fromJson(positiveJson).holdSeconds)
    }

    @Test
    fun `TriggerHoldTracker seeds initially-true sensor on startup without false fire`() = runBlocking {
        val tracker = TriggerHoldTracker()
        assertEquals(true, tracker.evaluate(ruleId = 1L, triggersHash = 100, triggerIndex = 0, holdSeconds = 10, raw = true, nowElapsedMs = 0L))
        assertEquals(true, tracker.evaluate(ruleId = 1L, triggersHash = 100, triggerIndex = 0, holdSeconds = 10, raw = true, nowElapsedMs = 15_000L))

        val elapsed = AtomicLong(0L)
        val rule = RuleEntity(
            id = 1L,
            name = "rain-startup-seed",
            triggers = TriggerDef.listToJson(listOf(rainTrigger(holdSeconds = 10))),
            actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
            cooldownSeconds = 0,
        )
        val (engine, ruleDao) = createEngineFixture(rule, elapsed)

        engine.evaluate(diParsData(rain = 2), null)
        elapsed.set(15_000L)
        engine.evaluate(diParsData(rain = 2), null)

        coVerify(exactly = 0) { ruleDao.updateLastTriggered(any(), any()) }
    }

    @Test
    fun `TriggerHoldTracker ignores brief spike shorter than holdSeconds and resets on false`() {
        val tracker = TriggerHoldTracker()
        assertEquals(false, tracker.evaluate(1L, 10, 0, holdSeconds = 10, raw = false, nowElapsedMs = 0L))
        assertEquals(false, tracker.evaluate(1L, 10, 0, holdSeconds = 10, raw = true, nowElapsedMs = 3_000L))
        assertEquals(false, tracker.evaluate(1L, 10, 0, holdSeconds = 10, raw = false, nowElapsedMs = 6_000L))
        assertEquals(false, tracker.evaluate(1L, 10, 0, holdSeconds = 10, raw = true, nowElapsedMs = 8_000L))
        assertEquals(false, tracker.evaluate(1L, 10, 0, holdSeconds = 10, raw = true, nowElapsedMs = 15_000L))
    }

    @Test
    fun `TriggerHoldTracker requires at least 2 valid samples and full monotonic holdSeconds`() {
        assertEquals(listOf(0, 5, 10, 15, 30, 60, 120), HoldPresets.SECONDS)
        assertEquals(600, HoldPresets.MAX_SECONDS)
        assertEquals(10_000L, HoldPresets.NULL_FREEZE_MAX_MS)

        val tracker = TriggerHoldTracker()
        assertEquals(false, tracker.evaluate(1L, 20, 0, holdSeconds = 10, raw = false, nowElapsedMs = 0L))
        // First true sample: count = 1 -> false.
        assertEquals(false, tracker.evaluate(1L, 20, 0, holdSeconds = 10, raw = true, nowElapsedMs = 3_000L))
        // Just before 10s elapsed -> still false.
        assertEquals(false, tracker.evaluate(1L, 20, 0, holdSeconds = 10, raw = true, nowElapsedMs = 12_999L))
        // Full 10s elapsed with >= 2 samples -> true.
        assertEquals(true, tracker.evaluate(1L, 20, 0, holdSeconds = 10, raw = true, nowElapsedMs = 13_000L))

        // Single true sample alone on another rule never fires.
        assertEquals(false, tracker.evaluate(2L, 21, 0, holdSeconds = 10, raw = false, nowElapsedMs = 0L))
        assertEquals(false, tracker.evaluate(2L, 21, 0, holdSeconds = 10, raw = true, nowElapsedMs = 3_000L))

        // holdSeconds = 0 passes raw values through untouched.
        assertNull(tracker.evaluate(3L, 22, 0, holdSeconds = 0, raw = null, nowElapsedMs = 0L))
        assertEquals(true, tracker.evaluate(3L, 22, 0, holdSeconds = 0, raw = true, nowElapsedMs = 0L))
        assertEquals(false, tracker.evaluate(3L, 22, 0, holdSeconds = 0, raw = false, nowElapsedMs = 0L))
    }

    @Test
    fun `TriggerHoldTracker freezes timer on brief null under 10s without advancing and resets on null at or over 10s`() {
        val tracker = TriggerHoldTracker()

        // Sub-case A: brief null < 10s freezes without advancing.
        assertEquals(false, tracker.evaluate(1L, 30, 0, holdSeconds = 10, raw = false, nowElapsedMs = 0L))
        assertEquals(false, tracker.evaluate(1L, 30, 0, holdSeconds = 10, raw = true, nowElapsedMs = 3_000L))
        assertEquals(false, tracker.evaluate(1L, 30, 0, holdSeconds = 10, raw = true, nowElapsedMs = 9_000L)) // 6s accumulated
        assertNull(tracker.evaluate(1L, 30, 0, holdSeconds = 10, raw = null, nowElapsedMs = 11_000L)) // frozen
        assertEquals(false, tracker.evaluate(1L, 30, 0, holdSeconds = 10, raw = true, nowElapsedMs = 13_000L)) // still 6s
        assertEquals(false, tracker.evaluate(1L, 30, 0, holdSeconds = 10, raw = true, nowElapsedMs = 16_999L)) // 9.999s
        assertEquals(true, tracker.evaluate(1L, 30, 0, holdSeconds = 10, raw = true, nowElapsedMs = 17_000L)) // 10s -> FIRES!

        // Sub-case B: long null >= 10s resets accumulated hold.
        assertEquals(false, tracker.evaluate(2L, 31, 0, holdSeconds = 10, raw = false, nowElapsedMs = 0L))
        assertEquals(false, tracker.evaluate(2L, 31, 0, holdSeconds = 10, raw = true, nowElapsedMs = 3_000L))
        assertEquals(false, tracker.evaluate(2L, 31, 0, holdSeconds = 10, raw = true, nowElapsedMs = 9_000L)) // 6s accumulated
        assertNull(tracker.evaluate(2L, 31, 0, holdSeconds = 10, raw = null, nowElapsedMs = 10_000L)) // null starts
        assertNull(tracker.evaluate(2L, 31, 0, holdSeconds = 10, raw = null, nowElapsedMs = 21_000L)) // 11s >= 10s -> RESET
        assertEquals(false, tracker.evaluate(2L, 31, 0, holdSeconds = 10, raw = true, nowElapsedMs = 24_000L))
        assertEquals(false, tracker.evaluate(2L, 31, 0, holdSeconds = 10, raw = true, nowElapsedMs = 28_000L))
    }

    @Test
    fun `AutomationEngine integrates holdSeconds on param trigger and clears hold timers on cancelAllRuns`() = runBlocking {
        val elapsed = AtomicLong(0L)
        val rule = RuleEntity(
            id = 5L,
            name = "rain-hold-engine",
            triggers = TriggerDef.listToJson(listOf(rainTrigger(holdSeconds = 10))),
            actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
            cooldownSeconds = 0,
        )
        val (engine, ruleDao) = createEngineFixture(rule, elapsed)

        // Seed false -> hold 10s -> fires once.
        engine.evaluate(diParsData(rain = 0), null)
        elapsed.set(2_000L)
        engine.evaluate(diParsData(rain = 2), null)
        coVerify(exactly = 0) { ruleDao.updateLastTriggered(any(), any()) }

        elapsed.set(12_000L)
        engine.evaluate(diParsData(rain = 2), null)
        coVerify(exactly = 1) { ruleDao.updateLastTriggered(5L, any()) }

        // Return to false, accumulate 6s, then cancelAllRuns() -> next true at +11s must NOT fire.
        elapsed.set(15_000L)
        engine.evaluate(diParsData(rain = 0), null)
        elapsed.set(20_000L)
        engine.evaluate(diParsData(rain = 2), null)
        elapsed.set(26_000L)
        engine.evaluate(diParsData(rain = 2), null)
        coVerify(exactly = 1) { ruleDao.updateLastTriggered(5L, any()) }

        engine.cancelAllRuns()

        elapsed.set(31_000L)
        engine.evaluate(diParsData(rain = 2), null)
        coVerify(exactly = 1) { ruleDao.updateLastTriggered(5L, any()) }

        assertTrue(ruleDao.getEnabled().size == 1)
    }
}
