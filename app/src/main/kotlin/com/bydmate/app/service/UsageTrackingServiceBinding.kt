package com.bydmate.app.service

import com.bydmate.app.diagnostics.expandedSession
import com.bydmate.app.diagnostics.submitLifecycle
import com.bydmate.app.diagnostics.DiagnosticOutcome
import com.bydmate.app.diagnostics.recordUsageTracking
import com.bydmate.app.diagnostics.DiagnosticLogCapture
import android.content.Context
import android.os.SystemClock
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.repository.AdaptiveUsageRepository
import com.bydmate.app.data.repository.UsageLiveBridge
import com.bydmate.app.data.repository.UsageProfileRepository
import com.bydmate.app.data.trips.TripRecorder
import com.bydmate.app.data.usage.UsageTrackingCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One service run, fed exclusively by its existing samples collector. */
class UsageTrackingServiceBinding(
    private val recorder: TripRecorder,
    private val coordinator: UsageTrackingCoordinator,
    private val publication: UsageLiveBridge.ServiceRun?,
    private val reportFailure: (Exception) -> Unit,
    private val diagnosticCapture: DiagnosticLogCapture? = null,
) {
    constructor(recorder: TripRecorder, coordinator: UsageTrackingCoordinator, reportFailure: (Exception) -> Unit) :
        this(recorder, coordinator, null, reportFailure)
    companion object { fun enabled(kind: VehicleKind) = kind == VehicleKind.HYBRID }
    private val mutex = Mutex()
    private var started = false
    private var driveSession: Long? = null
    private var wasOn = false

    private suspend fun protect(block: suspend () -> Unit) {
        val session = diagnosticCapture?.expandedSession()
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            diagnosticCapture?.submitLifecycle(session, "dependency", DiagnosticOutcome.FAILURE, "usage_tracking")
            reportFailure(e)
        }
    }
    private suspend fun start() {
        if (!started) protect {
            publication?.start()
            coordinator.startRun()
            started = true
        }
    }
    suspend fun coldStart(kind: VehicleKind) = mutex.withLock {
        if (enabled(kind)) start()
        if (enabled(kind)) {
            diagnosticCapture.recordUsageTracking("cold_start_reconcile") {
                recorder.reconcileColdStart(if (started) coordinator.priorHooks() else null)
            }
        } else {
            recorder.reconcileColdStart(if (started) coordinator.priorHooks() else null)
        }
    }
    suspend fun consume(kind: VehicleKind, sample: TimedSnapshot, sessionStart: Long?, endedSession: Long?) = mutex.withLock {
        if (enabled(kind)) start()
        val active = started && enabled(kind)
        if (active && driveSession == null) driveSession = sessionStart ?: endedSession
        val session = driveSession
        val freshForRun = active && coordinator.isAfterRunStart(sample)
        val source = recorder.consume(sample.data, if (freshForRun && session != null) coordinator.hooks(session, sample) else null)
        if (freshForRun) {
            protect {
                coordinator.sample(sample, session, source == TripRecorder.Source.PASSIVE,
                    passiveIgnitionOn = recorder.hybridIgnitionOn, freshOnEvidence = recorder.hybridFreshOnEvidence)
                if (wasOn && !recorder.hybridIgnitionOn && session != null) {
                    val end = if (source == TripRecorder.Source.NATIVE) recorder.hybridLastNativeEndMs ?: recorder.hybridLastOnMs else recorder.hybridLastOnMs
                    if (end != null) {
                        coordinator.closePassive()
                        coordinator.closeDrive(session, end)
                    }
                    driveSession = null
                }
                wasOn = recorder.hybridIgnitionOn
            }
        }
    }
    suspend fun disconnect() = mutex.withLock { if (started) protect { coordinator.disconnect() } }
    fun stopPublishing() { publication?.close() }

    suspend fun stop() {
        stopPublishing()
        mutex.withLock { if (started) protect { coordinator.stopRun(); started = false } }
    }
}

class UsageTrackingServiceBindingFactory(
    private val context: Context,
    private val db: AppDatabase,
    private val profiles: UsageProfileRepository,
    private val recorder: TripRecorder,
    private val bridge: UsageLiveBridge,
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val wall: () -> Long = System::currentTimeMillis,
    private val diagnosticCapture: DiagnosticLogCapture? = null,
    private val rates: com.bydmate.app.data.repository.RealRangeRatesStore? = null,
) {
    fun create(scope: CoroutineScope, reportFailure: (Exception) -> Unit): UsageTrackingServiceBinding {
        val publication = bridge.newServiceRun()
        val repository = AdaptiveUsageRepository(db, profiles, { AdaptiveUsageRepository.installationId(context) },
            elapsed, wall, scope, onLive = publication::publish, diagnosticCapture = diagnosticCapture,
            rates = rates, onRange = publication::publishRange)
        return UsageTrackingServiceBinding(recorder, UsageTrackingCoordinator(repository, elapsed, diagnosticCapture),
            publication, reportFailure, diagnosticCapture)
    }
}
