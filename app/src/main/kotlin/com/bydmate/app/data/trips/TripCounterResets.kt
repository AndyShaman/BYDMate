package com.bydmate.app.data.trips

import android.util.Log
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.service.TrackingService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/** Single owner of the TRIP 1 / TRIP 2 reset anchors, shared by the dashboard (manual
 *  long-press reset) and the tracking service (auto-reset after charging), so a reset
 *  from either side reaches the counters on screen. */
@Singleton
class TripCounterResets internal constructor(
    private val settings: SettingsRepository,
    private val tripDao: TripDao? = null,
    private val openTripStartTs: () -> Long? = { null },
    private val openLeg: () -> TripRecorder.LiveLeg? = { null },
) {
    @Inject constructor(
        settings: SettingsRepository,
        tripDao: TripDao,
        tripRecorder: TripRecorder,
    ) : this(settings, tripDao, openLeg = { tripRecorder.currentLeg() })
    private val trip1 = MutableStateFlow<TripResetState?>(null)
    private val trip2 = MutableStateFlow<TripResetState?>(null)

    // A manual and an automatic reset of the same counter must not interleave between
    // the settings write and the flow update.
    private val mutex = Mutex()

    private fun flow(n: Int): MutableStateFlow<TripResetState?> {
        require(n in 1..2) { "trip counter must be 1 or 2, was $n" }
        return if (n == 1) trip1 else trip2
    }

    fun state(n: Int): StateFlow<TripResetState?> = flow(n).asStateFlow()

    /** Seeds the anchors from settings; a counter already loaded or reset is left alone. */
    suspend fun load() = mutex.withLock {
        for (n in 1..2) {
            if (flow(n).value == null) {
                val stored = settings.getTripResetState(n)
                flow(n).compareAndSet(null, stored)
            }
        }
    }

    /** Instant reset, no confirmation (approved design). Captures the live
     *  session's current progress as the correction so the counter restarts from ~zero
     *  immediately even mid-drive. When coverage is degraded the live partials are not a
     *  valid pre-reset measurement: store zero corrections and mark the straddling row for
     *  whole-row exclusion instead (counting restarts from the next trip). */
    suspend fun reset(n: Int, now: Long = System.currentTimeMillis()) = mutex.withLock {
        val sessionStart = TrackingService.sessionStartedAt.value
        val continuous = TrackingService.liveWholeSession.value && sessionStart != null
        val landed = if (sessionStart != null) tripDao?.getLandedSessionTotals(sessionStart) else null
        val hasPriorLandedLeg = landed != null && (landed.km > 0.0 || landed.ms > 0L)
        val leg = if (hasPriorLandedLeg) activeOpenLeg(sessionStart, now) else null
        val openStart = if (hasPriorLandedLeg) activeOpenStart(sessionStart, now, leg) else null
        val (corrKwh, unrecordedLandedKwh) = computeCorrKwh(continuous, landed?.kwh ?: 0.0, leg)
        val state = TripResetState(
            resetTs = now,
            corrKm = if (continuous) {
                ((TrackingService.tripDistanceKm.value ?: 0.0) - (landed?.km ?: 0.0)).coerceAtLeast(0.0)
            } else {
                0.0
            },
            corrKwh = corrKwh,
            corrMs = computeCorrMs(sessionStart, now, landed?.ms ?: 0L, openStart),
            excludeStraddling = !continuous,
            unrecordedLandedKwh = unrecordedLandedKwh,
        )
        settings.setTripResetState(n, state)
        flow(n).value = state
    }

    private fun computeCorrKwh(
        continuous: Boolean,
        landedKwh: Double,
        leg: TripRecorder.LiveLeg?,
    ): Pair<Double, Double> {
        if (!continuous) return 0.0 to 0.0
        val liveKwh = TrackingService.tripKwhConsumed.value ?: 0.0
        val curTotalElec = TrackingService.lastData.value?.totalElecConsumption
        val legDeltaKwh = if (leg?.startTotalElec != null && curTotalElec != null && curTotalElec >= leg.startTotalElec) {
            curTotalElec - leg.startTotalElec
        } else {
            null
        }
        return if (legDeltaKwh != null) {
            legDeltaKwh to (liveKwh - landedKwh - legDeltaKwh).coerceAtLeast(0.0)
        } else {
            (liveKwh - landedKwh).coerceAtLeast(0.0) to 0.0
        }
    }

    private fun activeOpenLeg(sessionStart: Long?, now: Long): TripRecorder.LiveLeg? =
        if (sessionStart != null) openLeg()?.takeIf { it.startTs in sessionStart..now } else null

    private fun activeOpenStart(sessionStart: Long?, now: Long, leg: TripRecorder.LiveLeg?): Long? {
        if (sessionStart == null) return null
        return leg?.startTs ?: openTripStartTs()?.takeIf { it in sessionStart..now }
    }

    private fun computeCorrMs(sessionStart: Long?, now: Long, landedMs: Long, openStart: Long?): Long {
        if (sessionStart == null) return 0L
        return if (openStart != null) {
            (now - openStart).coerceAtLeast(0L)
        } else {
            ((now - sessionStart) - landedMs).coerceAtLeast(0L)
        }
    }

    /** Reset that keeps the whole current ignition session. A charge recorded at service
     *  start or by the tick retry happened while the car was asleep or parked, and the gun
     *  blocks driving, so everything in the current session, including a Room row that
     *  started before the anchor, is post-charge and must count whole: zero corrections,
     *  no straddling exclusion. */
    suspend fun resetWholeSession(n: Int, now: Long = System.currentTimeMillis()) = mutex.withLock {
        val state = TripResetState(
            resetTs = now,
            corrKm = 0.0,
            corrKwh = 0.0,
            corrMs = 0L,
            excludeStraddling = false,
            unrecordedLandedKwh = 0.0,
        )
        settings.setTripResetState(n, state)
        flow(n).value = state
    }

    /** Applies each counter's auto-reset mode to a just-recorded [charge] (#235).
     *  [wholeSession] = the charge was found by catch-up (service start or tick retry);
     *  false = live gun-disconnect edge, where the session may have started before the
     *  charge (manual-reset semantics).
     *  [sessionKmBeforeCharge] = how far the live session had driven when the charge began,
     *  null when unknown. A catch-up charge is whole-session only while that is under
     *  [DROVE_BEFORE_CHARGE_KM]: a car that drove to the charger and stayed on (its gun fid
     *  silent, so no gun edge) has the drive in the same session, and that drive is not
     *  post-charge. */
    suspend fun applyAfterCharge(charge: ChargeEntity, wholeSession: Boolean, sessionKmBeforeCharge: Double?) {
        val now = System.currentTimeMillis()
        val droveBefore = (sessionKmBeforeCharge ?: 0.0) >= DROVE_BEFORE_CHARGE_KM
        val whole = wholeSession && !droveBefore
        val origin = when {
            !wholeSession -> "gun_edge"
            droveBefore -> "catchup_mid_session"
            else -> "catchup"
        }
        for (n in 1..2) {
            val mode = settings.getTripAutoResetMode(n)
            val decision = mode.shouldReset(charge)
            Log.i(TAG, "TripAutoReset: trip$n mode=${mode.key} charge#${charge.id} type=${charge.type} " +
                "soc=${charge.socStart}->${charge.socEnd} origin=$origin " +
                "km_before_charge=${sessionKmBeforeCharge ?: "?"} -> ${if (decision) "reset" else "skip"}")
            if (decision) {
                if (whole) resetWholeSession(n, now) else reset(n, now)
            }
        }
    }

    private companion object {
        const val TAG = "TripCounterResets"

        /** Same margin the charge detector uses for "the odometer moved": two reads of one
         *  place can differ by rounding. */
        const val DROVE_BEFORE_CHARGE_KM = 1.0
    }
}
