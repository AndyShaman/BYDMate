package com.bydmate.app.domain.usage

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Pure exponentially weighted learner for the real-range rates. */
object RealRangeLearner {
    private const val ELECTRIC_VARIANCE_MIN_SOC = RealRangePolicy.ELECTRIC_VARIANCE_MIN_SOC

    fun update(r: LearnedRate, x: Double, d: Double, dScale: Double, updateVariance: Boolean): LearnedRate {
        val alpha = 1.0 - exp(-d / dScale)
        val delta = x - r.rate
        return r.copy(
            rate = r.rate + alpha * delta,
            variance = if (updateVariance) (1.0 - alpha) * (r.variance + alpha * delta * delta) else r.variance,
            learnedKm = r.learnedKm + d,
            windows = r.windows + 1,
            varianceWindows = r.varianceWindows + if (updateVariance) 1 else 0,
        )
    }

    data class RateSample(val x: Double, val km: Double, val temperatureC: Double?, val updateVariance: Boolean)

    fun apply(source: SourceRates, sample: RateSample, dScale: Double): SourceRates {
        val band = sample.temperatureC?.let { TemperatureBand.of(it) }
        var bands = source.bands
        if (band != null && band !in bands) {
            bands = bands + (band to source.all.copy(learnedKm = 0.0, windows = 0, varianceWindows = 0))
        }
        val all = update(source.all, sample.x, sample.km, dScale, sample.updateVariance)
        if (band != null) {
            bands = bands + (band to update(bands.getValue(band), sample.x, sample.km, dScale, sample.updateVariance))
        }
        return SourceRates(all, bands)
    }

    fun qualifies(w: DrivingUsageWindow): Boolean {
        if (w.socStart !in 0..100 || w.socEnd !in 0..100 || w.minSoc !in 0..100 || w.maxSoc !in 0..100) return false
        if (w.minSoc > min(w.socStart, w.socEnd) || w.maxSoc < max(w.socStart, w.socEnd)) return false
        if (!w.distanceKm.isFinite() || w.distanceKm <= 0) return false
        return when (w.source) {
            UsageSource.ELECTRIC ->
                w.distanceKm <= UsagePolicy.MAX_ELECTRIC_KM &&
                    w.observedMs in 1..UsagePolicy.MAX_ELECTRIC_MS &&
                    UsagePolicy.electricQualifies(w.distanceKm, w.socStart - w.socEnd)
            UsageSource.PETROL ->
                w.distanceKm <= UsagePolicy.MAX_PETROL_KM &&
                    w.observedMs in 1..UsagePolicy.MAX_PETROL_MS &&
                    w.fuelLitres <= UsagePolicy.MAX_FUEL_LITRES &&
                    UsagePolicy.petrolQualifies(w.distanceKm, w.fuelLitres, w.socStart, w.socEnd, w.minSoc, w.maxSoc)
        }
    }

    fun learnWindows(rates: RealRangeRates, windows: List<DrivingUsageWindow>, existingIds: Set<String>): RealRangeRates {
        val learned = mutableSetOf<String>()
        var electric = rates.electric
        var petrol = rates.petrol
        val candidates = windows
            .filter { it.id !in rates.learnedWindowIds && it.profileId == rates.profileId && qualifies(it) }
            .sortedWith(compareBy<DrivingUsageWindow> { it.endWallMs }.thenBy { it.id })
        for (w in candidates) {
            if (!learned.add(w.id)) continue
            when (w.source) {
                UsageSource.ELECTRIC -> {
                    val drop = w.socStart - w.socEnd
                    electric = apply(
                        electric,
                        RateSample(drop / w.distanceKm, w.distanceKm, w.temperatureC, drop >= ELECTRIC_VARIANCE_MIN_SOC),
                        RealRangePolicy.ELECTRIC_LEARNED_KM,
                    )
                }
                UsageSource.PETROL -> petrol = apply(
                    petrol,
                    RateSample(w.fuelLitres / w.distanceKm, w.distanceKm, w.temperatureC, true),
                    RealRangePolicy.PETROL_LEARNED_KM,
                )
            }
        }
        return rates.copy(
            electric = electric,
            petrol = petrol,
            learnedWindowIds = (rates.learnedWindowIds intersect existingIds) union learned,
            learnedDrives = rates.learnedDrives + if (learned.isNotEmpty()) 1 else 0,
        )
    }
}
