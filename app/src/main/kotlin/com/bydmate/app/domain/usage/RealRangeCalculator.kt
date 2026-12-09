package com.bydmate.app.domain.usage

import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class RealRangeEvidence { YOUR_ESTIMATE, LEARNING, LEARNED }

enum class RateBasis { BAND, ALL_TEMPERATURES }

enum class RealRangeStatus { LIVE, LAST_KNOWN, WAITING }

data class RealRangePart(
    val km: Double,
    val lowKm: Double,
    val highKm: Double,
    val rough: Boolean,
    val evidence: RealRangeEvidence,
    val learnedKm: Double,
    val basis: RateBasis,
    val carKm: Int?,
)

data class RealRange(
    val status: RealRangeStatus,
    val electric: RealRangePart?,
    val petrol: RealRangePart?,
    val combinedKm: Double?,
    val combinedLowKm: Double?,
    val combinedHighKm: Double?,
    val band: TemperatureBand?,
    val temperatureEffectPercent: Int?,
    val lastKnownAtWallMs: Long?,
)

data class RealRangeInputs(
    val soc: Int?,
    val fuelPercent: Int?,
    val outsideC: Double?,
    val carEvKm: Int?,
    val carFuelKm: Int?,
    val measuredAtElapsedMs: Long,
)

data class RangeSetup(val engineStartPercent: Int, val tankLitres: Double, val petrolReservePercent: Int)

object RealRangeCalculator {
    fun selectRate(s: SourceRates, band: TemperatureBand?, bandMinKm: Double): Pair<LearnedRate, RateBasis> {
        val b = band?.let { s.bands[it] }
        return if (b != null && b.learnedKm >= bandMinKm) b to RateBasis.BAND else s.all to RateBasis.ALL_TEMPERATURES
    }

    fun evidence(learnedKm: Double, estimateBelowKm: Double, learnedFromKm: Double): RealRangeEvidence = when {
        learnedKm < estimateBelowKm -> RealRangeEvidence.YOUR_ESTIMATE
        learnedKm < learnedFromKm -> RealRangeEvidence.LEARNING
        else -> RealRangeEvidence.LEARNED
    }

    /** Range for [usable] units of fuel at [rate] units per km, with the spread from [rate]'s variance. */
    @Suppress("LongParameterList") // flat values of one source, all used directly
    private fun part(
        usable: Double,
        rate: LearnedRate,
        basis: RateBasis,
        estimateBelowKm: Double,
        learnedFromKm: Double,
        carKm: Int?,
    ): RealRangePart {
        val km = usable / rate.rate
        val rough = rate.varianceWindows < RealRangePolicy.SIGMA_MIN_WINDOWS
        val low: Double
        val high: Double
        if (rough) {
            low = km * (1 - RealRangePolicy.ROUGH_FRACTION)
            high = km * (1 + RealRangePolicy.ROUGH_FRACTION)
        } else {
            val sigma = sqrt(rate.variance)
            low = usable / (rate.rate + sigma)
            high = if (rate.rate - sigma <= 0.0) 2 * km else usable / (rate.rate - sigma)
        }
        return RealRangePart(
            km = km,
            lowKm = low,
            highKm = high,
            rough = rough,
            evidence = evidence(rate.learnedKm, estimateBelowKm, learnedFromKm),
            learnedKm = rate.learnedKm,
            basis = basis,
            carKm = carKm,
        )
    }

    @Suppress("LongParameterList") // the fields of RealRange that are not derived from the two parts
    private fun combined(status: RealRangeStatus, e: RealRangePart, p: RealRangePart, band: TemperatureBand?, effect: Int?, at: Long?) =
        RealRange(
            status = status,
            electric = e,
            petrol = p,
            combinedKm = e.km + p.km,
            combinedLowKm = e.lowKm + p.lowKm,
            combinedHighKm = e.highKm + p.highKm,
            band = band,
            temperatureEffectPercent = effect,
            lastKnownAtWallMs = at,
        )

    fun compute(
        rates: RealRangeRates,
        setup: RangeSetup,
        inputs: RealRangeInputs?,
        nowElapsedMs: Long,
    ): RealRange {
        val soc = inputs?.soc
        val fuel = inputs?.fuelPercent
        val fresh = inputs != null && soc != null && fuel != null &&
            nowElapsedMs - inputs.measuredAtElapsedMs <= RealRangePolicy.INPUT_MAX_AGE_MS
        if (!fresh) return fromLastKnown(rates)
        inputs!!
        val outside = inputs.outsideC?.takeIf { it in RealRangePolicy.OUTSIDE_MIN_C..RealRangePolicy.OUTSIDE_MAX_C }
        val band = outside?.let { TemperatureBand.of(it) }
        val (eRate, eBasis) = selectRate(rates.electric, band, RealRangePolicy.ELECTRIC_BAND_MIN_KM)
        val (pRate, pBasis) = selectRate(rates.petrol, band, RealRangePolicy.PETROL_BAND_MIN_KM)
        val e = part(
            usable = max(soc!! - setup.engineStartPercent, 0).toDouble(),
            rate = eRate, basis = eBasis,
            estimateBelowKm = RealRangePolicy.ELECTRIC_BAND_MIN_KM,
            learnedFromKm = RealRangePolicy.ELECTRIC_LEARNED_KM,
            carKm = inputs.carEvKm,
        )
        val p = part(
            usable = max(fuel!! - setup.petrolReservePercent, 0) / 100.0 * setup.tankLitres,
            rate = pRate, basis = pBasis,
            estimateBelowKm = RealRangePolicy.PETROL_BAND_MIN_KM,
            learnedFromKm = RealRangePolicy.PETROL_LEARNED_KM,
            carKm = inputs.carFuelKm,
        )
        return combined(RealRangeStatus.LIVE, e, p, band, temperatureEffect(rates, band), null)
    }

    private fun temperatureEffect(rates: RealRangeRates, band: TemperatureBand?): Int? {
        if (band == null || band == TemperatureBand.TEN_TO_20) return null
        val now = rates.electric.bands[band] ?: return null
        val mild = rates.electric.bands[TemperatureBand.TEN_TO_20] ?: return null
        val min = RealRangePolicy.ELECTRIC_BAND_MIN_KM
        if (now.learnedKm < min || mild.learnedKm < min) return null
        return ((1 - mild.rate / now.rate) * 100).roundToInt()
    }

    private fun fromLastKnown(rates: RealRangeRates): RealRange {
        val lk = rates.lastKnown ?: return RealRange(RealRangeStatus.WAITING, null, null, null, null, null, null, null, null)
        fun of(k: LastKnownPart, r: LearnedRate, below: Double, from: Double) = RealRangePart(
            km = k.km, lowKm = k.lowKm, highKm = k.highKm, rough = k.rough,
            evidence = evidence(r.learnedKm, below, from), learnedKm = r.learnedKm,
            basis = RateBasis.ALL_TEMPERATURES, carKm = null,
        )
        val e = of(lk.electric, rates.electric.all, RealRangePolicy.ELECTRIC_BAND_MIN_KM, RealRangePolicy.ELECTRIC_LEARNED_KM)
        val p = of(lk.petrol, rates.petrol.all, RealRangePolicy.PETROL_BAND_MIN_KM, RealRangePolicy.PETROL_LEARNED_KM)
        return combined(RealRangeStatus.LAST_KNOWN, e, p, null, null, lk.atWallMs)
    }

    fun roundCombined(km: Double): Int = (km / 10).roundToInt() * 10

    fun roundElectric(km: Double): Int = km.roundToInt()
}
