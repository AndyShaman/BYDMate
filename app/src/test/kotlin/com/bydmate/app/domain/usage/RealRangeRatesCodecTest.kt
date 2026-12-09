package com.bydmate.app.domain.usage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RealRangeRatesCodecTest {
    private fun sample(): RealRangeRates {
        val base = RealRangeRates.initial(
            "profile-1", RealRangeEstimates(80.0, 800.0), 30, 83.0, 3, 1_000L,
        )
        return base.copy(
            electric = base.electric.copy(
                all = LearnedRate(0.9, 0.01, 55.0, 4, 3),
                bands = mapOf(TemperatureBand.ZERO_TO_10 to LearnedRate(1.1, 0.02, 20.0, 2, 1)),
            ),
            petrol = base.petrol.copy(all = LearnedRate(0.11, 0.001, 210.0, 6, 5)),
            learnedWindowIds = setOf("w1", "w2"),
            learnedDrives = 7,
            learningSinceMs = 123L,
            lastKnown = LastKnownRange(
                LastKnownPart(60.5, 50.0, 70.0, false),
                LastKnownPart(500.25, 400.0, 600.0, true),
                9_999L,
            ),
            carFull = CarFullSnapshot(75, 820),
        )
    }

    @Test fun `round trip keeps every field`() {
        val r = sample()
        assertEquals(r, RealRangeRatesCodec.decode(RealRangeRatesCodec.encode(r)))
    }

    @Test fun `initial rates convert 80 km over 70 points and 800 km over 80_51 litres`() {
        val r = RealRangeRates.initial("p", RealRangeEstimates(80.0, 800.0), 30, 83.0, 3, 0L)
        assertEquals(70.0 / 80.0, r.electric.all.rate, 1e-9)
        assertEquals(83.0 * 97 / 100 / 800.0, r.petrol.all.rate, 1e-9)
        assertEquals(0.1006, r.petrol.all.rate, 1e-4)
        assertEquals(0, r.electric.all.windows)
        assertEquals(0.0, r.electric.all.learnedKm, 0.0)
        assert(r.electric.bands.isEmpty() && r.petrol.bands.isEmpty())
        assertEquals(CarFullSnapshot(null, null), r.carFull)
    }

    @Test fun `decode rejects malformed, unknown version, zero or NaN rate and negative km without throwing`() {
        val good = RealRangeRatesCodec.encode(sample())
        assertNotNull(RealRangeRatesCodec.decode(good))
        assertNull(RealRangeRatesCodec.decode(""))
        assertNull(RealRangeRatesCodec.decode("   "))
        assertNull(RealRangeRatesCodec.decode("{not json"))
        assertNull(RealRangeRatesCodec.decode("[]"))
        assertNull(RealRangeRatesCodec.decode(good.replaceFirst("\"version\":1", "\"version\":2")))
        assertNull(RealRangeRatesCodec.decode(good.replaceFirst("\"rate\":0.9", "\"rate\":0")))
        assertNull(RealRangeRatesCodec.decode(good.replaceFirst("\"rate\":0.9", "\"rate\":-1")))
        assertNull(RealRangeRatesCodec.decode(good.replaceFirst("\"rate\":0.9", "\"rate\":\"NaN\"")))
        assertNull(RealRangeRatesCodec.decode(good.replaceFirst("\"learnedKm\":55", "\"learnedKm\":-1")))
        assertNull(RealRangeRatesCodec.decode(good.replaceFirst("\"variance\":0.01", "\"variance\":-0.5")))
    }

    @Test fun `unknown band keys are dropped`() {
        val good = RealRangeRatesCodec.encode(sample())
        val patched = good.replace("\"ZERO_TO_10\"", "\"BOGUS\"")
        val decoded = RealRangeRatesCodec.decode(patched)
        assertNotNull(decoded)
        assertEquals(true, decoded!!.electric.bands.isEmpty())
    }

    @Test fun `band bounds are half open`() {
        assertEquals(TemperatureBand.MINUS_10_TO_0, TemperatureBand.of(-10.0))
        assertEquals(TemperatureBand.ZERO_TO_10, TemperatureBand.of(0.0))
        assertEquals(TemperatureBand.ABOVE_20, TemperatureBand.of(20.0))
        assertEquals(TemperatureBand.BELOW_MINUS_10, TemperatureBand.of(-10.01))
        assertEquals(TemperatureBand.TEN_TO_20, TemperatureBand.of(19.99))
    }
}
