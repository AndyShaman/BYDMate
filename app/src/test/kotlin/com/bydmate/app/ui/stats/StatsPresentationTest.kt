package com.bydmate.app.ui.stats

import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.domain.usage.CarFullSnapshot
import com.bydmate.app.domain.usage.LearnedRate
import com.bydmate.app.domain.usage.RangeSetup
import com.bydmate.app.domain.usage.RealRangeEstimates
import com.bydmate.app.domain.usage.RealRangeRates
import com.bydmate.app.domain.usage.SourceRates
import com.bydmate.app.domain.usage.TemperatureBand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsPresentationTest {
    private val setup = RangeSetup(engineStartPercent = 30, tankLitres = 80.0, petrolReservePercent = 0)

    private fun rate(rate: Double, km: Double) = LearnedRate(rate, 0.0, km, 3, 3)

    private fun rates(
        electricAll: Double = 0.875, // 70 % usable / 0.875 = 80 km
        petrolAll: Double = 0.1,     // 80 L / 0.1 = 800 km
        electricBands: Map<TemperatureBand, LearnedRate> = emptyMap(),
        petrolBands: Map<TemperatureBand, LearnedRate> = emptyMap(),
        car: CarFullSnapshot = CarFullSnapshot(116, 1100),
    ) = RealRangeRates(
        profileId = "p",
        estimates = RealRangeEstimates(80.0, 800.0),
        electric = SourceRates(rate(electricAll, 200.0), electricBands),
        petrol = SourceRates(rate(petrolAll, 700.0), petrolBands),
        learnedWindowIds = emptySet(),
        learnedDrives = 0,
        learningSinceMs = 0L,
        lastKnown = null,
        carFull = car,
    )

    @Test
    fun `car vs reality uses full equivalents and stays fixed while the battery drains`() {
        val r = carVsReality(rates(), setup)
        val battery = r.battery!!
        assertEquals(80.0, battery.realFullKm, 1e-9)
        assertEquals(116, battery.carFullKm)
        assertEquals(69, battery.percent) // 80 / 116 = 68.97 %
        val petrol = r.petrol!!
        assertEquals(800.0, petrol.realFullKm, 1e-9)
        assertEquals(1100, petrol.carFullKm)
        assertEquals(73, petrol.percent) // 800 / 1100 = 72.7 %
        // No live input exists, so the same rates always give the same answer.
        assertEquals(r, carVsReality(rates(), setup))
    }

    @Test
    fun `a part is hidden until its car snapshot exists`() {
        val noCar = carVsReality(rates(car = CarFullSnapshot(null, null)), setup)
        assertNull(noCar.battery)
        assertNull(noCar.petrol)
        val evOnly = carVsReality(rates(car = CarFullSnapshot(116, null)), setup)
        assertNotNull(evOnly.battery)
        assertNull(evOnly.petrol)
    }

    @Test
    fun `bands under threshold say not enough drives`() {
        val bands = mapOf(
            TemperatureBand.ZERO_TO_10 to rate(1.0, 29.9),
            TemperatureBand.TEN_TO_20 to rate(0.8, 30.0),
        )
        val bars = bandBars(rates(electricBands = bands), setup, RangeSource.BATTERY, null)
        assertEquals(TemperatureBand.entries, bars.map { it.band })
        assertTrue(bars.first { it.band == TemperatureBand.ZERO_TO_10 }.notEnough)
        assertFalse(bars.first { it.band == TemperatureBand.TEN_TO_20 }.notEnough)
        assertEquals(87.5, bars.first { it.band == TemperatureBand.TEN_TO_20 }.fullKm!!, 1e-9) // 70 / 0.8
        // A band without any window is not enough as well, and has no value.
        val missing = bars.first { it.band == TemperatureBand.ABOVE_20 }
        assertTrue(missing.notEnough)
        assertNull(missing.fullKm)
        // Petrol uses 100 km, not 30.
        val petrolBars = bandBars(rates(petrolBands = mapOf(TemperatureBand.ABOVE_20 to rate(0.1, 99.0))), setup, RangeSource.PETROL, null)
        assertTrue(petrolBars.first { it.band == TemperatureBand.ABOVE_20 }.notEnough)
    }

    @Test
    fun `current band is marked`() {
        val bars = bandBars(rates(), setup, RangeSource.BATTERY, TemperatureBand.ZERO_TO_10)
        assertEquals(listOf(TemperatureBand.ZERO_TO_10), bars.filter { it.isCurrent }.map { it.band })
        assertTrue(bandBars(rates(), setup, RangeSource.BATTERY, null).none { it.isCurrent })
    }

    @Test
    fun `petrol toggle converts litres per km to full tank km`() {
        val bands = mapOf(TemperatureBand.BELOW_MINUS_10 to rate(0.125, 120.0)) // 80 L / 0.125 = 640 km
        val bars = bandBars(rates(petrolBands = bands), setup.copy(petrolReservePercent = 0), RangeSource.PETROL, null)
        assertEquals(640.0, bars.first { it.band == TemperatureBand.BELOW_MINUS_10 }.fullKm!!, 1e-9)
        // A reserve of 10 % leaves 72 L.
        val withReserve = bandBars(rates(petrolBands = bands), setup.copy(petrolReservePercent = 10), RangeSource.PETROL, null)
        assertEquals(576.0, withReserve.first { it.band == TemperatureBand.BELOW_MINUS_10 }.fullKm!!, 1e-9)
    }

    @Test
    fun `sections shown per kind and setup`() {
        val ev = listOf(StatsSection.SUMMARY, StatsSection.LINKS)
        assertEquals(ev, statsSections(VehicleKind.EV, setupDone = false))
        assertEquals(ev, statsSections(VehicleKind.EV, setupDone = true))
        assertEquals(ev, statsSections(VehicleKind.UNKNOWN, setupDone = true))
        assertEquals(
            listOf(StatsSection.SETUP_PROMPT, StatsSection.SUMMARY, StatsSection.LINKS),
            statsSections(VehicleKind.HYBRID, setupDone = false),
        )
        assertEquals(
            listOf(StatsSection.CAR_VS_REALITY, StatsSection.TEMPERATURE, StatsSection.SUMMARY, StatsSection.LINKS),
            statsSections(VehicleKind.HYBRID, setupDone = true),
        )
    }
}
