package com.bydmate.app.agent

import android.content.Context
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.local.dao.ChargeDao
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.remote.OpenRouterClient
import com.bydmate.app.data.repository.PlaceRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.battery.BatteryStateRepository
import com.bydmate.app.domain.calculator.RangeCalculator
import com.bydmate.app.domain.calculator.RangeEstimate
import com.bydmate.app.voice.VoiceGate
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** get_vehicle_state on a DM-i: the car's own tank and ranges; on an EV the answer is as before. */
class AgentToolsHybridStateTest {

    private val gate = mockk<VoiceGate>().also { every { it.snapshotAgeMs() } returns null }
    private val battery = mockk<BatteryStateRepository>()
    private val range = mockk<RangeCalculator>()
    private val context = mockk<Context>(relaxed = true)

    private fun tools(kind: VehicleKind?, tankLiters: Double? = null) = agentTools(
        gate = gate,
        batteryStateRepository = battery,
        rangeCalculator = range,
        tripDao = mockk<TripDao>(),
        chargeDao = mockk<ChargeDao>(),
        ruleDao = mockk<RuleDao>(),
        automationEngine = mockk<AutomationEngine>(),
        placeRepository = mockk<PlaceRepository>(),
        weatherClient = mockk<WeatherClient>(),
        exaSearchClient = mockk<ExaSearchClient>(),
        openRouterClient = mockk<OpenRouterClient>(),
        settingsRepository = mockk<SettingsRepository> {
            coEvery { getFuelTankLiters() } returns tankLiters
        },
        context = context,
    ).also { t ->
        if (kind != null) {
            t.injectVehicleKind(mockk { every { this@mockk.kind } returns MutableStateFlow(kind) })
        }
    }

    private suspend fun state(kind: VehicleKind?, data: DiParsData, tankLiters: Double? = null): String {
        every { gate.vehicleSnapshot() } returns data
        coEvery { battery.refresh() } throws RuntimeException("n/a")
        coEvery { range.estimateDetailed(any(), any(), any()) } returns
            RangeEstimate(rangeKm = 300.4, avgKwhPer100 = 18.0, capacityKwh = 72.9, remainingKwh = 43.7)
        return tools(kind, tankLiters).execute(AgentToolCall("1", "get_vehicle_state", "{}"))
    }

    private fun hybridSnapshot() = AgentToolsReadTest.snapshot(soc = 60).copy(
        fuelPercent = 64, fuelRangeKm = 512, evRangeKm = 46, engineRpm = 1450,
        mileageHevKm = 3120, mileageEvKm = 8400,
    )

    @Test fun an_ev_answer_is_the_same_as_without_the_car_type() = runTest {
        val before = state(null, AgentToolsReadTest.snapshot(soc = 60))
        assertEquals(before, state(VehicleKind.EV, AgentToolsReadTest.snapshot(soc = 60)))
        assertEquals(before, state(VehicleKind.UNKNOWN, AgentToolsReadTest.snapshot(soc = 60)))
        assertEquals(300, JSONObject(before).getInt("range_km"))
    }

    @Test fun an_ev_ignores_fuel_fields_even_when_present() = runTest {
        val out = JSONObject(state(VehicleKind.EV, hybridSnapshot()))
        assertFalse(out.has("fuel_percent"))
        assertFalse(out.has("ev_range_km"))
        assertEquals(300, out.getInt("range_km"))
    }

    @Test fun a_hybrid_gets_tank_ranges_and_engine_from_the_car() = runTest {
        val out = JSONObject(state(VehicleKind.HYBRID, hybridSnapshot()))
        assertEquals(64, out.getInt("fuel_percent"))
        assertEquals(512, out.getInt("fuel_range_km"))
        assertEquals(46, out.getInt("ev_range_km"))
        assertEquals(1450, out.getInt("engine_rpm"))
        assertEquals(3120, out.getInt("mileage_hev_km"))
        assertEquals(8400, out.getInt("mileage_ev_km"))
        assertEquals("range is the car's electric range, not SOC x capacity", 46, out.getInt("range_km"))
    }

    @Test fun a_hybrid_without_an_electric_range_reports_no_range() = runTest {
        val out = JSONObject(state(VehicleKind.HYBRID, hybridSnapshot().copy(evRangeKm = null)))
        assertFalse(out.has("range_km"))
        assertFalse(out.has("ev_range_km"))
        assertEquals(512, out.getInt("fuel_range_km"))
    }

    @Test fun a_hybrid_gets_no_battery_figures_built_from_soc_and_capacity() = runTest {
        val out = JSONObject(state(VehicleKind.HYBRID, hybridSnapshot()))
        for (key in listOf(
            "battery_capacity_kwh", "battery_remaining_kwh",
            "avg_consumption_kwh_100km", "battery_effective_capacity_kwh",
        )) {
            assertFalse(key, out.has(key))
        }
    }

    @Test fun an_ev_keeps_its_battery_figures() = runTest {
        val out = JSONObject(state(VehicleKind.EV, AgentToolsReadTest.snapshot(soc = 60)))
        assertEquals(72.9, out.getDouble("battery_capacity_kwh"), 1e-9)
        assertEquals(43.7, out.getDouble("battery_remaining_kwh"), 1e-9)
        assertEquals(18.0, out.getDouble("avg_consumption_kwh_100km"), 1e-9)
    }

    @Test fun a_hybrid_with_configured_tank_reports_liters_estimates_and_ev_never_does() = runTest {
        // 64% of 60 L = 38.4 -> 38 L remaining, 22 L to full
        val hybridOut = JSONObject(state(VehicleKind.HYBRID, hybridSnapshot(), tankLiters = 60.0))
        assertEquals(60.0, hybridOut.getDouble("fuel_tank_liters"), 1e-9)
        assertEquals(38, hybridOut.getInt("fuel_liters_est"))
        assertEquals(22, hybridOut.getInt("fuel_to_full_liters_est"))

        // Without tank configured, hybrid omits liter estimates
        val hybridNoTank = JSONObject(state(VehicleKind.HYBRID, hybridSnapshot(), tankLiters = null))
        assertFalse(hybridNoTank.has("fuel_tank_liters"))
        assertFalse(hybridNoTank.has("fuel_liters_est"))
        assertFalse(hybridNoTank.has("fuel_to_full_liters_est"))

        // EV never exposes fuel tank fields even if a value is configured
        val evOut = JSONObject(state(VehicleKind.EV, hybridSnapshot(), tankLiters = 60.0))
        assertFalse(evOut.has("fuel_tank_liters"))
        assertFalse(evOut.has("fuel_liters_est"))
        assertFalse(evOut.has("fuel_to_full_liters_est"))
    }
}
