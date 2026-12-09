package com.bydmate.app.domain.usage

import com.bydmate.app.data.local.entity.TripEntity

data class SeedResult(
    val rates: RealRangeRates,
    val electricTrips: Int,
    val petrolTrips: Int,
    val skippedTrips: Int,
    val earliestTripMs: Long?,
)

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
        val temp = t.exteriorTemp?.toDouble()?.takeIf { it in RealRangePolicy.OUTSIDE_MIN_C..RealRangePolicy.OUTSIDE_MAX_C }
        val km = t.distanceKm?.takeIf { it.isFinite() && it > 0 }
        var gave = false
        if (km != null) {
            val hev = t.hevKm
            val s0 = t.socStart
            val s1 = t.socEnd
            if (hev != null && s0 != null && s1 != null && hev.isFinite() &&
                hev <= RealRangePolicy.SEED_MAX_HEV_FRACTION * km &&
                s0 - s1 >= RealRangePolicy.SEED_MIN_SOC_DROP
            ) {
                val evKm = km - hev
                if (evKm > 0) {
                    electric = RealRangeLearner.apply(
                        electric,
                        RealRangeLearner.RateSample((s0 - s1) / evKm, evKm, temp, true),
                        RealRangePolicy.ELECTRIC_LEARNED_KM,
                    )
                    electricTrips++
                    gave = true
                }
            }
            val fuel = t.fuelLiters
            if (s0 != null && s0 <= engineStartPercent + RealRangePolicy.SEED_PETROL_START_MARGIN &&
                fuel != null && fuel.isFinite() && fuel > 0
            ) {
                petrol = RealRangeLearner.apply(
                    petrol,
                    RealRangeLearner.RateSample(fuel / km, km, temp, true),
                    RealRangePolicy.PETROL_LEARNED_KM,
                )
                petrolTrips++
                gave = true
            }
        }
        if (gave) {
            drives++
            if (earliest == null || t.startTs < earliest) earliest = t.startTs
        } else {
            skipped++
        }
    }
    return SeedResult(rates.copy(electric = electric, petrol = petrol, learnedDrives = drives), electricTrips, petrolTrips, skipped, earliest)
}
