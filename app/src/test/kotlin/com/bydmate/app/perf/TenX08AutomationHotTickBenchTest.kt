package com.bydmate.app.perf

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.NetworkAvailableMonitor
import com.bydmate.app.data.automation.PowerOffWiperRule
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.SunTimeCalculator
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.util.AppStrings
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId
import java.time.ZonedDateTime

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TenX08AutomationHotTickBenchTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val testMainDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testMainDispatcher)
    }

    @After
    fun tearDown() {
        BaselineMetrics.setTrackingLastData(null)
        BaselineMetrics.setTrackingLastLocation(null)
        Dispatchers.resetMain()
    }

    @Test
    fun b08_automationEngineHotTick() = runBlocking {
        val (rules, places) = build150RulesWorkload()
        assertEquals(150, rules.size)

        val engine = buildEngine(rules, places)
        val loc = Location("gps").apply {
            latitude = 53.9006
            longitude = 27.5590
            accuracy = 10f
        }
        BaselineMetrics.setTrackingLastLocation(loc)

        val baseData = diParsData(
            soc = 65,
            speed = 55,
            exteriorTemp = 12,
            insideTemp = 21,
            power = 14.0,
            gear = 4,
            avgBatTemp = 23,
            voltage12v = 13.8,
        )

        // Warmup 5 ticks (seeds edge tracker so no firing during benchmark)
        repeat(5) {
            engine.evaluate(baseData, tripStartedAt = 1_750_000_000_000L)
        }

        val tickTimesMs = ArrayList<Double>(500)
        val allocBefore = BaselineMetrics.threadAllocatedBytes()
        val tAll0 = System.nanoTime()
        for (i in 0 until 500) {
            val d = baseData.copy(speed = 50 + (i % 15))
            val t0 = System.nanoTime()
            engine.evaluate(d, tripStartedAt = 1_750_000_000_000L)
            tickTimesMs.add((System.nanoTime() - t0) / 1_000_000.0)
        }
        val totalMs = (System.nanoTime() - tAll0) / 1_000_000.0
        val allocMb = (BaselineMetrics.threadAllocatedBytes() - allocBefore) / (1024.0 * 1024.0)

        val (sunMs, sunAllocMb) = measureSunTimeCalculator1000(loc)

        BaselineMetrics.emit("B08_AUTO", "active_rules", 150)
        BaselineMetrics.emit("B08_AUTO", "evaluate_500_total_ms", BaselineMetrics.fmt2(totalMs))
        BaselineMetrics.emit("B08_AUTO", "evaluate_p50_ms", BaselineMetrics.fmt3(BaselineMetrics.percentile(tickTimesMs, 50.0)))
        BaselineMetrics.emit("B08_AUTO", "evaluate_p95_ms", BaselineMetrics.fmt3(BaselineMetrics.percentile(tickTimesMs, 95.0)))
        BaselineMetrics.emit("B08_AUTO", "evaluate_500_alloc_mb", BaselineMetrics.fmt2(allocMb))
        BaselineMetrics.emit("B08_AUTO", "evaluate_alloc_kb_per_tick", BaselineMetrics.fmt2(allocMb * 1024.0 / 500.0))
        BaselineMetrics.emit("B08_SUNCALC", "currentPhase_1000_ms", BaselineMetrics.fmt2(sunMs))
        BaselineMetrics.emit("B08_SUNCALC", "currentPhase_1000_alloc_mb", BaselineMetrics.fmt2(sunAllocMb))
    }

    private fun build150RulesWorkload(): Pair<List<RuleEntity>, List<PlaceEntity>> {
        val rules = ArrayList<RuleEntity>(150)
        var nextId = 1L
        val notifyActions = ActionDef.listToJson(listOf(ActionDef("notify", "n", "notification")))

        // 80 param rules
        val paramNames = listOf("SOC", "Speed", "ExtTemp", "InsideTemp", "Power", "Gear", "BatTemp", "Voltage12V")
        for (i in 0 until 80) {
            val p = paramNames[i % paramNames.size]
            val t = TriggerDef(param = p, chineseName = "", operator = ">", value = "999", displayName = p, kind = "param")
            rules.add(RuleEntity(id = nextId++, name = "param_$i", triggers = TriggerDef.listToJson(listOf(t)), actions = notifyActions))
        }

        // 30 time_range rules
        for (i in 0 until 30) {
            val spec = ScheduleSpec(fromMinute = (i * 30) % 1440, toMinute = ((i * 30) + 60) % 1440, days = setOf(1, 2, 3, 4, 5))
            val t = TriggerDef(param = "", chineseName = "", operator = "", value = spec.toJson(), displayName = "sched", kind = "time_range")
            rules.add(RuleEntity(id = nextId++, name = "time_range_$i", triggers = TriggerDef.listToJson(listOf(t)), actions = notifyActions))
        }

        // 20 time_of_day rules
        val phases = listOf("DAY", "NIGHT", "DAWN", "DUSK")
        for (i in 0 until 20) {
            val t = TriggerDef(param = "", chineseName = "", operator = "==", value = phases[i % phases.size], displayName = "tod", kind = "time_of_day")
            rules.add(RuleEntity(id = nextId++, name = "time_of_day_$i", triggers = TriggerDef.listToJson(listOf(t)), actions = notifyActions))
        }

        // 15 place_enter rules + 15 places
        val places = List(15) { i ->
            PlaceEntity(id = i + 1L, name = "Place_$i", lat = 53.90 + i * 0.01, lon = 27.56 + i * 0.01, radiusM = 200)
        }
        for (i in 0 until 15) {
            val t = TriggerDef(
                param = "",
                chineseName = "",
                operator = "",
                value = "",
                displayName = "place",
                kind = "place_enter",
                placeId = places[i].id,
                placeName = places[i].name,
            )
            rules.add(RuleEntity(id = nextId++, name = "place_enter_$i", triggers = TriggerDef.listToJson(listOf(t)), actions = notifyActions))
        }

        // 5 power_off_wiper rules
        val wiperActions = ActionDef.listToJson(listOf(ActionDef("wiper", PowerOffWiperRule.ACTION, "command")))
        for (i in 0 until 5) {
            val t1 = TriggerDef(param = "", chineseName = "", operator = "", value = "", displayName = "off", kind = PowerOffWiperRule.KIND)
            val t2 = TriggerDef(param = "ExtTemp", chineseName = "", operator = "<", value = "2", displayName = "ExtTemp", kind = "param")
            rules.add(RuleEntity(id = nextId++, name = "power_off_$i", triggers = TriggerDef.listToJson(listOf(t1, t2)), actions = wiperActions))
        }
        return rules to places
    }

    private fun buildEngine(rules: List<RuleEntity>, places: List<PlaceEntity>): AutomationEngine {
        val ruleDao = mockk<RuleDao>(relaxed = true) {
            coEvery { getEnabled() } returns rules
            every { getAll() } returns flowOf(rules)
        }
        val placeRepo = mockk<PlaceRepository>(relaxed = true) {
            coEvery { getAllSnapshot() } returns places
        }
        val netMonitor = mockk<NetworkAvailableMonitor>(relaxed = true) {
            every { lastAvailableAt } returns 0L
            every { probePending } returns false
        }
        return AutomationEngine(
            ruleDao = ruleDao,
            ruleLogDao = mockk<RuleLogDao>(relaxed = true),
            actionDispatcher = mockk<ActionDispatcher>(relaxed = true),
            placeRepository = placeRepo,
            networkAvailableMonitor = netMonitor,
            context = context,
            appStrings = AppStrings(context),
        ).apply {
            interactiveProvider = { true }
            quickBootOffProvider = { false }
        }
    }

    private fun measureSunTimeCalculator1000(loc: Location): Pair<Double, Double> {
        val fixedNow = ZonedDateTime.of(2025, 6, 15, 14, 30, 0, 0, ZoneId.of("Europe/Minsk"))
        repeat(20) { SunTimeCalculator.currentPhase(loc, fixedNow) }
        val allocSun0 = BaselineMetrics.threadAllocatedBytes()
        val tSun0 = System.nanoTime()
        var sunCount = 0
        repeat(1000) {
            SunTimeCalculator.currentPhase(loc, fixedNow)
            sunCount++
        }
        val sunMs = (System.nanoTime() - tSun0) / 1_000_000.0
        val sunAllocMb = (BaselineMetrics.threadAllocatedBytes() - allocSun0) / (1024.0 * 1024.0)
        assertEquals(1000, sunCount)
        return sunMs to sunAllocMb
    }
}
