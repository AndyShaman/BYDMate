package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.DispatchResult
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripSummary
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.domain.calculator.RangeEstimate
import com.bydmate.app.media.NaviRouteHolder
import com.bydmate.app.navdata.NavGuidance
import com.bydmate.app.navdata.NavGuidanceHub
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Wave 5A-0 RED tests: critical safety gates (front trunk, rear trunk, set_screen while moving,
 * non-CJK confirm summaries), all 4 DM-i hybrid tools, and query_trips fuel reporting.
 */
class Wave5A0SafetyAndHybridTest {

    private val gate = mockk<VoiceGate>(relaxed = true)
    private val battery = mockk<BatteryStateRepository>(relaxed = true)
    private val range = mockk<RangeCalculator>(relaxed = true)
    private val tripDao = mockk<TripDao>(relaxed = true)
    private val chargeDao = mockk<ChargeDao>(relaxed = true)
    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)
        .also { every { it.willOpenPinned(any()) } returns null }
    private val ruleDao = mockk<RuleDao>(relaxed = true)
    private val engine = mockk<AutomationEngine>(relaxed = true)
    private val places = mockk<PlaceRepository>(relaxed = true)
    private val weather = mockk<WeatherClient>(relaxed = true)
    private val exa = mockk<ExaSearchClient>(relaxed = true)
    private val openRouterClient = mockk<OpenRouterClient>(relaxed = true)
    private val settingsRepository = mockk<SettingsRepository>(relaxed = true)
    private val chargerSearchClient = mockk<ChargerSearchClient>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)

    @Before
    @After
    fun resetNavState() {
        NaviRouteHolder.clear(NaviRouteHolder.NAVI_PACKAGE)
        NavGuidanceHub.reset()
    }

    private fun newTools(kind: VehicleKind? = null) = agentTools(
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
    ).also { t ->
        t.nowMs = { 1_000_000_000_000L }
        t.naviForegroundCheck = { true }
        t.naviVerifyAttempts = 1
        t.naviVerifyIntervalMs = 1L
        if (kind != null) {
            t.injectVehicleKind(mockk { every { this@mockk.kind } returns MutableStateFlow(kind) })
        }
    }

    private fun hybridSnapshot() = AgentToolsReadTest.snapshot(soc = 12, totalElec = 500.0).copy(
        evRangeKm = 60,
        fuelRangeKm = 640,
    )

    @Test
    fun `front trunk open param and toggle are dangerous`() {
        assertTrue(ActionDispatcher.isDangerousAction(ActionDef("前备箱打开", "", kind = "param")))
        assertTrue(ActionDispatcher.isDangerousAction(ActionDef("", "", kind = "toggle", payload = "front_trunk")))
    }

    @Test
    fun `rear trunk open requires park and standstill while close is allowed`() {
        assertNotNull(ActionDispatcher.safetyBlockReason("开后备箱", data = null))
        assertNotNull(ActionDispatcher.safetyBlockReason("开后备箱", data = diParsData(speed = null)))
        assertNotNull(ActionDispatcher.safetyBlockReason("开后备箱", data = diParsData(speed = 15, gear = 4)))
        assertNotNull(ActionDispatcher.safetyBlockReason("开后备箱", data = diParsData(speed = 0, gear = 4)))
        assertNull(ActionDispatcher.safetyBlockReason("开后备箱", data = diParsData(speed = 0, gear = 1)))
        assertNull(ActionDispatcher.safetyBlockReason("关后备箱", data = diParsData(speed = 0, gear = 1)))
    }

    @Test
    fun `dispatch result carries optional error code`() {
        val result = DispatchResult(success = false, reason = "Only in Park", errorCode = "park_required")
        assertFalse(result.success)
        assertEquals("Only in Park", result.reason)
        assertEquals("park_required", result.errorCode)
    }

    @Test
    fun `confirm dangerous passes localized non cjk summary for risky commands`() = runTest {
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 0, gear = 1)
        for (commandId in listOf("trunk_open", "doors_unlock", "front_trunk_open")) {
            var capturedSummary: String? = null
            val t = newTools().also {
                it.confirmGate = { _, _, summary, _, _ ->
                    capturedSummary = summary
                    true
                }
            }
            val out = JSONObject(t.execute(AgentToolCall("1", "vehicle_control", """{"command":"$commandId"}""")))
            assertTrue("$commandId should wait for confirmation: $out", out.optBoolean("ok"))
            val summary = capturedSummary.orEmpty()
            assertTrue("$commandId summary is blank", summary.isNotBlank())
            assertFalse(
                "$commandId summary leaked CJK: $summary",
                summary.any { it in '\u4E00'..'\u9FFF' },
            )
        }
    }

    @Test
    fun `set screen off blocked while moving or unknown speed and allowed at standstill`() = runTest {
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)
        coEvery { dispatcher.readFreshSpeed() } returns null
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 0)

        val unknownOff = JSONObject(newTools().execute(AgentToolCall("0", "set_screen", """{"on":false}""")))
        assertFalse(unknownOff.optBoolean("ok", false))
        assertEquals("speed_unknown", unknownOff.optString("code"))
        coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }

        coEvery { dispatcher.readFreshSpeed() } returns 60
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 60)

        val movingOff = JSONObject(newTools().execute(AgentToolCall("1", "set_screen", """{"on":false}""")))
        assertFalse(movingOff.optBoolean("ok", false))
        assertTrue(movingOff.optString("error").isNotBlank())
        assertTrue(movingOff.optString("code").isNotBlank())
        coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }

        coEvery { dispatcher.readFreshSpeed() } returns 0
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 0)
        val parkedOff = JSONObject(newTools().execute(AgentToolCall("2", "set_screen", """{"on":false}""")))
        assertTrue(parkedOff.getBoolean("ok"))

        coEvery { dispatcher.readFreshSpeed() } returns 80
        every { gate.vehicleSnapshot() } returns AgentToolsReadTest.snapshot(speed = 80)
        val movingOn = JSONObject(newTools().execute(AgentToolCall("3", "set_screen", """{"on":true}""")))
        assertTrue(movingOn.getBoolean("ok"))
        coVerify(exactly = 2) { dispatcher.dispatch(match { it.kind == "screen" }, any()) }
    }

    @Test
    fun `hybrid navigate to uses combined dashboard range without charge note`() = runTest {
        val t = newTools(VehicleKind.HYBRID).apply { locationProvider = { 55.75 to 37.62 } }
        every { gate.vehicleSnapshot() } returns hybridSnapshot()
        coEvery { range.estimate(any(), any(), any()) } returns 45.0
        coEvery { dispatcher.dispatch(any(), any()) } returns DispatchResult(true)

        val out = JSONObject(t.execute(AgentToolCall(
            "1",
            "navigate_to",
            """{"destination":"точка","lat":57.0,"lon":36.0}""",
        )))

        assertTrue(out.getBoolean("ok"))
        assertEquals(700, out.getInt("range_km"))
        assertEquals(60, out.getInt("ev_range_km"))
        assertEquals(640, out.getInt("fuel_range_km"))
        assertTrue(out.getBoolean("enough"))
        assertFalse(out.has("charge_note"))
    }

    @Test
    fun `hybrid range to destination uses combined dashboard range when calculator returns null`() = runTest {
        val t = newTools(VehicleKind.HYBRID).apply { locationProvider = { 53.9 to 27.56 } }
        coEvery { places.getAllSnapshot() } returns listOf(
            PlaceEntity(name = "Орша", lat = 54.508, lon = 30.42, radiusM = 100),
        )
        every { gate.vehicleSnapshot() } returns hybridSnapshot()
        coEvery { range.estimate(any(), any(), any()) } returns null

        val out = JSONObject(t.execute(AgentToolCall("1", "range_to_destination", """{"destination":"Орша"}""")))

        assertEquals(700, out.getInt("range_km"))
        assertEquals(60, out.getInt("ev_range_km"))
        assertEquals(640, out.getInt("fuel_range_km"))
        assertTrue(out.getBoolean("enough"))
    }

    @Test
    fun `hybrid get route info reports hybrid ranges without ev soc at arrival`() = runTest {
        NavGuidanceHub.update(
            NavGuidance(
                maneuverGaode = 2,
                distanceMeters = 300,
                road = "тест",
                etaSeconds = 1800,
                totalDistMeters = 50_000,
            ),
            NavGuidanceHub.Source.A11Y,
            nowMs = 1_000_000_000_000L,
        )
        every { gate.vehicleSnapshot() } returns hybridSnapshot()
        coEvery { range.estimateDetailed(any(), any(), any()) } returns RangeEstimate(
            rangeKm = 45.0, avgKwhPer100 = 18.0, capacityKwh = 18.3, remainingKwh = 2.2,
        )

        val out = JSONObject(newTools(VehicleKind.HYBRID).execute(AgentToolCall("1", "get_route_info", "{}")))

        assertEquals(60, out.getInt("ev_range_km"))
        assertEquals(640, out.getInt("fuel_range_km"))
        assertEquals(700, out.getInt("range_km"))
        assertFalse(out.optJSONObject("energy_estimate")?.has("soc_at_arrival_percent") == true)
    }

    @Test
    fun `hybrid find chargers uses dashboard range and never invokes range calculator`() = runTest {
        val t = newTools(VehicleKind.HYBRID).apply { locationProvider = { 53.9 to 27.56 } }
        every { gate.vehicleSnapshot() } returns hybridSnapshot()
        coEvery { settingsRepository.getChargeConnector() } returns ChargeConnector.GBT
        val station80Km = ChargerStation("АЗС 80 км", null, null, 53.9 + 80.0 / 111.195, 27.56)
        coEvery { chargerSearchClient.find(any(), any(), any(), any()) } returns
            Result.success(ChargerSearchClient.Found(ChargerSource.OSM, listOf(station80Km)))

        val out = JSONObject(t.execute(AgentToolCall("1", "find_chargers", """{"radius_km":100}""")))
        val chargers = out.getJSONArray("chargers")

        assertEquals(1, chargers.length())
        assertFalse(chargers.getJSONObject(0).has("beyond_range"))
        coVerify(exactly = 0) { range.estimate(any(), any(), any()) }
    }

    @Test
    fun `query trips reports fuel fields when fuel used and omits them when zero`() = runTest {
        coEvery { tripDao.getPeriodSummary(any(), any()) } returns TripSummary(
            totalKm = 200.0, totalKwh = 12.0, tripCount = 4, totalCost = 150.0,
            totalFuelLiters = 8.4, totalFuelCost = 42.0,
        )
        val hybridOut = JSONObject(newTools().execute(AgentToolCall("1", "query_trips", """{"period":"week"}""")))
        assertEquals(8.4, hybridOut.getDouble("fuel_liters"), 0.01)
        assertEquals(42.0, hybridOut.getDouble("fuel_cost"), 0.01)
        assertEquals(4.2, hybridOut.getDouble("avg_l_per_100km"), 0.01)

        coEvery { tripDao.getPeriodSummary(any(), any()) } returns TripSummary(
            totalKm = 200.0, totalKwh = 12.0, tripCount = 4, totalCost = 150.0,
            totalFuelLiters = 0.0, totalFuelCost = 0.0,
        )
        val evOut = JSONObject(newTools().execute(AgentToolCall("2", "query_trips", """{"period":"week"}""")))
        assertFalse(evOut.has("fuel_liters"))
        assertFalse(evOut.has("fuel_cost"))
        assertFalse(evOut.has("avg_l_per_100km"))
    }
}
