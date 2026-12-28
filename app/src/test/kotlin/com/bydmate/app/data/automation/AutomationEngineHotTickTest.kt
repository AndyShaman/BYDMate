package com.bydmate.app.data.automation

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.perf.BaselineMetrics
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutomationEngineHotTickTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private class Harness(
        var rules: List<RuleEntity>,
        var places: List<PlaceEntity> = emptyList(),
    ) {
        val ruleDao = mockk<RuleDao>(relaxed = true) {
            coEvery { getEnabled() } answers { rules }
            coEvery { getById(any()) } answers { rules.firstOrNull { it.id == firstArg<Long>() } }
            every { getAll() } returns flowOf(emptyList())
        }
        val ruleLogDao = mockk<RuleLogDao>(relaxed = true)
        val dispatcher = mockk<ActionDispatcher>(relaxed = true) {
            coEvery { dispatch(any(), any()) } returns DispatchResult(true)
        }
        val placeRepo = mockk<PlaceRepository>(relaxed = true) {
            coEvery { getAllSnapshot() } answers { places }
        }
        val netMonitor = mockk<NetworkAvailableMonitor>(relaxed = true) {
            every { lastAvailableAt } returns 0L
            every { probePending } returns false
        }
        val powerOffWiper = PowerOffWiperRule()

        fun createEngine(context: Context): AutomationEngine = AutomationEngine(
            ruleDao = ruleDao,
            ruleLogDao = ruleLogDao,
            actionDispatcher = dispatcher,
            placeRepository = placeRepo,
            networkAvailableMonitor = netMonitor,
            context = context,
            appStrings = AppStrings(context),
            powerOffWiper = powerOffWiper,
        ).apply {
            interactiveProvider = { true }
            quickBootOffProvider = { false }
            liveData = { null }
        }
    }

    @After
    fun tearDown() {
        BaselineMetrics.setTrackingLastData(null)
        BaselineMetrics.setTrackingLastLocation(null)
    }

    private fun notifyActions(): String =
        ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification")))

    private fun paramRule(id: Long, param: String, op: String, value: String, cooldown: Int = 0): RuleEntity {
        val t = TriggerDef(param = param, chineseName = "", operator = op, value = value, displayName = param, kind = "param")
        return RuleEntity(id = id, name = "r_$id", triggers = TriggerDef.listToJson(listOf(t)), actions = notifyActions(), cooldownSeconds = cooldown)
    }

    private fun buildFillerRules(count: Int, startId: Long): List<RuleEntity> =
        List(count) { i -> paramRule(startId + i, "Speed", ">", "${300 + i}") }

    private fun locationAt(lat: Double, lon: Double): Location = Location("gps").apply {
        latitude = lat
        longitude = lon
        accuracy = 10f
    }

    @Test
    fun `150 active rules stay well under 50 KB per tick with zero cache thrashing`() = runBlocking {
        val rules = buildFillerRules(150, startId = 1L)
        val harness = Harness(rules)
        val engine = harness.createEngine(ctx)
        val data = diParsData(soc = 60, speed = 50, exteriorTemp = 15, gear = 4)

        repeat(5) { engine.evaluate(data, tripStartedAt = 1L) }

        val allocBefore = BaselineMetrics.threadAllocatedBytes()
        repeat(50) { i ->
            engine.evaluate(data.copy(speed = 40 + (i % 10)), tripStartedAt = 1L)
        }
        val kbPerTick = (BaselineMetrics.threadAllocatedBytes() - allocBefore) / 1024.0 / 50.0
        assertTrue("Expected < 50 KB/tick at 150 rules, got $kbPerTick KB/tick", kbPerTick < 50.0)
        // Compiled exactly once per rule across all 55 ticks (no >=128 cache thrashing).
        assertEquals(150, engine.rulePlanCache.compileCount)
    }

    @Test
    fun `fresh list instances with 150 rules reuse compiled bodies without reparsing`() = runBlocking {
        val rules = buildFillerRules(150, startId = 1L)
        val harness = Harness(rules)
        coEvery { harness.ruleDao.getEnabled() } answers { rules.map { it.copy(lastTriggeredAt = null) } }
        val engine = harness.createEngine(ctx)
        val data = diParsData(soc = 60, speed = 50, exteriorTemp = 15, gear = 4)

        repeat(10) {
            engine.evaluate(data, tripStartedAt = 1L)
        }
        assertEquals(150, engine.rulePlanCache.compileCount)
    }

    @Test
    fun `editing a rule among 150 rules invalidates compiled entry immediately`() = runBlocking {
        val targetId = 150L
        val filler = buildFillerRules(149, startId = 1L)
        val initialTarget = paramRule(targetId, "Speed", ">", "100")
        val harness = Harness(filler + initialTarget)
        val engine = harness.createEngine(ctx)

        // Seed at speed 60 (false)
        engine.evaluate(diParsData(speed = 60, gear = 4), tripStartedAt = 1L)
        coVerify(exactly = 0) { harness.ruleDao.updateLastTriggered(targetId, any()) }

        // Edit target rule threshold from "> 100" to "> 50" (already true at speed 60 -> reseeds, does NOT false-fire)
        val editedTarget = paramRule(targetId, "Speed", ">", "50")
        harness.rules = filler + editedTarget
        engine.evaluate(diParsData(speed = 60, gear = 4), tripStartedAt = 1L)
        coVerify(exactly = 0) { harness.ruleDao.updateLastTriggered(targetId, any()) }

        // Drop below 50, then rise above 50 -> fires immediately on the new compiled threshold!
        engine.evaluate(diParsData(speed = 40, gear = 4), tripStartedAt = 1L)
        engine.evaluate(diParsData(speed = 60, gear = 4), tripStartedAt = 1L)
        coVerify(exactly = 1) { harness.ruleDao.updateLastTriggered(targetId, any()) }
    }

    private fun buildMixedDecisionRules(place: PlaceEntity, farLoc: Location): List<RuleEntity> {
        val cal = Calendar.getInstance()
        val nowMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val matchingSpec = ScheduleSpec((nowMin + 1440 - 15) % 1440, (nowMin + 15) % 1440, emptySet())
        val nonMatchingSpec = ScheduleSpec((nowMin + 180) % 1440, (nowMin + 240) % 1440, emptySet())
        val currentPhase = SunTimeCalculator.currentPhase(farLoc).name
        val otherPhase = TimeOfDay.entries.first { it.name != currentPhase }.name
        val speedTrigger = TriggerDef("Speed", "", ">", "50", "Speed", kind = "param")

        fun compound(id: Long, name: String, first: TriggerDef) = RuleEntity(
            id = id,
            name = name,
            triggers = TriggerDef.listToJson(listOf(first, speedTrigger)),
            actions = notifyActions(),
            cooldownSeconds = 0,
        )

        val placeEnterRule = RuleEntity(
            id = 150L,
            name = "place_enter",
            triggers = TriggerDef.listToJson(listOf(
                TriggerDef("", "", "", "", "Home", kind = "place_enter", placeId = place.id, placeName = place.name),
            )),
            actions = notifyActions(),
            cooldownSeconds = 0,
        )
        val powerOffRule = RuleEntity(
            id = 151L,
            name = "power_off_wiper",
            triggers = TriggerDef.listToJson(listOf(
                TriggerDef("", "", "", "", "off", kind = PowerOffWiperRule.KIND),
                TriggerDef("ExtTemp", "", "<", "2", "ExtTemp", kind = "param"),
            )),
            actions = ActionDef.listToJson(listOf(ActionDef(PowerOffWiperRule.ACTION, "Wiper", "param"))),
        )
        return buildFillerRules(145, startId = 1L) + listOf(
            compound(146L, "tr_match", TriggerDef("", "", "", matchingSpec.toJson(), "sched", kind = "time_range")),
            compound(147L, "tr_miss", TriggerDef("", "", "", nonMatchingSpec.toJson(), "sched", kind = "time_range")),
            compound(148L, "tod_match", TriggerDef("", "", "==", currentPhase, "tod", kind = "time_of_day")),
            compound(149L, "tod_miss", TriggerDef("", "", "==", otherPhase, "tod", kind = "time_of_day")),
            placeEnterRule,
            powerOffRule,
        )
    }

    @Test
    fun `150 rules preserve time_range time_of_day place_enter and power_off_wiper decisions`() = runBlocking {
        val loc = locationAt(53.90, 27.56)
        val farLoc = locationAt(54.10, 27.90)
        val place = PlaceEntity(id = 1L, name = "Home", lat = 53.90, lon = 27.56, radiusM = 200)
        BaselineMetrics.setTrackingLastLocation(farLoc)

        val allRules = buildMixedDecisionRules(place, farLoc)
        assertEquals(151, allRules.size)
        val harness = Harness(allRules, listOf(place))
        val engine = harness.createEngine(ctx)

        // Tick 1: speed=30 (below 50), outside geofence, ExtTemp=10 (power_off false)
        engine.evaluate(diParsData(speed = 30, exteriorTemp = 10, gear = 4), tripStartedAt = 1L)
        assertFalse(harness.powerOffWiper.wanted)
        coVerify(exactly = 0) { harness.ruleDao.updateLastTriggered(any(), any()) }

        // Tick 2: speed=60 (crosses >50), enters geofence, ExtTemp=-1 (power_off true)
        BaselineMetrics.setTrackingLastLocation(loc)
        engine.evaluate(diParsData(speed = 60, exteriorTemp = -1, gear = 4), tripStartedAt = 1L)

        assertTrue(harness.powerOffWiper.wanted)
        coVerify(exactly = 1) { harness.ruleDao.updateLastTriggered(146L, any()) }
        coVerify(exactly = 0) { harness.ruleDao.updateLastTriggered(147L, any()) }
        coVerify(exactly = 1) { harness.ruleDao.updateLastTriggered(148L, any()) }
        coVerify(exactly = 0) { harness.ruleDao.updateLastTriggered(149L, any()) }
        coVerify(exactly = 1) { harness.ruleDao.updateLastTriggered(150L, any()) }

        // Tick 3: ExtTemp rises back to 5 -> powerOffWiper disarms
        engine.evaluate(diParsData(speed = 60, exteriorTemp = 5, gear = 4), tripStartedAt = 1L)
        assertFalse(harness.powerOffWiper.wanted)
    }

    @Test
    fun `power_off_wiper invalid action edit takes effect immediately`() = runBlocking {
        val powerOffTriggers = TriggerDef.listToJson(listOf(
            TriggerDef("", "", "", "", "off", kind = PowerOffWiperRule.KIND),
            TriggerDef("ExtTemp", "", "<", "2", "ExtTemp", kind = "param"),
        ))
        val validActions = ActionDef.listToJson(listOf(ActionDef(PowerOffWiperRule.ACTION, "Wiper", "param")))
        val invalidActions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification")))
        val rule = RuleEntity(id = 1L, name = "po", triggers = powerOffTriggers, actions = validActions)

        val harness = Harness(listOf(rule))
        val engine = harness.createEngine(ctx)

        engine.evaluate(diParsData(exteriorTemp = -2), tripStartedAt = 1L)
        assertTrue(harness.powerOffWiper.wanted)

        // Edit rule actions to invalid non-wiper action -> must disarm on next tick
        harness.rules = listOf(rule.copy(actions = invalidActions))
        engine.evaluate(diParsData(exteriorTemp = -2), tripStartedAt = 1L)
        assertFalse(harness.powerOffWiper.wanted)
    }

    @Test
    fun `CompiledRuleCache retains at least 512 distinct rules without thrashing`() {
        val cache = CompiledRuleCache()
        val rules = buildFillerRules(count = 512, startId = 1L)
        for (rule in rules) cache.compileRule(rule)
        assertEquals(512, cache.compileCount)
        for (rule in rules) cache.compileRule(rule)
        assertEquals("512 distinct rules must stay resident inside >=512 LRU cache", 512, cache.compileCount)
    }

    @Test
    fun `CompiledRuleCache is thread-safe under concurrent resolve and compileRule calls`() {
        val cache = CompiledRuleCache()
        val rules = buildFillerRules(count = 600, startId = 1L)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val tasks = List(8) { threadIdx ->
                java.util.concurrent.Callable {
                    repeat(60) { iter ->
                        if ((threadIdx + iter) % 2 == 0) {
                            val snap = cache.resolve(rules.subList(0, 120))
                            assertEquals(120, snap.compiled.size)
                        } else {
                            val rule = rules[(threadIdx * 73 + iter * 17) % rules.size]
                            assertEquals(rule.id, cache.compileRule(rule).rule.id)
                        }
                    }
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
