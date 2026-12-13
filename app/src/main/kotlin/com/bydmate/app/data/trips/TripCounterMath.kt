package com.bydmate.app.data.trips

import com.bydmate.app.data.local.dao.TripCounterStats

/** One resettable trip counter's persisted anchor: the reset moment plus the live
 *  session's progress captured at that moment, so a mid-drive reset starts from ~zero
 *  immediately instead of waiting for the trip to land in Room. */
data class TripResetState(
    val resetTs: Long,
    val corrKm: Double,
    val corrKwh: Double,
    val corrMs: Long,
    /** Captured when a reset happens while live coverage is degraded (liveWholeSession=false
     *  or no session); the straddling row's km/kWh are then subtracted whole because the
     *  pre-reset partial is unmeasurable; counting effectively restarts from the next trip. */
    val excludeStraddling: Boolean = false,
    /** Pre-reset energy of landed session legs whose Room rows carried null kWh (already inside
     *  the session-cumulative live kWh counter, but absent from landedSessionKwh). */
    val unrecordedLandedKwh: Double = 0.0,
)

/** Aggregated values behind one TRIP button and its popup. */
data class TripCounterUi(
    val km: Double,
    val kwh: Double,
    val drivingKwh: Double,
    val idleKwh: Double,
    val cost: Double,
    val tripCount: Int,
    val drivingMs: Long,
    val resetTs: Long,
    val avgTempC: Double? = null,
    val consumptionKm: Double = km,
    val consumptionKwh: Double = kwh,
) {
    val avgConsumptionPer100: Double?
        get() = if (consumptionKm > 0.0 && consumptionKwh > 0.0) {
            consumptionKwh / consumptionKm * 100.0
        } else {
            null
        }
}

object TripCounterMath {

    /** Room stats cover trips whose END lands after the reset, so the trip a reset
     *  happened inside is included whole. The pre-reset correction is subtracted via
     *  two separate paths:
     *
     *  Live path (odometer-based): live km/kWh are counted only when [liveWholeSession]
     *  is true (continuous coverage). A process restart where the session baselines could
     *  not be recovered sets this flag to false; the counter then shows Room-only values
     *  until the next landed row, avoiding any unknown-window inflation. Time (corrMs)
     *  is always subtracted when the session straddles the reset -- the clock is
     *  continuous across restarts, unlike odometer deltas.
     *
     *  Live = not-yet-landed remainder: after the straddling correction, the
     *  landed-session buckets (rows already written to Room for the current session)
     *  are subtracted from the live value, clamped >= 0. This prevents double-counting
     *  when TripRecorder closes a trip at DRIVE->ACC while the live session is still active.
     *
     *  Room path (landed trips): the correction is subtracted only up to the amount
     *  the straddling trip actually contributed (straddlingKm/Kwh/Ms caps). If the
     *  straddling trip never lands (dead energydata, no rows), no Room subtraction
     *  is made -- the correction cannot bite into later trips. Live kWh includes the
     *  running session's standing drain (BMS lifetime counter), so it is attributed
     *  to the driving bucket. */
    /** Mean outside temperature of a drive from its start/end readings, or whichever end is known. */
    fun tripExteriorAvg(start: Int?, end: Int?): Double? = when {
        start != null && end != null -> (start + end) / 2.0
        start != null -> start.toDouble()
        end != null -> end.toDouble()
        else -> null
    }

    /** Minimum unlanded live distance (km) before the live trip's temperature joins the counter mean. */
    private const val MIN_LIVE_TEMP_KM = 0.1 - 1e-6

    /** Mean outside temperature across a counter's recorded trips plus an unlanded live trip. */
    private fun counterAvgTemp(
        stats: TripCounterStats,
        excludeStraddling: Boolean,
        kmLive: Double,
        liveAvgTempC: Double?,
    ): Double? {
        val roomSum = if (excludeStraddling) stats.tempSum - stats.straddlingTempSum else stats.tempSum
        val roomCount = if (excludeStraddling) (stats.tempCount - stats.straddlingTempCount).coerceAtLeast(0) else stats.tempCount
        val includeLive = liveAvgTempC != null && kmLive >= MIN_LIVE_TEMP_KM
        val totalSum = roomSum + if (includeLive) liveAvgTempC!! else 0.0
        val totalCount = roomCount + if (includeLive) 1 else 0
        return if (totalCount > 0) totalSum / totalCount else null
    }

    @Suppress("LongParameterList", "CyclomaticComplexMethod") // pure counter aggregator with live/straddling/temp inputs
    fun compute(
        stats: TripCounterStats,
        reset: TripResetState,
        liveKm: Double?,
        liveKwh: Double?,
        sessionStartedAt: Long?,
        liveWholeSession: Boolean,
        nowMs: Long,
        tariff: Double,
        liveAvgTempC: Double? = null,
    ): TripCounterUi {
        val straddling = sessionStartedAt != null && sessionStartedAt < reset.resetTs
        // Live km/kWh are counted only when the baseline covers the whole session.
        // When false (restored session without baseline), use Room-only values.
        val continuous = liveWholeSession && sessionStartedAt != null
        // Subtract the pre-reset correction from Room only once the straddling row actually
        // landed. When excludeStraddling is set (degraded reset: live partial was unknown),
        // subtract the whole straddling row rather than the captured correction so the row
        // is eliminated in full and does not inflate the counter. Cap at the actual row size
        // in the normal path so a lost straddling row cannot bite into later trips.
        val kmSub = if (reset.excludeStraddling) stats.straddlingKm
                    else minOf(reset.corrKm, stats.straddlingKm)
        val kwhKmSub = if (reset.excludeStraddling) stats.straddlingKwhKm
                       else minOf(reset.corrKm, stats.straddlingKwhKm)
        val kwhSub = if (reset.excludeStraddling) stats.straddlingKwh
                     else minOf(reset.corrKwh, stats.straddlingKwh)
        val msSub = minOf(reset.corrMs, stats.straddlingMs)
        // live = not-yet-landed remainder: subtract landedSession and only the portion of the
        // straddling correction not already deducted on the Room side (avoids double-subtraction
        // when a straddling leg lands mid-session and driving continues).
        fun liveContrib(value: Double?, corr: Double, landed: Double, roomSubtracted: Double): Double =
            if (!continuous) 0.0
            else value?.let {
                val remainingCorr = if (straddling) (corr - roomSubtracted).coerceAtLeast(0.0) else 0.0
                (it - landed - remainingCorr).coerceAtLeast(0.0)
            } ?: 0.0
        val midSessionTimeReset = straddling && (reset.corrMs > 0L || reset.excludeStraddling)
        val liveMsContrib = when {
            sessionStartedAt == null -> 0L
            midSessionTimeReset -> ((nowMs - reset.resetTs) - (stats.landedPostResetMs - msSub).coerceAtLeast(0L))
                .coerceAtLeast(0L)
            else -> ((nowMs - sessionStartedAt) - stats.landedPostResetMs).coerceAtLeast(0L)
        }
        val kmLive = liveContrib(liveKm, reset.corrKm, stats.landedSessionKm, kmSub)
        val effectiveLiveKwh = if (straddling) {
            liveKwh?.let { (it - reset.unrecordedLandedKwh).coerceAtLeast(0.0) }
        } else {
            liveKwh
        }
        val kwhLive = liveContrib(effectiveLiveKwh, reset.corrKwh, stats.landedSessionKwh, kwhSub)
        val kwhKmLive = if (liveKwh != null) kmLive else 0.0
        val knownDistKwhLive = if (liveKm != null) kwhLive else 0.0
        val consumptionKm = (stats.kwhKm - kwhKmSub).coerceAtLeast(0.0) + kwhKmLive
        val consumptionKwh = (stats.knownDistKwh - kwhSub).coerceAtLeast(0.0) + knownDistKwhLive
        return TripCounterUi(
            km = (stats.totalKm - kmSub).coerceAtLeast(0.0) + kmLive,
            kwh = (stats.totalKwh - kwhSub).coerceAtLeast(0.0) + kwhLive,
            drivingKwh = (stats.drivingKwh - kwhSub).coerceAtLeast(0.0) + kwhLive,
            idleKwh = stats.idleKwh,
            cost = (stats.totalCost - kwhSub * tariff).coerceAtLeast(0.0) + kwhLive * tariff,
            tripCount = if (reset.excludeStraddling)
                (stats.tripCount - stats.straddlingTripCount).coerceAtLeast(0)
            else stats.tripCount,
            drivingMs = (stats.drivingMs - msSub).coerceAtLeast(0L) + liveMsContrib,
            resetTs = reset.resetTs,
            avgTempC = counterAvgTemp(stats, reset.excludeStraddling, kmLive, liveAvgTempC),
            consumptionKm = consumptionKm,
            consumptionKwh = consumptionKwh,
        )
    }
}
