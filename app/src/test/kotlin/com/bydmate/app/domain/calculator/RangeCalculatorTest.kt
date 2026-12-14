package com.bydmate.app.domain.calculator

import com.bydmate.app.data.repository.SettingsRepository

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeCalculatorTest {

    private fun newCalc(
        capacity: Double = 72.9,
        recentAvg: Double = 18.0,
        carry: Double = 0.0,
    ) = RangeCalculator(
        buffer = StubBuffer(recentAvg),
        capacityProvider = { capacity },
        socInterpolator = StubInterpolator(carry),
    )

    @Test fun `null SOC returns null`() = runBlocking {
        val c = newCalc()
        assertNull(c.estimate(soc = null, totalElecKwh = 1500.0))
    }

    @Test fun `normal case 50 percent at 18 avg`() = runBlocking {
        val c = newCalc(capacity = 72.9, recentAvg = 18.0)
        // 50% × 72.9 = 36.45 kWh; 36.45 / 18 × 100 = 202.5 km
        assertEquals(202.5, c.estimate(soc = 50, totalElecKwh = 1500.0)!!, 0.5)
    }

    @Test fun `carry reduces remaining kwh`() = runBlocking {
        val c = newCalc(capacity = 72.9, recentAvg = 18.0, carry = 0.5)
        // (50% × 72.9 - 0.5) / 18 × 100 ≈ 199.7 km
        assertEquals(199.7, c.estimate(soc = 50, totalElecKwh = 1500.0)!!, 0.5)
    }

    @Test fun `carry glitch near full capacity is discarded, not treated as real`() = runBlocking {
        // A counter glitch handing back carry close to the full pack must not zero the range —
        // carry above CARRY_SANE_FRACTION of capacity is discarded and treated as 0.
        val c = newCalc(capacity = 72.0, recentAvg = 18.0, carry = 35.99)
        // 50% × 72 = 36 kWh (carry ignored); 36 / 18 × 100 = 200 km
        assertEquals(200.0, c.estimate(soc = 50, totalElecKwh = 1500.0)!!, 0.5)
    }

    @Test fun `zero avg returns null`() = runBlocking {
        val c = newCalc(recentAvg = 0.0)
        assertNull(c.estimate(soc = 50, totalElecKwh = 1500.0))
    }

    @Test fun `detailed exposes avg capacity and remaining kwh`() = runTest {
        val c = newCalc()
        val est = c.estimateDetailed(50, null)!!
        assertEquals(18.0, est.avgKwhPer100, 1e-9)
        assertEquals(72.9, est.capacityKwh, 1e-9)
        assertEquals(36.45, est.remainingKwh, 1e-9)
        assertEquals(est.remainingKwh / est.avgKwhPer100 * 100.0, est.rangeKm, 1e-9)
    }

    @Test fun `detailed null on null soc`() = runTest {
        val c = newCalc()
        assertNull(c.estimateDetailed(null, null))
    }

    @Test fun `estimate delegates to detailed`() = runTest {
        val c = newCalc()
        assertEquals(c.estimateDetailed(50, null)!!.rangeKm, c.estimate(50, null)!!, 1e-9)
    }

    // Sentinel / non-finite guard (MAJOR 1): every bad input gives null
    @Test fun `insane soc, capacity or carry returns null`() = runBlocking {
        data class Case(val label: String, val soc: Int, val capacity: Double, val carry: Double)
        val cases = listOf(
            Case("soc above 100", 101, 72.9, 0.0),
            Case("NaN capacity", 50, Double.NaN, 0.0),
            Case("Infinity capacity", 50, Double.POSITIVE_INFINITY, 0.0),
            Case("NaN carry", 50, 72.9, Double.NaN),
            Case("finite but absurd capacity", 100, Double.MAX_VALUE, 0.0),
            Case("capacity above sane bound", 50, 1001.0, 0.0),
            Case("capacity below sane bound", 50, 0.5, 0.0),
        )
        for (c in cases) {
            val calc = newCalc(capacity = c.capacity, carry = c.carry)
            assertNull("case: ${c.label}", calc.estimate(soc = c.soc, totalElecKwh = 1500.0))
        }
    }

    @Test fun `capacity change applies immediately`() = runBlocking {
        var cap = 50.0
        val c = RangeCalculator(
            buffer = StubBuffer(18.0),
            capacityProvider = { cap },
            socInterpolator = StubInterpolator(0.0),
        )
        val before = c.estimate(soc = 50, totalElecKwh = 1500.0)!!
        cap = 72.9
        val after = c.estimate(soc = 50, totalElecKwh = 1500.0)!!
        assertTrue("range increased after capacity bump", after > before * 1.4)
    }
    @Test fun `manual mode uses supplied battery temperature`() = runTest {
        val table = listOf(
            SettingsRepository.ManualRangePoint(temperatureC = -20, consumptionKwhPer100Km = 30.0),
            SettingsRepository.ManualRangePoint(temperatureC = 20, consumptionKwhPer100Km = 10.0),
        )
        val c = RangeCalculator(
            buffer = StubBuffer(18.0),
            capacityProvider = { 60.0 },
            socInterpolator = StubInterpolator(0.0),
            methodProvider = { SettingsRepository.RANGE_CALC_MANUAL },
            manualTableProvider = { table },
        )

        val cold = c.estimate(soc = 50, totalElecKwh = null, batteryTempC = -20)!!
        val warm = c.estimate(soc = 50, totalElecKwh = null, batteryTempC = 20)!!

        assertEquals(100.0, cold, 1e-9)
        assertEquals(300.0, warm, 1e-9)
    }

    @Test fun `manual mode without battery temperature falls back to auto`() = runTest {
        val table = listOf(
            SettingsRepository.ManualRangePoint(temperatureC = -20, consumptionKwhPer100Km = 30.0),
            SettingsRepository.ManualRangePoint(temperatureC = 20, consumptionKwhPer100Km = 10.0),
        )
        val c = RangeCalculator(
            buffer = StubBuffer(18.0),
            capacityProvider = { 60.0 },
            socInterpolator = StubInterpolator(0.0),
            methodProvider = { SettingsRepository.RANGE_CALC_MANUAL },
            manualTableProvider = { table },
        )

        // 50% × 60 = 30 kWh; 30 / 18 × 100 ≈ 166.7 km — the learned average, not the table
        val est = c.estimateDetailed(soc = 50, totalElecKwh = null, batteryTempC = null)!!
        assertEquals(18.0, est.avgKwhPer100, 1e-9)
        assertEquals(30.0 / 18.0 * 100.0, est.rangeKm, 1e-9)
    }

    @Test fun `manual mode with unusable table falls back to auto`() = runTest {
        // zero consumption makes the manual calculator return null
        val table = listOf(SettingsRepository.ManualRangePoint(temperatureC = 20, consumptionKwhPer100Km = 0.0))
        val c = RangeCalculator(
            buffer = StubBuffer(18.0),
            capacityProvider = { 60.0 },
            socInterpolator = StubInterpolator(0.0),
            methodProvider = { SettingsRepository.RANGE_CALC_MANUAL },
            manualTableProvider = { table },
        )

        val est = c.estimateDetailed(soc = 50, totalElecKwh = null, batteryTempC = 20)!!
        assertEquals(18.0, est.avgKwhPer100, 1e-9)
        assertEquals(30.0 / 18.0 * 100.0, est.rangeKm, 1e-9)
    }

    @Test fun `auto mode uses effectiveCapacityProvider for remainingKwh and carry sanity clamp`() = runTest {
        var carry = 0.0
        val calc = RangeCalculator(
            buffer = StubBuffer(20.0),
            capacityProvider = { 72.9 },
            socInterpolator = object : SocInterpolator(NoOpPrefs()) {
                override fun carryOver(totalElecKwh: Double?, soc: Int?): Double = carry
            },
            effectiveCapacityProvider = { 60.0 },
        )

        val est = calc.estimateDetailed(50, null)!!
        assertEquals(60.0, est.capacityKwh, 1e-9)
        assertEquals(30.0, est.remainingKwh, 1e-9)
        assertEquals(150.0, est.rangeKm, 1e-9)

        // 2.0 > 60.0 * 0.03 (1.8), even though 2.0 < 72.9 * 0.03 (2.187) -> discarded as glitch.
        carry = 2.0
        val estGlitch = calc.estimateDetailed(50, null)!!
        assertEquals(30.0, estGlitch.remainingKwh, 1e-9)
        assertEquals(150.0, estGlitch.rangeKm, 1e-9)
    }

    @Test fun `auto mode forwards exteriorTempC to ConsumptionAvgSource`() = runTest {
        val tempSource = object : ConsumptionAvgSource {
            override suspend fun recentAvgConsumption(exteriorTempC: Int?): Double =
                if (exteriorTempC == -5) 25.0 else 18.0
        }
        val calc = RangeCalculator(
            buffer = tempSource,
            capacityProvider = { 60.0 },
            socInterpolator = StubInterpolator(0.0),
        )

        val cold = calc.estimateDetailed(50, null, exteriorTempC = -5)!!
        val warm = calc.estimateDetailed(50, null, exteriorTempC = 20)!!
        assertEquals(25.0, cold.avgKwhPer100, 1e-9)
        assertEquals(18.0, warm.avgKwhPer100, 1e-9)
    }

    @Test fun `manual mode keeps nominal capacity and ignores effectiveCapacityProvider`() = runTest {
        val table = listOf(
            SettingsRepository.ManualRangePoint(temperatureC = 20, consumptionKwhPer100Km = 10.0),
        )
        val calc = RangeCalculator(
            buffer = StubBuffer(18.0),
            capacityProvider = { 60.0 },
            socInterpolator = StubInterpolator(0.0),
            methodProvider = { SettingsRepository.RANGE_CALC_MANUAL },
            manualTableProvider = { table },
            effectiveCapacityProvider = { 50.0 },
        )

        val est = calc.estimateDetailed(soc = 50, totalElecKwh = null, batteryTempC = 20)!!
        assertEquals(60.0, est.capacityKwh, 1e-9)
        assertEquals(300.0, est.rangeKm, 1e-9)
    }
}

private class StubBuffer(private val avg: Double) : ConsumptionAvgSource {
    override suspend fun recentAvgConsumption(exteriorTempC: Int?): Double = avg
}

private class StubInterpolator(private val carry: Double) : SocInterpolator(
    persistence = NoOpPrefs(),
) {
    override fun carryOver(totalElecKwh: Double?, soc: Int?): Double = carry
}

private class NoOpPrefs : SocInterpolatorPrefs {
    override fun load(): SocInterpolatorState? = null
    override fun save(state: SocInterpolatorState) {}
    override fun clear() {}
}
