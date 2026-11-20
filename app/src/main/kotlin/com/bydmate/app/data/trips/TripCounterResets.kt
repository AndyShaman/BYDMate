package com.bydmate.app.data.trips

import com.bydmate.app.diagnostics.DiagnosticSummary
import com.bydmate.app.diagnostics.beginAppAction
import com.bydmate.app.diagnostics.expandedSession
import com.bydmate.app.diagnostics.submitSummary
import com.bydmate.app.diagnostics.AppDiagnosticAction
import com.bydmate.app.diagnostics.DiagnosticLogCapture
import com.bydmate.app.diagnostics.DiagnosticOutcome
import com.bydmate.app.diagnostics.record
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import android.util.Log
import com.bydmate.app.data.local.entity.ChargeEntity
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.repository.HybridUsageRepository
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.usage.UsageMetric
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
class TripCounterResets @Inject constructor(
    private val settings: SettingsRepository,
    private val usage: HybridUsageRepository? = null,
    private val diagnosticCapture: DiagnosticLogCapture? = null,
) {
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

    /** Called by the existing dashboard reset action. */
    suspend fun reset(n: Int, now: Long = System.currentTimeMillis()) = resetManual(n, now, wholeSession = false)

    suspend fun resetWholeSession(n: Int, now: Long = System.currentTimeMillis()) = resetManual(n, now, wholeSession = true)

    private suspend fun resetManual(n: Int, now: Long, wholeSession: Boolean) {
        val state = flow(n)
        val target = if (n == 1) "trip_1" else "trip_2"
        val session = diagnosticCapture?.expandedSession()
        val occurrence = diagnosticCapture?.beginAppAction(AppDiagnosticAction.RESET_MANUAL, target, session)
        mutex.withLock {
            val next = occurrence.record {
                resetLocked(mapOf(n to settings.getTripResetState(n)), now, ResetScope(wholeSession), session)
            }
            state.value = next.getValue(n)
        }
    }

    /** Both service paths call this after saving the completed charge. */
    suspend fun applyAfterCharge(charge: ChargeEntity, wholeSession: Boolean, now: Long = System.currentTimeMillis()) {
        val session = diagnosticCapture?.currentSession()
        mutex.withLock {
            if (charge.status != "COMPLETED" || charge.id <= 0) return@withLock
            val end = charge.endTs ?: charge.startTs
            if (end < charge.startTs) return@withLock
            val id = charge.id.toString()
            val eligible = mutableMapOf<Int, TripResetState>()
            for (n in 1..2) {
                if (!settings.getTripAutoResetMode(n).shouldReset(charge)) continue
                val previous = settings.getTripResetState(n)
                if (previous.lastChargeId == id || end <= maxOf(previous.resetTs, previous.lastChargeEndMs ?: 0L)) continue
                eligible[n] = previous.copy(lastChargeId = id, lastChargeEndMs = end)
            }
            if (eligible.isEmpty()) return@withLock
            val occurrences = eligible.keys.mapNotNull { n ->
                diagnosticCapture?.beginAppAction(AppDiagnosticAction.RESET_AUTOMATIC,
                    if (n == 1) "trip_1" else "trip_2", session)
            }
            var outcome = DiagnosticOutcome.FAILURE
            val next = try {
                val scope = ResetScope(
                    wholeSession,
                    catchUpEnd = end.takeIf { wholeSession },
                    useCurrentDrive = wholeSession && charge.startTs == end &&
                        charge.detectionSource?.startsWith("autoservice_") == true,
                )
                resetLocked(eligible, now, scope, session).also { outcome = DiagnosticOutcome.SUCCESS }
            } catch (error: CancellationException) {
                outcome = DiagnosticOutcome.CANCELLED
                throw error
            } finally {
                if (occurrences.isNotEmpty()) withContext(NonCancellable) {
                    occurrences.forEach { it.append(outcome) }
                }
            }
            next.forEach { (n, anchor) -> flow(n).value = anchor }
            Log.i(TAG, "TripAutoReset: charge#${charge.id}, counters=${eligible.keys}, wholeSession=$wholeSession")
        }
    }

    private data class ResetScope(
        val wholeSession: Boolean,
        val catchUpEnd: Long? = null,
        val useCurrentDrive: Boolean = false,
    )

    private suspend fun resetLocked(
        previous: Map<Int, TripResetState>,
        now: Long,
        scope: ResetScope,
        diagnosticsSession: DiagnosticLogCapture.Session?,
    ): Map<Int, TripResetState> {
        val hybrid = usage?.takeIf { settings.getString(SettingsRepository.KEY_VEHICLE_KIND, "") == VehicleKind.HYBRID.name }
        suspend fun persist(anchor: TripResetState): Map<Int, TripResetState> =
            previous.mapValues { (_, state) ->
                anchor.copy(lastChargeId = state.lastChargeId, lastChargeEndMs = state.lastChargeEndMs)
            }.also { states ->
                if (states.size == 1) {
                    val (n, anchor) = states.entries.single()
                    settings.setTripResetState(n, anchor)
                } else settings.setTripResetStates(states)
            }

        val result = runCatching {
            when {
                hybrid != null && !scope.wholeSession -> hybrid.withResetCut(now) { cut ->
                    val anchor = HybridTripReset.fromCut(cut)
                    val distance = anchor?.metrics?.get(UsageMetric.DISTANCE)?.subtotal
                    val electric = anchor?.metrics?.get(UsageMetric.ELECTRICITY)?.subtotal
                    val duration = anchor?.metrics?.get(UsageMetric.DURATION)?.subtotal
                    persist(TripResetState(now, distance?.amount ?: 0.0, electric?.amount ?: 0.0,
                        duration?.amount?.toLong() ?: 0L, excludeStraddling = anchor == null, hybridCut = anchor))
                }
                scope.wholeSession -> {
                    // The autoservice row can be stamped at discovery, after the post-charge drive started.
                    val drive = if (scope.useCurrentDrive) hybrid?.snapshot()?.currentDrive else null
                    val driveId = drive?.takeIf { it.completedAtMs == null && it.currentLegId != null }?.driveId
                    persist(TripResetState(now, 0.0, 0.0, 0L,
                        usageResetTs = scope.catchUpEnd.takeIf { hybrid != null }, usageWholeDriveId = driveId))
                }
                else -> {
                    val started = TrackingService.sessionStartedAt.value
                    val continuous = TrackingService.liveWholeSession.value && started != null
                    persist(TripResetState(
                        resetTs = now,
                        corrKm = if (continuous) TrackingService.tripDistanceKm.value ?: 0.0 else 0.0,
                        corrKwh = if (continuous) TrackingService.tripKwhConsumed.value ?: 0.0 else 0.0,
                        corrMs = started?.let { now - it } ?: 0L,
                        excludeStraddling = !continuous,
                    ))
                }
            }
        }.getOrElse { error ->
            if (hybrid != null && error is Exception) {
                diagnosticCapture?.submitSummary(diagnosticsSession,
                    DiagnosticSummary("hybrid.summary", "reset", DiagnosticOutcome.from(error).wire, "reset_failed"))
            }
            throw error
        }
        if (hybrid != null) {
            val category = when {
                scope.wholeSession -> "whole_session"
                result.values.first().hybridCut != null -> "cut_pinned"
                else -> "cut_unavailable"
            }
            val outcome = if (category == "cut_unavailable") "skipped" else "success"
            diagnosticCapture?.submitSummary(diagnosticsSession, DiagnosticSummary("hybrid.summary", "reset", outcome, category))
        }
        return result
    }

    private companion object {
        const val TAG = "TripCounterResets"
    }
}
