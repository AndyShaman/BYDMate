package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryState
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.domain.calculator.RangeEstimate
import com.bydmate.app.media.NaviRouteHolder
import com.bydmate.app.media.NaviScreenReader
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentToolsRouteEnergyTest {

    private val gate = mockk<VoiceGate>(relaxed = true)
    private val battery = mockk<BatteryStateRepository>(relaxed = true)
    private val range = mockk<RangeCalculator>(relaxed = true)
    private val tripDao = mockk<TripDao>(relaxed = true)
    private val chargeDao = mockk<ChargeDao>(relaxed = true)
    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)
    private val ruleDao = mockk<RuleDao>(relaxed = true)
    private val engine = mockk<AutomationEngine>(relaxed = true)
    private val places = mockk<PlaceRepository>(relaxed = true)
    private val weather = mockk<WeatherClient>(relaxed = true)
    private val exa = mockk<ExaSearchClient>(relaxed = true)
    private val openRouterClient = mockk<OpenRouterClient>(relaxed = true)
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)
    private val chargerSearchClient = mockk<ChargerSearchClient>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)

    private fun tools() = agentTools(
        gate = gate,
        batteryStateRepository = battery,
        rangeCalculator = range,
        tripDao = tripDao,
        chargeDao = chargeDao,
        actionDispatcher = dispatcher,
        ruleDao = ruleDao,
        automationEngine = engine,
        placeRepository = places,
        weatherClient = weather,
        exaSearchClient = exa,
        openRouterClient = openRouterClient,
        settingsRepository = settingsRepository,
        context = context,
        chargerSearchClient = chargerSearchClient,
    ).also { it.nowMs = { 1_000_000_000_000L } }

    @Before
    @After
    fun resetState() {
        NaviRouteHolder.clear(NaviRouteHolder.NAVI_PACKAGE)
        NavGuidanceHub.reset()
    }

    // --- routeInfo energy_estimate tests ---

    @Test fun `energy_estimate present when hub active with soc=50`() = runTest {
        NavGuidanceHub.update(
            NavGuidance(
                maneuverGaode = 2, distanceMeters = 300, road = "тест",
                etaSeconds = 1800, totalDistMeters = 50_000,
            ),
            NavGuidanceHub.Source.A11Y,
            nowMs = 1_000_000_000_000L,
        )
        val t = tools()
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 50, totalElec = 1234.5)
        coEvery { range.estimateDetailed(50, 1234.5) } returns RangeEstimate(
            rangeKm = 202.5, avgKwhPer100 = 18.0, capacityKwh = 72.9, remainingKwh = 36.45,
        )
        val out = JSONObject(t.execute(AgentToolCall("1", "get_route_info", "{}")))
        assertTrue(out.has("energy_estimate"))
        val ee = out.getJSONObject("energy_estimate")
        // remaining_km = hub.totalDistMeters / 1000.0 = 50000 / 1000 = 50.0
        assertEquals(50.0, ee.getDouble("remaining_km"), 0.01)
        // avg from estimateDetailed
        assertEquals(18.0, ee.getDouble("avg_consumption_kwh_100km"), 0.01)
        // needed = 50.0 * 18.0 / 100.0 = 9.0
        assertEquals(9.0, ee.getDouble("energy_needed_kwh"), 0.01)
        // battery_now_kwh = (36.45 * 10).roundToInt() / 10.0 = 36.5
        assertEquals(36.5, ee.getDouble("battery_now_kwh"), 0.01)
        // soc_at_arrival = (36.45 - 9.0) / 72.9 * 100 = 37.65 -> 38
        assertEquals(38, ee.getInt("soc_at_arrival_percent"))
        assertTrue(ee.getBoolean("enough"))
        assertFalse(ee.has("warning"))
    }

    @Test fun `energy_estimate warning when soc=14 arrival below 10pct`() = runTest {
        NavGuidanceHub.update(
            NavGuidance(
                maneuverGaode = 2, distanceMeters = 300, road = "тест",
                etaSeconds = 600, totalDistMeters = 50_000,
            ),
            NavGuidanceHub.Source.A11Y,
            nowMs = 1_000_000_000_000L,
        )
        val t = tools()
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 14, totalElec = 1234.5)
        // remainingKwh = 14/100 * 72.9 = 10.206; needed = 9.0; soc_at_arrival = 1.655 -> 2
        coEvery { range.estimateDetailed(14, 1234.5) } returns RangeEstimate(
            rangeKm = 56.7, avgKwhPer100 = 18.0, capacityKwh = 72.9, remainingKwh = 10.206,
        )
        val out = JSONObject(t.execute(AgentToolCall("1", "get_route_info", "{}")))
        val ee = out.getJSONObject("energy_estimate")
        assertEquals(2, ee.getInt("soc_at_arrival_percent"))
        // 10.206 >= 9.0 -> still enough, but warn about low arrival
        assertTrue(ee.getBoolean("enough"))
        assertTrue(ee.has("warning"))
    }

    @Test fun `no energy_estimate when hub inactive and no screen distance`() = runTest {
        // Give routeInfo something to work with (notification only, no hub, no screen)
        NaviRouteHolder.update(
            NaviRouteHolder.NAVI_PACKAGE, "5 км", null, null, 1_000_000_000_000L,
        )
        val t = tools()
        t.naviScreenProvider = { null }
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 60, totalElec = 1234.5)
        coEvery { range.estimateDetailed(any(), any()) } returns RangeEstimate(
            rangeKm = 200.0, avgKwhPer100 = 18.0, capacityKwh = 72.9, remainingKwh = 36.0,
        )
        val out = JSONObject(t.execute(AgentToolCall("1", "get_route_info", "{}")))
        assertFalse(out.has("error"))
        // No remainingKm source -> energy_estimate must be absent
        assertFalse(out.has("energy_estimate"))
    }

    // --- vehicleState battery capacity / effective capacity tests ---

    @Test fun `vehicle_state includes battery capacity and avg consumption fields`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 50, totalElec = 1234.5)
        coEvery { battery.refresh() } throws RuntimeException("n/a")
        coEvery { range.estimateDetailed(50, 1234.5) } returns RangeEstimate(
            rangeKm = 202.5, avgKwhPer100 = 18.0, capacityKwh = 72.9, remainingKwh = 36.45,
        )
        val out = JSONObject(tools().execute(AgentToolCall("1", "get_vehicle_state", "{}")))
        assertEquals(72.9, out.getDouble("battery_capacity_kwh"), 0.001)
        assertEquals(18.0, out.getDouble("avg_consumption_kwh_100km"), 0.01)
        // (36.45 * 10).roundToInt() / 10.0 = 36.5
        assertEquals(36.5, out.getDouble("battery_remaining_kwh"), 0.01)
        // soh absent (refresh threw) -> no effective capacity
        assertFalse(out.has("battery_effective_capacity_kwh"))
    }

    @Test fun `vehicle_state includes battery_effective_capacity when soh in sanity range`() = runTest {
        coEvery { settingsRepository.getBatteryCapacity() } returns 80.0
        every { gate.vehicleSnapshot() } returns
            AgentToolsReadTest.snapshot(soc = 50, totalElec = 1234.5).copy(exteriorTemp = -5)
        coEvery { battery.refresh() } returns BatteryState(
            socNow = 50f, sohPercent = 90f,
            lifetimeKm = null, lifetimeKwh = null, autoserviceAvailable = true,
        )
        coEvery { range.estimateDetailed(50, 1234.5, null, -5) } returns RangeEstimate(
            rangeKm = 180.0, avgKwhPer100 = 20.0, capacityKwh = 72.0, remainingKwh = 36.0,
        )
        val out = JSONObject(tools().execute(AgentToolCall("1", "get_vehicle_state", "{}")))
        assertEquals(80.0, out.getDouble("battery_capacity_kwh"), 0.001)
        assertEquals(72.0, out.getDouble("battery_effective_capacity_kwh"), 0.01)
        coVerify { range.estimateDetailed(50, 1234.5, null, -5) }
    }

    @Test fun `route destination and charger tools forward exteriorTemp to rangeCalculator`() = runTest {
        NavGuidanceHub.update(
            NavGuidance(
                maneuverGaode = 2, distanceMeters = 300, road = "тест",
                etaSeconds = 1800, totalDistMeters = 50_000,
            ),
            NavGuidanceHub.Source.A11Y,
            nowMs = 1_000_000_000_000L,
        )
        val t = tools().apply {
            locationProvider = { 53.9 to 27.56 }
            naviForegroundCheck = { true }
            naviVerifyAttempts = 1
            naviVerifyIntervalMs = 1L
        }
        every { gate.vehicleSnapshot() } returns
            AgentToolsReadTest.snapshot(soc = 50, totalElec = 1234.5).copy(exteriorTemp = -10)
        coEvery { range.estimateDetailed(50, 1234.5, null, -10) } returns RangeEstimate(
            rangeKm = 180.0, avgKwhPer100 = 20.0, capacityKwh = 72.0, remainingKwh = 36.0,
        )
        coEvery { range.estimate(50, 1234.5, null, -10) } returns 180.0
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Дача", lat = 54.2, lon = 28.3, radiusM = 100),
        )
        every { dispatcher.willOpenPinned(any()) } returns null
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)
        coEvery { settingsRepository.getChargeConnector() } returns ChargeConnector.GBT
        coEvery { chargerSearchClient.find(any(), any(), any(), any()) } returns
            Result.success(ChargerSearchClient.Found(ChargerSource.OSM, emptyList()))

        t.execute(AgentToolCall("1", "get_route_info", "{}"))
        coVerify(exactly = 1) { range.estimateDetailed(50, 1234.5, null, -10) }

        t.execute(AgentToolCall("2", "range_to_destination", """{"destination":"дача"}"""))
        t.execute(AgentToolCall("3", "navigate_to", """{"destination":"точка","lat":57.0,"lon":36.0}"""))
        t.execute(AgentToolCall("4", "find_chargers", "{}"))
        coVerify(exactly = 3) { range.estimate(50, 1234.5, null, -10) }
    }

    // --- parseDistanceKm strict full-string tests (MAJOR 2) ---

    private fun screenWith(dist: String?) = NaviScreenReader.ScreenInfo(
        speedLimit = null, exitNumber = null, maneuverDistance = null,
        remainingDistance = dist,
        remainingTime = null, arrivalTime = null, street = null,
    )

    private fun stubRange(t: AgentTools) {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(soc = 50, totalElec = 1234.5)
        coEvery { range.estimateDetailed(50, 1234.5) } returns RangeEstimate(
            rangeKm = 202.5, avgKwhPer100 = 18.0, capacityKwh = 72.9, remainingKwh = 36.45,
        )
    }

    private class DistanceCase(val label: String, val dist: String, val expectedKm: Double?, val delta: Double = 0.001)

    @Test fun `navigator distance text parses to remaining_km or gives no energy_estimate`() = runTest {
        val cases = listOf(
            DistanceCase("thousands separator space 1 234 km gives 1234", "1 234 км", 1234.0, delta = 0.01),
            DistanceCase("800 m gives 0.8 km", "800 м", 0.8),
            DistanceCase("1 comma 5 km gives 1.5", "1,5 км", 1.5),
            DistanceCase("negative distance string gives no energy_estimate", "-5 км", null),
            DistanceCase("text prefix gives no energy_estimate", "Осталось 124 км", null),
            DistanceCase("empty distance string gives no energy_estimate", "", null),
        )
        for (c in cases) {
            val t = tools()
            t.naviScreenProvider = { screenWith(c.dist) }
            stubRange(t)
            val out = JSONObject(t.execute(AgentToolCall("1", "get_route_info", "{}")))
            if (c.expectedKm == null) {
                assertFalse("case: ${c.label}: $out", out.has("energy_estimate"))
            } else {
                assertTrue("case: ${c.label}: $out", out.has("energy_estimate"))
                assertEquals("case: ${c.label}", c.expectedKm,
                    out.getJSONObject("energy_estimate").getDouble("remaining_km"), c.delta)
            }
        }
    }
}
