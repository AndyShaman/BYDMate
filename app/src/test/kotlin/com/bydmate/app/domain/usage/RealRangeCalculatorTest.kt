package com.bydmate.app.domain.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class RealRangeCalculatorTest {
    private val setup = RangeSetup(engineStartPercent = 30, tankLitres = 83.0, petrolReservePercent = 3)

    private fun rates(): RealRangeRates = RealRangeRates.initial(
        profileId = "p",
        estimates = RealRangeEstimates(80.0, 800.0),
        engineStartPercent = 30,
        tankLitres = 83.0,
        petrolReservePercent = 3,
        nowMs = 0L,
    )

    @Suppress("LongParameterList") // test factory: every override is optional
    private fun inputs(
        soc: Int? = 100,
        fuel: Int? = 100,
        outsideC: Double? = 15.0,
        at: Long = 1_000L,
        carEv: Int? = 120,
        carFuel: Int? = 900,
    ) = RealRangeInputs(soc, fuel, outsideC, carEv, carFuel, at)

    private fun lr(rate: Double, km: Double, variance: Double = 0.0, vw: Int = 0) =
        LearnedRate(rate, variance, km, windows = 1, varianceWindows = vw)

    private fun RealRangeRates.withElectric(
        all: LearnedRate = electric.all,
        bands: Map<TemperatureBand, LearnedRate> = electric.bands,
    ) = copy(electric = SourceRates(all, bands))

    private fun RealRangeRates.withPetrol(
        all: LearnedRate = petrol.all,
        bands: Map<TemperatureBand, LearnedRate> = petrol.bands,
    ) = copy(petrol = SourceRates(all, bands))

    @Test
    fun `full battery and tank with starting rates give 80 and about 800 km`() {
        val r = RealRangeCalculator.compute(rates(), setup, inputs(), nowElapsedMs = 2_000L)
        assertEquals(RealRangeStatus.LIVE, r.status)
        assertEquals(80.0, r.electric!!.km, 1e-6)
        assertEquals(800.0, r.petrol!!.km, 1e-6)
        assertEquals(880.0, r.combinedKm!!, 1e-6)
        assertEquals(120, r.electric!!.carKm)
        assertEquals(900, r.petrol!!.carKm)
        assertEquals(RealRangeEvidence.YOUR_ESTIMATE, r.electric!!.evidence)
    }

    @Test
    fun `soc at or below engine start gives zero electric km`() {
        val r = RealRangeCalculator.compute(rates(), setup, inputs(soc = 25, fuel = 3), nowElapsedMs = 2_000L)
        assertEquals(0.0, r.electric!!.km, 1e-9)
        assertEquals(0.0, r.petrol!!.km, 1e-9)
    }

    @Test
    fun `band rate is used only after 30 km electric and 100 km petrol`() {
        val band = TemperatureBand.TEN_TO_20
        val base = rates()
        val eAll = base.electric.all
        val pAll = base.petrol.all
        val young = base
            .withElectric(bands = mapOf(band to lr(1.0, 29.9)))
            .withPetrol(bands = mapOf(band to lr(0.2, 99.9)))
        val y = RealRangeCalculator.compute(young, setup, inputs(outsideC = 15.0), 2_000L)
        assertEquals(RateBasis.ALL_TEMPERATURES, y.electric!!.basis)
        assertEquals(RateBasis.ALL_TEMPERATURES, y.petrol!!.basis)
        assertEquals(70.0 / eAll.rate, y.electric!!.km, 1e-6)

        val old = base
            .withElectric(bands = mapOf(band to lr(1.0, 30.0)))
            .withPetrol(bands = mapOf(band to lr(0.2, 100.0)))
        val o = RealRangeCalculator.compute(old, setup, inputs(outsideC = 15.0), 2_000L)
        assertEquals(RateBasis.BAND, o.electric!!.basis)
        assertEquals(RateBasis.BAND, o.petrol!!.basis)
        assertEquals(70.0, o.electric!!.km, 1e-6)
        assertEquals(97.0 / 100.0 * 83.0 / 0.2, o.petrol!!.km, 1e-6)
        assertEquals(TemperatureBand.TEN_TO_20, o.band)
        assertEquals(pAll.rate > 0, true)
    }

    @Test
    fun `missing temperature uses the all temperature rate`() {
        val band = TemperatureBand.TEN_TO_20
        val withBand = rates().withElectric(bands = mapOf(band to lr(1.0, 500.0)))
        val r = RealRangeCalculator.compute(withBand, setup, inputs(outsideC = null), 2_000L)
        assertEquals(RateBasis.ALL_TEMPERATURES, r.electric!!.basis)
        assertNull(r.band)
        val bad = RealRangeCalculator.compute(withBand, setup, inputs(outsideC = 90.0), 2_000L)
        assertEquals(RateBasis.ALL_TEMPERATURES, bad.electric!!.basis)
        assertNull(bad.band)
    }

    @Test
    fun `stale or missing SoC returns last known with its time and persisted spread`() {
        val lk = LastKnownRange(
            electric = LastKnownPart(50.0, 40.0, 60.0, rough = false),
            petrol = LastKnownPart(400.0, 300.0, 500.0, rough = true),
            atWallMs = 777L,
        )
        val base = rates().copy(lastKnown = lk)
        val stale = RealRangeCalculator.compute(base, setup, inputs(at = 1_000L), nowElapsedMs = 61_001L)
        assertEquals(RealRangeStatus.LAST_KNOWN, stale.status)
        assertEquals(777L, stale.lastKnownAtWallMs)
        assertEquals(50.0, stale.electric!!.km, 1e-9)
        assertEquals(40.0, stale.electric!!.lowKm, 1e-9)
        assertEquals(60.0, stale.electric!!.highKm, 1e-9)
        assertFalse(stale.electric!!.rough)
        assertTrue(stale.petrol!!.rough)
        assertNull(stale.electric!!.carKm)
        assertEquals(RateBasis.ALL_TEMPERATURES, stale.electric!!.basis)
        assertEquals(450.0, stale.combinedKm!!, 1e-9)
        assertEquals(340.0, stale.combinedLowKm!!, 1e-9)
        assertEquals(560.0, stale.combinedHighKm!!, 1e-9)
        assertNull(stale.band)

        val fresh = RealRangeCalculator.compute(base, setup, inputs(at = 1_000L), nowElapsedMs = 61_000L)
        assertEquals(RealRangeStatus.LIVE, fresh.status)

        val noSoc = RealRangeCalculator.compute(base, setup, inputs(soc = null), 2_000L)
        assertEquals(RealRangeStatus.LAST_KNOWN, noSoc.status)
        val noFuel = RealRangeCalculator.compute(base, setup, inputs(fuel = null), 2_000L)
        assertEquals(RealRangeStatus.LAST_KNOWN, noFuel.status)
        val noInputs = RealRangeCalculator.compute(base, setup, null, 2_000L)
        assertEquals(RealRangeStatus.LAST_KNOWN, noInputs.status)
    }

    @Test
    fun `last known evidence comes from current rates`() {
        val lk = LastKnownRange(
            LastKnownPart(50.0, 40.0, 60.0, false),
            LastKnownPart(400.0, 300.0, 500.0, false),
            atWallMs = 1L,
        )
        val base = rates().copy(lastKnown = lk)
            .withElectric(all = lr(0.9, 200.0))
            .withPetrol(all = lr(0.1, 50.0))
        val r = RealRangeCalculator.compute(base, setup, null, 2_000L)
        assertEquals(RealRangeEvidence.LEARNED, r.electric!!.evidence)
        assertEquals(200.0, r.electric!!.learnedKm, 1e-9)
        assertEquals(RealRangeEvidence.YOUR_ESTIMATE, r.petrol!!.evidence)
        assertEquals(50.0, r.petrol!!.learnedKm, 1e-9)
    }

    @Test
    fun `no inputs and no last known is waiting`() {
        val r = RealRangeCalculator.compute(rates(), setup, null, 2_000L)
        assertEquals(RealRangeStatus.WAITING, r.status)
        assertNull(r.electric)
        assertNull(r.petrol)
        assertNull(r.combinedKm)
        assertNull(r.lastKnownAtWallMs)
    }

    @Test
    fun `evidence thresholds 30, 150 and 100, 600`() {
        val e = RealRangeCalculator::evidence
        assertEquals(RealRangeEvidence.YOUR_ESTIMATE, e(0.0, 30.0, 150.0))
        assertEquals(RealRangeEvidence.YOUR_ESTIMATE, e(29.9, 30.0, 150.0))
        assertEquals(RealRangeEvidence.LEARNING, e(30.0, 30.0, 150.0))
        assertEquals(RealRangeEvidence.LEARNING, e(149.9, 30.0, 150.0))
        assertEquals(RealRangeEvidence.LEARNED, e(150.0, 30.0, 150.0))
        assertEquals(RealRangeEvidence.YOUR_ESTIMATE, e(99.9, 100.0, 600.0))
        assertEquals(RealRangeEvidence.LEARNING, e(100.0, 100.0, 600.0))
        assertEquals(RealRangeEvidence.LEARNING, e(599.9, 100.0, 600.0))
        assertEquals(RealRangeEvidence.LEARNED, e(600.0, 100.0, 600.0))

        val r = RealRangeCalculator.compute(
            rates().withElectric(all = lr(1.0, 160.0)).withPetrol(all = lr(0.1, 120.0)),
            setup, inputs(outsideC = null), 2_000L,
        )
        assertEquals(RealRangeEvidence.LEARNED, r.electric!!.evidence)
        assertEquals(RealRangeEvidence.LEARNING, r.petrol!!.evidence)
    }

    @Test
    fun `spread is plus minus 20 percent and rough before 5 variance windows`() {
        val r = RealRangeCalculator.compute(
            rates().withElectric(all = lr(1.0, 100.0, variance = 0.25, vw = 4)),
            setup, inputs(outsideC = null), 2_000L,
        )
        val e = r.electric!!
        assertEquals(70.0, e.km, 1e-6)
        assertEquals(56.0, e.lowKm, 1e-6)
        assertEquals(84.0, e.highKm, 1e-6)
        assertTrue(e.rough)
    }

    @Test
    fun `spread uses one sigma after 5 windows`() {
        val sigma = sqrt(0.25)
        val r = RealRangeCalculator.compute(
            rates().withElectric(all = lr(1.0, 100.0, variance = 0.25, vw = 5)),
            setup, inputs(outsideC = null), 2_000L,
        )
        val e = r.electric!!
        assertFalse(e.rough)
        assertEquals(70.0 / (1.0 + sigma), e.lowKm, 1e-6)
        assertEquals(70.0 / (1.0 - sigma), e.highKm, 1e-6)

        val wide = RealRangeCalculator.compute(
            rates().withElectric(all = lr(1.0, 100.0, variance = 1.0, vw = 5)),
            setup, inputs(outsideC = null), 2_000L,
        )
        assertEquals(140.0, wide.electric!!.highKm, 1e-6)
        assertEquals(35.0, wide.electric!!.lowKm, 1e-6)
    }

    @Test
    fun `combined band sums lower and upper bounds`() {
        val r = RealRangeCalculator.compute(rates(), setup, inputs(outsideC = null), 2_000L)
        val e = r.electric!!
        val p = r.petrol!!
        assertEquals(e.km + p.km, r.combinedKm!!, 1e-6)
        assertEquals(e.lowKm + p.lowKm, r.combinedLowKm!!, 1e-6)
        assertEquals(e.highKm + p.highKm, r.combinedHighKm!!, 1e-6)
        assertEquals(704.0, r.combinedLowKm!!, 1e-6)
        assertEquals(1056.0, r.combinedHighKm!!, 1e-6)
    }

    @Test
    fun `combined and petrol round to 10 km, electric to 1 km`() {
        assertEquals(660, RealRangeCalculator.roundCombined(663.4))
        assertEquals(670, RealRangeCalculator.roundCombined(665.0))
        assertEquals(28, RealRangeCalculator.roundElectric(27.6))
        assertEquals(27, RealRangeCalculator.roundElectric(27.4))
    }

    @Test
    fun `temperature effect hidden unless both bands have 30 km`() {
        val cold = TemperatureBand.ZERO_TO_10
        val mild = TemperatureBand.TEN_TO_20
        fun compute(coldKm: Double, mildKm: Double, outside: Double = 5.0): RealRange =
            RealRangeCalculator.compute(
                rates().withElectric(bands = mapOf(cold to lr(1.25, coldKm), mild to lr(1.0, mildKm))),
                setup, inputs(outsideC = outside), 2_000L,
            )
        assertEquals(20, compute(40.0, 40.0).temperatureEffectPercent)
        assertNull(compute(29.0, 40.0).temperatureEffectPercent)
        assertNull(compute(40.0, 29.0).temperatureEffectPercent)
        assertNull(compute(40.0, 40.0, outside = 15.0).temperatureEffectPercent)
        assertNull(compute(40.0, 40.0, outside = 90.0).temperatureEffectPercent)
        assertNotNull(compute(40.0, 40.0).band)
    }
}
