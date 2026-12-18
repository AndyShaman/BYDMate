package com.bydmate.app.domain.battery

import kotlin.math.abs

/**
 * Passes a 12 V reading on only once two valid readings in a row agree within [MAX_STEP_V], and
 * then the higher of the two: a single dip (a relay, a cranking load) never becomes the day's
 * minimum. An invalid reading clears the pending one.
 */
class V12NoiseFilter {

    companion object {
        const val MIN_VALID_V = 9.0
        const val MAX_VALID_V = 15.5
        const val MAX_STEP_V = 1.0
    }

    private var pending: Double? = null

    fun accept(volts: Double?): Double? {
        if (volts == null || volts !in MIN_VALID_V..MAX_VALID_V) {
            pending = null
            return null
        }
        val previous = pending
        pending = volts
        if (previous == null || abs(volts - previous) > MAX_STEP_V) return null
        return maxOf(previous, volts)
    }
}

/** The lowest confirmed 12 V of one day; [dayKey] is `yyyy-MM-dd`. */
data class DailyV12Point(val dayKey: String, val minV: Double)

/** [lowDays] of the newest [windowDays] days fell below the healthy 12 V level. */
data class V12TrendAlert(val lowDays: Int, val windowDays: Int, val latestMinV: Double)

object DailyBatteryRules {

    /** The resting 12 V of a healthy battery; the DC-DC keeps 13.9 V while the car is on. */
    const val V12_HEALTHY_V = 12.5
    const val SOH_MIN = 50.0
    const val SOH_MAX = 100.0

    /** The day's minimum: a 13.9 V DC-DC reading later in the day never lifts it. */
    fun mergeDailyMin12v(existing: Double?, candidate: Double?): Double? = when {
        existing == null -> candidate
        candidate == null -> existing
        else -> minOf(existing, candidate)
    }

    /** SoH exactly as the BMS reports it, or null when the value is not plausible. */
    fun validBmsSoh(soh: Double?): Double? = soh?.takeIf { it in SOH_MIN..SOH_MAX }

    /**
     * An early warning on a weakening 12 V battery: at least [minLowDays] of the newest
     * [windowDays] days had a minimum below [V12_HEALTHY_V]. One point per day (its lowest).
     */
    fun detectV12LowTrend(points: List<DailyV12Point>, windowDays: Int = 5, minLowDays: Int = 3): V12TrendAlert? {
        val days = points
            .groupBy { it.dayKey }
            .map { (day, list) -> DailyV12Point(day, list.minOf { it.minV }) }
            .sortedByDescending { it.dayKey }
            .take(windowDays)
        val latest = days.firstOrNull() ?: return null
        val lowDays = days.count { it.minV < V12_HEALTHY_V }
        if (lowDays < minLowDays) return null
        return V12TrendAlert(lowDays = lowDays, windowDays = days.size, latestMinV = latest.minV)
    }
}
