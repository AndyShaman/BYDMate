package com.bydmate.app.domain.usage

import com.bydmate.app.data.local.entity.TripEntity

/** Replays stored trips, oldest first, into the learned rates. Pure. */
fun seedFromTrips(rates: RealRangeRates, trips: List<TripEntity>, engineStartPercent: Int): SeedResult {
    var electric = rates.electric
    var petrol = rates.petrol
    var drives = rates.learnedDrives
    var electricTrips = 0
    var petrolTrips = 0
    var skipped = 0
    var earliest: Long? = null
    for (t in trips.sortedWith(compareBy<TripEntity> { it.startTs }.thenBy { it.id })) {
        val (electricSample, petrolSample) = tripSamples(t, engineStartPercent)
        if (electricSample == null && petrolSample == null) {
            skipped++
            continue
        }
        electricSample?.let {
            electric = RealRangeLearner.apply(electric, it, RealRangePolicy.ELECTRIC_LEARNED_KM)
            electricTrips++
        }
        petrolSample?.let {
            petrol = RealRangeLearner.apply(petrol, it, RealRangePolicy.PETROL_LEARNED_KM)
            petrolTrips++
        }
        drives++
        earliest = minOf(earliest ?: t.startTs, t.startTs)
    }
    return SeedResult(rates.copy(electric = electric, petrol = petrol, learnedDrives = drives), electricTrips, petrolTrips, skipped, earliest)
}

/** The battery and the petrol sample one stored trip gives; either may be null. */
private fun tripSamples(t: TripEntity, engineStartPercent: Int): Pair<RealRangeLearner.RateSample?, RealRangeLearner.RateSample?> {
    val km = t.distanceKm?.takeIf { it.isFinite() && it > 0 } ?: return null to null
    val temp = t.exteriorTemp?.toDouble()?.takeIf { it in RealRangePolicy.OUTSIDE_MIN_C..RealRangePolicy.OUTSIDE_MAX_C }
    return electricSample(t, km, temp) to petrolSample(t, km, temp, engineStartPercent)
}

private fun electricSample(t: TripEntity, km: Double, temp: Double?): RealRangeLearner.RateSample? {
    val hev = t.hevKm?.takeIf { it.isFinite() && it <= RealRangePolicy.SEED_MAX_HEV_FRACTION * km } ?: return null
    val s0 = t.socStart ?: return null
    val s1 = t.socEnd ?: return null
    val evKm = km - hev
    if (s0 - s1 < RealRangePolicy.SEED_MIN_SOC_DROP || evKm <= 0) return null
    return RealRangeLearner.RateSample((s0 - s1) / evKm, evKm, temp, true)
}

private fun petrolSample(t: TripEntity, km: Double, temp: Double?, engineStartPercent: Int): RealRangeLearner.RateSample? {
    val s0 = t.socStart ?: return null
    val fuel = t.fuelLiters?.takeIf { it.isFinite() && it > 0 } ?: return null
    if (s0 > engineStartPercent + RealRangePolicy.SEED_PETROL_START_MARGIN) return null
    return RealRangeLearner.RateSample(fuel / km, km, temp, true)
}
