package com.bydmate.app.domain.calculator

import com.bydmate.app.data.local.TripEnergySanity
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.trips.TripCounterMath
import com.bydmate.app.data.trips.TripEnergySource
import kotlin.math.abs

/**
 * Pure range-history math (#535):
 * - auto-calibrated effective battery capacity from measured BMS trips + SoH
 * - seasonal gross consumption blending recent ~150 km (driving + confirmed idle) with
 *   historical driving trips near the current exterior temperature (±5 °C).
 */
object RangeHistoryMath {

    private const val MIN_CAPACITY_TRIP_KM = 10.0
    private const val MIN_CAPACITY_SOC_DELTA = 5
    private const val CAPACITY_WINDOW_TRIPS = 20
    private const val MIN_CAPACITY_TRIPS = 5
    private const val MIN_CAPACITY_FRACTION = 0.75
    private const val MAX_CAPACITY_FRACTION = 1.00

    private const val RECENT_WINDOW_KM = 150.0
    private const val MIN_RECENT_WINDOW_KM = 30.0
    private const val MIN_DRIVING_KM = 3.0
    private const val SEASONAL_TEMP_BAND_C = 5.0
    private const val MIN_SEASONAL_TRIPS = 5
    private const val SEASONAL_WINDOW_TRIPS = 25
    private const val MAX_IDLE_MULTIPLIER = 1.25
    private const val MAX_SEASONAL_CONFIDENCE = 0.40
    private const val SEASONAL_CONFIDENCE_DIVISOR = 30.0

    private data class RecentWindow(
        val energyKwh: Double,
        val distanceKm: Double,
        val driveKwh: Double,
        val idleKwh: Double,
    )

    /**
     * Effective usable battery capacity (kWh) calibrated from recent measured trips.
     * Falls back to `nominalCapacityKwh * sohFactor(sohPercent)` until at least 5 qualifying
     * trips exist, and clamps the calibrated value to `[0.75, 1.00]` of that SoH-adjusted nominal.
     */
    fun effectiveCapacityKwh(
        tripsChronological: List<TripEntity>,
        nominalCapacityKwh: Double,
        sohPercent: Double? = null,
    ): Double {
        val sohNominal = nominalCapacityKwh * TripEnergySanity.sohFactor(sohPercent)
        val qualifying = tripsChronological
            .filter(::isCapacityCalibratingTrip)
            .takeLast(CAPACITY_WINDOW_TRIPS)
        if (qualifying.size < MIN_CAPACITY_TRIPS) return sohNominal

        val sumKwh = qualifying.sumOf { it.kwhConsumed!! }
        val sumSocDrop = qualifying.sumOf { (it.socStart!! - it.socEnd!!).toDouble() }
        val rawCap = sumKwh / (sumSocDrop / 100.0)
        return rawCap.coerceIn(
            MIN_CAPACITY_FRACTION * sohNominal,
            MAX_CAPACITY_FRACTION * sohNominal,
        )
    }

    /**
     * Historical gross consumption (kWh/100km) over the most recent ~150 km (including confirmed
     * zero-km idle stops and short trips), optionally blended with historical driving trips
     * recorded within ±5 °C of [exteriorTempC] scaled by the recent idle overhead multiplier.
     */
    fun seasonalGrossConsumption(
        tripsChronological: List<TripEntity>,
        exteriorTempC: Int? = null,
        fallback: Double = RangeAvgSource.FALLBACK_KWH_PER_100KM,
    ): Double {
        val recent = computeRecentWindow(tripsChronological)
        val recentGross = if (recent.distanceKm >= MIN_RECENT_WINDOW_KM) {
            (recent.energyKwh / recent.distanceKm * 100.0)
                .takeIf { it in TripRepository.AVG_SANE_KWH_PER_100KM } ?: fallback
        } else {
            drivingAverage(tripsChronological) ?: fallback
        }

        if (exteriorTempC == null) return recentGross

        val matched = tripsChronological.filter { trip ->
            isSaneDrivingTrip(trip) &&
                TripCounterMath.tripExteriorAvg(trip.exteriorTemp, trip.exteriorTempEnd)
                    ?.let { abs(it - exteriorTempC) <= SEASONAL_TEMP_BAND_C } == true
        }
        if (matched.size < MIN_SEASONAL_TRIPS) return recentGross

        val recentMatched = matched.takeLast(SEASONAL_WINDOW_TRIPS)
        val tAvg = recentMatched.sumOf { it.kwhConsumed!! } /
            recentMatched.sumOf { it.distanceKm!! } * 100.0
        val idleRatio = if (recent.driveKwh > 0.0) recent.idleKwh / recent.driveKwh else 0.0
        val idleMult = (1.0 + idleRatio).coerceAtMost(MAX_IDLE_MULTIPLIER)
        val tGross = (tAvg * idleMult).coerceIn(
            TripRepository.AVG_SANE_KWH_PER_100KM.start,
            TripRepository.AVG_SANE_KWH_PER_100KM.endInclusive,
        )
        val conf = minOf(MAX_SEASONAL_CONFIDENCE, matched.size / SEASONAL_CONFIDENCE_DIVISOR)
        val blended = (1.0 - conf) * recentGross + conf * tGross
        return blended.takeIf { it in TripRepository.AVG_SANE_KWH_PER_100KM } ?: fallback
    }

    private fun isCapacityCalibratingTrip(trip: TripEntity): Boolean {
        val km = trip.distanceKm ?: return false
        val kwh = trip.kwhConsumed ?: return false
        val s0 = trip.socStart ?: return false
        val s1 = trip.socEnd ?: return false
        if (!km.isFinite() || km < MIN_CAPACITY_TRIP_KM) return false
        if (!kwh.isFinite() || kwh <= 0.0 || kwh > TripEnergySanity.MAX_KWH_PER_TRIP) return false
        if (s0 - s1 < MIN_CAPACITY_SOC_DELTA) return false
        return trip.energySource == TripEnergySource.ENERGYDATA ||
            trip.energySource == TripEnergySource.BMS_COUNTER
    }

    private fun isValidRecentRow(trip: TripEntity): Boolean {
        val kwh = trip.kwhConsumed ?: return false
        val km = trip.distanceKm ?: return false
        if (!kwh.isFinite() || kwh !in 0.0..TripEnergySanity.MAX_KWH_PER_TRIP) return false
        if (!km.isFinite() || km < 0.0) return false
        if (km >= MIN_DRIVING_KM && (kwh / km * 100.0) !in TripRepository.AVG_SANE_KWH_PER_100KM) return false
        return true
    }

    private fun computeRecentWindow(tripsChronological: List<TripEntity>): RecentWindow {
        var eSum = 0.0
        var kmSum = 0.0
        var driveKwh = 0.0
        var idleKwh = 0.0
        for (trip in tripsChronological.asReversed()) {
            if (isValidRecentRow(trip)) {
                val kwh = trip.kwhConsumed!!
                val km = trip.distanceKm!!
                eSum += kwh
                kmSum += km
                if (km > 0.0) driveKwh += kwh else idleKwh += kwh
                if (kmSum >= RECENT_WINDOW_KM) break
            }
        }
        return RecentWindow(eSum, kmSum, driveKwh, idleKwh)
    }

    private fun isSaneDrivingTrip(trip: TripEntity): Boolean {
        val km = trip.distanceKm ?: return false
        val kwh = trip.kwhConsumed ?: return false
        if (!km.isFinite() || km < MIN_DRIVING_KM) return false
        if (!kwh.isFinite() || kwh <= 0.0) return false
        return (kwh / km * 100.0) in TripRepository.AVG_SANE_KWH_PER_100KM
    }

    private fun drivingAverage(trips: List<TripEntity>): Double? {
        val sane = trips.filter(::isSaneDrivingTrip)
        val kmSum = sane.sumOf { it.distanceKm!! }
        if (kmSum <= 0.0) return null
        val kwhSum = sane.sumOf { it.kwhConsumed!! }
        return (kwhSum / kmSum * 100.0).takeIf { it in TripRepository.AVG_SANE_KWH_PER_100KM }
    }
}
