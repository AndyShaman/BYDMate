package com.bydmate.app.data.repository

import com.bydmate.app.diagnostics.DiagnosticSummary
import com.bydmate.app.diagnostics.submitSummary
import com.bydmate.app.diagnostics.DiagnosticLogCapture
import com.bydmate.app.diagnostics.recordUsageTracking
import android.content.Context
import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.*
import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.usage.*
import com.bydmate.app.domain.usage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.UUID

/** Per-leg ownership and measurements are retained together for later reset cuts. */
data class UsageLiveLeg(val checkpoint: UsageCheckpointEntity, val snapshot: UsageSnapshot)
data class UsageLiveMetrics(
    val drive: UsageSnapshot,
    val currentLeg: UsageSnapshot?,
    val legs: List<UsageLiveLeg>,
    val activeLegId: String? = currentLeg?.legId,
    val observation: UsageObservationFrame? = null,
    val completedAtMs: Long? = null,
    val completedLegId: String? = null,
)

/** Diagnostic output only; numeric predictions remain behind the hardware gate. */
data class UsageCandidateDiagnostic(val reason: WithholdingReason?, val evidence: RangeEvidence?, val latestCompletedWindowAgeMs: Long?)
data class AdaptiveUsageState(
    val diagnostics: UsageDiagnostics? = null,
    val current: UsageCurrentReading? = null,
    val condition: AutoConditions? = null,
    val profile: UsageProfile? = null,
    val installationMismatch: Boolean = false,
    val electric: UsageCandidateDiagnostic? = null,
    val petrol: UsageCandidateDiagnostic? = null,
    val live: UsageLiveMetrics? = null,
    val checkpointWriteRejected: Boolean = false,
)

/** Call boundaries and samples in producer order. No car reader is owned here. */
class AdaptiveUsageRepository(
    private val db: AppDatabase,
    private val profiles: UsageProfileRepository,
    private val installation: () -> String,
    private val elapsed: () -> Long,
    private val wall: () -> Long,
    private val scope: CoroutineScope,
    private val tick: suspend () -> Unit = { delay(1000) },
    private val delayExpiry: suspend (Long) -> Unit = { delay(it) },
    private val onLive: (UsageLiveMetrics?) -> Unit = {},
    private val diagnosticCapture: DiagnosticLogCapture? = null,
    private val rates: RealRangeRatesStore? = null,
    private val onRange: (RealRange?) -> Unit = {},
) {
    companion object {
        private const val PREFS = "adaptive_usage_installation"
        fun installationId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return synchronized(AdaptiveUsageRepository::class.java) {
                prefs.getString("id", null) ?: UUID.randomUUID().toString().also { check(prefs.edit().putString("id", it).commit()) }
            }
        }
    }
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(AdaptiveUsageState())
    val state: StateFlow<AdaptiveUsageState> = mutable.asStateFlow()
    private var lifecycle: UsageDriveLifecycle? = null
    private var collector: UsageObservationCollector? = null
    private var profile: UsageProfile? = null
    private var install = ""
    private var run = ""
    private var runDiagnostics: UsageDiagnostics? = null
    private val samplingDiagnostics = diagnosticCapture?.let { UsageSamplingDiagnostics(it, elapsed, wall) }
    private var watermark = 0L
    private var checkpointWriteRejected = false
    private var checkpoint: UsageCheckpointEntity? = null
    private var writer: UsageCheckpointWriter? = null
    private val liveLegs = linkedMapOf<String, UsageLiveLeg>()
    private var lastDriveObservation: UsageObservationFrame? = null
    private fun setCheckpoint(value: UsageCheckpointEntity) {
        if (liveLegs.values.firstOrNull()?.checkpoint?.driveId != value.driveId) {
            liveLegs.clear()
            lastDriveObservation = null
        }
        checkpoint = value
        writer = UsageCheckpointWriter(value)
    }
    private fun remember(value: UsageCheckpointEntity, snapshot: UsageSnapshot) {
        liveLegs[value.legId] = UsageLiveLeg(value, snapshot)
    }
    private fun rememberMetadata(value: UsageCheckpointEntity) {
        liveLegs[value.legId]?.let { leg ->
            val snapshot = leg.snapshot
            liveLegs[value.legId] = UsageLiveLeg(value, snapshot.copy(
                fuel = snapshot.fuel.copy(hasUnknown = snapshot.fuel.hasUnknown || value.fuelMissingInterval),
                electricity = snapshot.electricity.copy(hasUnknown = snapshot.electricity.hasUnknown || value.electricMissingInterval),
                engineDistance = snapshot.engineDistance.copy(hasUnknown = snapshot.engineDistance.hasUnknown || value.engineDistanceProvenance != "CONTINUOUS"),
                distanceHasUnknown = snapshot.distanceHasUnknown || value.distanceMissingInterval,
                durationHasUnknown = snapshot.durationHasUnknown || value.durationMissingInterval))
        }
    }
    private fun liveMetrics(): UsageLiveMetrics? {
        val legs = liveLegs.values.toList()
        if (legs.isEmpty()) return null
        val drive = legs.map { it.snapshot }.reduce { a, b ->
            b.copy(distanceKm = a.distanceKm + b.distanceKm, durationMs = a.durationMs + b.durationMs,
                fuel = a.fuel + b.fuel, electricity = a.electricity + b.electricity,
                engineDistance = a.engineDistance + b.engineDistance,
                distanceKnown = a.distanceKnown || b.distanceKnown, distanceHasUnknown = a.distanceHasUnknown || b.distanceHasUnknown,
                durationKnown = a.durationKnown || b.durationKnown, durationHasUnknown = a.durationHasUnknown || b.durationHasUnknown,
                legId = null, generation = null)
        }.copy(legId = null, generation = null)
        val active = checkpoint
        val reading = collector?.currentReading
        val point = lastDriveObservation?.takeIf {
            active != null && reading?.elapsedMs == it.monotonicMs && reading.wallMs == it.wallMs
        }
        val completed = lastCompletedDrive?.takeIf { it.driveId == drive.driveId }
        return UsageLiveMetrics(drive, active?.let { liveLegs[it.legId]?.snapshot }, legs, active?.legId, point,
            completed?.observedEndMs, completed?.legId)
    }
    private var lastClosed: UsageCheckpointEntity? = null
    private var lastClosedNative: UsageLegIdentity? = null
    private var lastAbandonedNative: UsageLegIdentity? = null
    private var lastClosedPassive: UsageLegIdentity? = null
    private data class CompletedDrive(val driveId: String, val legId: String, val closingEdgeMs: Long, val observedEndMs: Long?)
    private var lastCompletedDrive: CompletedDrive? = null
    private data class PendingGap(val driveId: String, val profileId: String, val start: Long, val reason: String = "DISCONNECT")
    private var pendingGap: PendingGap? = null
    private var passiveMissingStart = false
    private var lastPassiveElapsed: Long? = null
    private var lastPrune = 0L
    private var historyReadAt: Long? = null
    private var history = emptyList<DrivingUsageWindow>()
    private var observer: Job? = null
    private var timer: Job? = null
    private var expiry: Job? = null
    private val pending = UsagePersistenceQueue<suspend () -> Unit>(256)
    private var lastCheckpointWrite = 0L
    private var electricSession = AdaptiveRangeSession(AdaptiveRangeEstimator(wall), elapsed)
    private var petrolSession = AdaptiveRangeSession(AdaptiveRangeEstimator(wall), elapsed)
    private var ratesObserver: Job? = null
    private var cachedRates: RealRangeRates? = null
    private var realInputs: RealRangeInputs? = null
    private var lastPersistedRounded: Int? = null
    private var lastPersistElapsed: Long? = null
    /** The newest live range not yet persisted as last known, with its wall time. */
    private var unsavedLive: Pair<RealRange, Long>? = null

    private suspend fun loadCachedRates() {
        cachedRates = try { rates?.get() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        lastPersistedRounded = cachedRates?.takeIf { it.profileId == profile?.id }?.lastKnown
            ?.let { RealRangeCalculator.roundCombined(it.electric.km + it.petrol.km) }
    }
    private fun observeRates(activeRun: String): Job? = rates?.let { store ->
        scope.launch {
            store.observe().collect { value ->
                mutex.withLock {
                    if (run != activeRun || lifecycle == null) return@withLock
                    cachedRates = value
                    publish()
                }
            }
        }
    }
    suspend fun startRun() = mutex.withLock {
        check(lifecycle == null)
        try {
            liveLegs.clear()
            checkpoint = null
            writer = null
            lastDriveObservation = null
            checkpointWriteRejected = false
            install = installation(); run = UUID.randomUUID().toString(); watermark = elapsed(); lastCheckpointWrite = watermark; lastPassiveElapsed = null; passiveMissingStart = false; lastClosed = null; lastClosedNative = null; lastAbandonedNative = null; lastClosedPassive = null; lastCompletedDrive = null; pendingGap = null
            runDiagnostics = UsageDiagnostics(run).also { samplingDiagnostics?.begin(it) }
            profile = profiles.get(); lifecycle = UsageDriveLifecycle(install)
            collector = UsageObservationCollector(watermark, run, profile?.id ?: "")
            realInputs = null; unsavedLive = null; lastPersistElapsed = null
            loadCachedRates()
            prune(); publish()
            val activeRun = run
            ratesObserver = observeRates(activeRun)
            observer = scope.launch {
                profiles.observe().collect {
                    mutex.withLock {
                        if (run != activeRun || lifecycle == null) return@withLock
                        refreshProfile()
                        publish()
                    }
                }
            }
            timer = scope.launch {
                while (isActive) {
                    tick()
                    mutex.withLock {
                        if (run != activeRun || lifecycle == null) return@withLock
                        expireReading()
                        if (elapsed() - lastCheckpointWrite >= 30_000L) runCatching { flush() }
                        if (wall() - lastPrune >= 86_400_000L) runCatching { prune() }
                        publish()
                    }
                }
            }
        } catch (failure: Throwable) {
            observer?.cancel(); timer?.cancel(); expiry?.cancel(); ratesObserver?.cancel()
            observer = null; timer = null; expiry = null; ratesObserver = null
            lifecycle = null; collector = null; checkpoint = null
            onLive(null)
            throw failure
        }
    }
    suspend fun stopRun() {
        observer?.cancelAndJoin(); timer?.cancelAndJoin(); expiry?.cancelAndJoin(); ratesObserver?.cancelAndJoin()
        mutex.withLock {
            runDiagnostics?.let {
                samplingDiagnostics?.begin(it)
                samplingDiagnostics?.report(it, force = true)
            }
            flush()
            collector?.disconnect()
            checkpoint = null
            writer = null
            publish()
            onLive(null)
            persistUnsavedLive()
            observer = null; timer = null; expiry = null; ratesObserver = null; lifecycle = null; collector = null
        }
    }
    private fun resetSessions() { electricSession = AdaptiveRangeSession(AdaptiveRangeEstimator(wall), elapsed); petrolSession = AdaptiveRangeSession(AdaptiveRangeEstimator(wall), elapsed); historyReadAt = null }
    private suspend fun refreshProfile() {
        val latest = profiles.get()
        if (latest != profile) {
            expiry?.cancel(); expiry = null
            profile = latest
            collector = UsageObservationCollector(elapsed(), run, latest?.id ?: "")
            resetSessions()
        }
    }
    private fun scheduleExpiry(reading: UsageCurrentReading) {
        expiry?.cancel()
        val deadline = reading.elapsedMs + UsagePolicy.MAX_SAMPLE_AGE_MS + 1
        val activeRun = run
        expiry = scope.launch {
            delayExpiry((deadline - elapsed()).coerceAtLeast(0))
            mutex.withLock {
                if (run != activeRun || lifecycle == null) return@withLock
                expireReading()
                publish()
            }
        }
    }
    private suspend fun prune() { com.bydmate.app.data.usage.UsageExpiry(db).expire(wall()); db.drivingUsageWindowDao().retain(wall() - UsagePolicy.MAX_HISTORY_AGE_DAYS * 86_400_000L); lastPrune = wall() }
    private suspend fun noteRejected(value: UsageCheckpointEntity) {
        val current = db.usageCheckpointDao().get(value.driveId, value.legId)
        val retired = current == null || !current.status.equals("ACTIVE", ignoreCase = true)
        val superseded = current != null && value.frameWriterId != null &&
            value.frameWriterId == current.frameWriterId && value.frameRevision < current.frameRevision &&
            value.generation <= current.generation
        if (!retired && !superseded) checkpointWriteRejected = true
    }
    private suspend fun saveObservation(value: UsageCheckpointEntity) {
        if (!db.usageCheckpointDao().updateObservation(value)) noteRejected(value)
    }
    private suspend fun flush() {
        pending.drain { it() }
    }
    private fun expireReading() {
        val c = collector ?: return
        if (samplingDiagnostics != null) samplingDiagnostics.begin(checkNotNull(runDiagnostics))
        val update = c.clock(elapsed(), wall())
        if ("EXPIRED" in update.rejections) {
            val old = checkNotNull(runDiagnostics)
            runDiagnostics = old.copy(rejectionCounts = old.rejectionCounts + ("EXPIRED" to ((old.rejectionCounts["EXPIRED"] ?: 0) + 1)))
            checkpoint?.let { cp ->
                val counts = JSONObject(safeRejectionCounts(cp.rejectionCountsJson))
                counts.put("EXPIRED", counts.optInt("EXPIRED", 0) + 1)
                val updated = cp.copy(rejectionCountsJson = counts.toString(), lastRejectionReason = "EXPIRED")
                checkpoint = updated; pending.observation(updated.legId) { saveObservation(updated) }
            }
        }
        if (c.currentReading == null) clearPoint()
    }
    private suspend fun enqueue(op: suspend () -> Unit) { pending.event(op); flush() }
    private fun compatible() = profile?.let { it.confirmed && it.installationId == install } == true
    private fun currentCollector() = checkNotNull(collector) { "startRun required" }
    suspend fun priorNativeIdentity(nativeOpenStartMs: Long): UsageLegIdentity? = mutex.withLock {
        flush()
        db.usageCheckpointDao().findForInstallationAndStart(install, nativeOpenStartMs).singleOrNull()?.let {
            UsageLegIdentity(it.driveId, it.legId, nativeOpenStartMs, true)
        }
    }
    suspend fun openNative(sessionStartMs: Long, nativeOpenStartMs: Long, resumed: Boolean = false): UsageLegIdentity = mutex.withLock {
        flush(); refreshProfile()
        checkNotNull(lifecycle).currentLeg?.takeIf { it.nativeOpenStartMs == nativeOpenStartMs && it.driveId == lifecycle!!.driveId(sessionStartMs) }?.let { return@withLock it }
        val candidates = db.usageCheckpointDao().findNativeOpenForInstallationAndStart(install, nativeOpenStartMs)
        val matches = candidates.takeIf { it.size == 1 }.orEmpty().map {
            UsageRecoveryCheckpoint(it.installationId, it.startTs, UsageLegIdentity(it.driveId, it.legId, it.startTs, false))
        }
        val id = checkNotNull(lifecycle).openNative(sessionStartMs, nativeOpenStartMs, matches, resumed)
        lastAbandonedNative = null
        lastCompletedDrive = null
        lastClosedPassive = null
        val previous = if (id.recovered) db.usageCheckpointDao().get(id.driveId, id.legId) else null
        setCheckpoint(previous?.copy(generation = previous.generation + 1, observationRunId = run, fuelMissingInterval = true, electricMissingInterval = true)
            ?: newCheckpoint(id, nativeOpenStartMs, resumed))
        val cp = checkpoint!!
        if (id.recovered) {
            db.usageCheckpointDao().forDrive(install, id.driveId).forEach { saved ->
                saved.toLiveSnapshot()?.let { remember(saved, it) }
            }
        }
        if (resumed && pendingGap == null && compatible()) {
            pendingGap = PendingGap(id.driveId, profile!!.id, previous?.lastWallTs ?: nativeOpenStartMs, "RESTART")
        }
        enqueue { if (id.recovered) db.usageCheckpointDao().updateObservation(cp) else db.usageCheckpointDao().insertOpen(cp); lastCheckpointWrite = elapsed() }
        publish(); id
    }
    private fun newCheckpoint(id: UsageLegIdentity, start: Long, missing: Boolean) = UsageCheckpointEntity(
        driveId = id.driveId, legId = id.legId, installationId = install, generation = 0, profileId = profile?.id, startTs = start,
        odometerStartProvenance = "MISSING", odometerEndProvenance = "MISSING", status = "ACTIVE",
        recordingSource = if (id.nativeOpenStartMs != null) "native" else "passive",
        fuelOwnership = "UNKNOWN", electricOwnership = "UNKNOWN", engineDistanceProvenance = "MISSING",
        fuelMissingInterval = missing, electricMissingInterval = missing, observationRunId = run)
    suspend fun sample(snapshot: TimedSnapshot, sessionStartMs: Long? = null, passive: Boolean = false, passiveEndWallMs: Long? = null, passiveIgnitionOn: Boolean? = null, freshOnEvidence: Boolean = true) = mutex.withLock {
        val diagnosticsSession = samplingDiagnostics?.begin(checkNotNull(runDiagnostics))
        pending.requireSpace(2)
        try { refreshProfile() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* retain last known profile until reads recover */ }
        val life = checkNotNull(lifecycle)
        val timestamp = snapshot.measuredAtElapsedMs
        if (passive && (timestamp < watermark || elapsed() - timestamp !in 0..UsagePolicy.MAX_SAMPLE_AGE_MS)) return@withLock
        // Before the leg check, so a parked car with no open leg still gets a real range.
        snapshot.data.let { d ->
            realInputs = RealRangeInputs(d.soc, d.fuelPercent,
                d.exteriorTemp?.toDouble()?.takeIf { it in RealRangePolicy.OUTSIDE_MIN_C..RealRangePolicy.OUTSIDE_MAX_C },
                d.evRangeKm, d.fuelRangeKm, snapshot.measuredAtElapsedMs)
        }
        if (passive && sessionStartMs != null && (lastPassiveElapsed == null || timestamp > lastPassiveElapsed!!) && (snapshot.measuredAtWallMs != null || life.currentLeg == null)) {
            lastPassiveElapsed = timestamp
            val change = life.observePassive(sessionStartMs, snapshot.data, snapshot.measuredAtElapsedMs, passiveIgnitionOn)
            change.opened?.let { passiveMissingStart = snapshot.measuredAtWallMs == null; lastCompletedDrive = null; lastClosedPassive = null }
            if (change.closed != null) {
                val cp = checkpoint
                if (cp != null) {
                    val end = passiveEndWallMs ?: cp.lastWallTs
                    if (end != null) closeLeg(end)
                    else {
                        val abandoned = cp.copy(status = "ABANDONED")
                        checkpoint = null
                        writer = null
                        rememberMetadata(abandoned)
                        enqueue { db.usageCheckpointDao().closeObservation(abandoned) }
                    }
                }
                publish()
                diagnosticCapture?.submitSummary(diagnosticsSession,
                    DiagnosticSummary("hybrid.summary", "tracking", "success", "passive_close"))
            }
        }
        val leg = life.currentLeg ?: return@withLock
        val c = currentCollector(); val before = c.diagnostics; val update = c.accept(snapshot, elapsed(), wall(), leg)
        if (update.fresh) c.currentReading?.let(::scheduleExpiry) else if (c.currentReading == null) { expiry?.cancel(); expiry = null }
        val diag = c.diagnostics
        val changes = diag.rejectionCounts.mapValues { (key, count) -> count - (before.rejectionCounts[key] ?: 0) }.filterValues { it > 0 }
        val runBefore = checkNotNull(runDiagnostics)
        fun merge(old: Map<String, Int>) = old + changes.mapValues { (key, count) -> (old[key] ?: 0) + count }
        runDiagnostics = runBefore.copy(freshRpmCount = runBefore.freshRpmCount + diag.freshRpmCount - before.freshRpmCount,
            freshFuelCount = runBefore.freshFuelCount + diag.freshFuelCount - before.freshFuelCount,
            freshSocCount = runBefore.freshSocCount + diag.freshSocCount - before.freshSocCount,
            freshHevCount = runBefore.freshHevCount + diag.freshHevCount - before.freshHevCount,
            samplingGapCount = runBefore.samplingGapCount + diag.samplingGapCount - before.samplingGapCount, rejectionCounts = merge(runBefore.rejectionCounts))
        var openedNow = false
        if (checkpoint == null && leg.nativeOpenStartMs == null && snapshot.measuredAtWallMs != null) {
            openedNow = true
            setCheckpoint(newCheckpoint(leg, snapshot.measuredAtWallMs, passiveMissingStart))
            val opened = checkpoint!!
            pending.event { db.usageCheckpointDao().insertOpen(opened); lastCheckpointWrite = elapsed() }
            try {
                diagnosticCapture.recordUsageTracking("drive_open", diagnosticsSession) { flush() }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { }
            passiveMissingStart = false
        }
        val cp = checkpoint ?: run { publish(); return@withLock }
        val oldRejections = safeRejectionCounts(cp.rejectionCountsJson)
        checkpoint = cp.copy(lastProducerMs = c.currentReading?.elapsedMs, lastWallTs = c.currentReading?.wallMs ?: cp.lastWallTs,
            fuelMissingInterval = cp.fuelMissingInterval || (update.fresh && snapshot.measuredAtWallMs == null),
            electricMissingInterval = cp.electricMissingInterval || (update.fresh && snapshot.measuredAtWallMs == null),
            distanceMissingInterval = cp.distanceMissingInterval || (update.fresh && snapshot.measuredAtWallMs == null),
            durationMissingInterval = cp.durationMissingInterval || (update.fresh && snapshot.measuredAtWallMs == null),
            engineDistanceProvenance = if (update.fresh && snapshot.measuredAtWallMs == null) "INFERRED" else cp.engineDistanceProvenance,
            freshRpmCount = cp.freshRpmCount + diag.freshRpmCount - before.freshRpmCount,
            freshFuelCount = cp.freshFuelCount + diag.freshFuelCount - before.freshFuelCount,
            freshSocCount = cp.freshSocCount + diag.freshSocCount - before.freshSocCount,
            freshHevCount = cp.freshHevCount + diag.freshHevCount - before.freshHevCount,
            samplingGapCount = cp.samplingGapCount + diag.samplingGapCount - before.samplingGapCount,
            rejectionCountsJson = JSONObject(merge(oldRejections)).toString(), lastRejectionReason = update.rejections.lastOrNull() ?: cp.lastRejectionReason, observationRunId = run)
        if (update.fresh && snapshot.measuredAtWallMs != null && freshOnEvidence) {
            val currentWriter = checkNotNull(writer)
            currentWriter.updateTemplate(checkpoint!!)
            val d = snapshot.data
            val frame = UsageObservationFrame(run, snapshot.measuredAtElapsedMs, snapshot.measuredAtWallMs,
                d.mileage, d.fuelTotalL, d.totalElecConsumption, d.mileageHevKm?.toDouble())
            val result = currentWriter.observe(frame)
            lastDriveObservation = frame
            checkpoint = result.checkpoint
            remember(result.checkpoint, result.snapshot)
        } else if (update.fresh && (snapshot.measuredAtWallMs == null || !freshOnEvidence)) {
            // A frame without a wall timestamp cannot establish a continuous interval.
            checkpoint = checkNotNull(writer).markDiscontinuity(checkpoint!!)
            rememberMetadata(checkpoint!!)
        }
        val updatedCp = checkpoint!!
        val rows = if (compatible()) update.windows.map { it.toEntity(run) } else emptyList()
        val observedProfile = profile
        val gap = if (update.fresh && snapshot.measuredAtWallMs != null) finishGap(leg.driveId, snapshot.measuredAtWallMs) else null
        val write: suspend () -> Unit = { db.withTransaction {
            val activeProfile = profiles.get()
            if (activeProfile == observedProfile && activeProfile?.confirmed == true && activeProfile.installationId == install) {
                rows.forEach { db.drivingUsageWindowDao().insert(it) }
            }
            if (gap != null) db.usageCoverageGapDao().insert(gap)
            saveObservation(updatedCp)
        }; lastCheckpointWrite = elapsed() }
        if (rows.isNotEmpty() || gap != null) pending.event(write) else pending.observation(updatedCp.legId, write)
        if (openedNow || rows.isNotEmpty() || gap != null || elapsed() - lastCheckpointWrite >= 30_000L) {
            try { flush() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* retry without replaying the sample */ }
        }
        try { publish() } catch (e: CancellationException) { throw e } catch (_: Exception) { /* retain coherent live data until reads recover */ }
    }
    /** Close only the passive leg on a recorder mode change; the drive remains open. */
    suspend fun closePassive(): UsageLegIdentity? = mutex.withLock {
        if (lifecycle?.currentLeg?.nativeOpenStartMs != null || lifecycle?.currentLeg == null) return@withLock lastClosedPassive
        flush()
        val id = checkNotNull(lifecycle).closePassive() ?: return@withLock lastClosedPassive
        lastClosedPassive = id
        val cp = checkpoint
        checkpoint = cp?.let { checkNotNull(writer).markDiscontinuity(it.copy(fuelMissingInterval = true, electricMissingInterval = true)) }
        val gap = cp?.lastWallTs?.let { start -> profile?.takeIf { compatible() }?.let { PendingGap(id.driveId, it.id, start, "MODE_CHANGE") } }
        if (pendingGap == null) pendingGap = gap
        diagnosticCapture.recordUsageTracking("passive_close") {
            cp?.lastWallTs?.let { closeLeg(it, finishPendingGap = false) }
            publish()
        }
        id
    }
    suspend fun closeNative(nativeOpenStartMs: Long, endWallMs: Long, modeChange: Boolean = false): UsageLegIdentity? = mutex.withLock {
        flush(); val id = checkNotNull(lifecycle).closeNative(nativeOpenStartMs) ?: return@withLock lastClosedNative?.takeIf { it.nativeOpenStartMs == nativeOpenStartMs && lastClosed?.endTs == endWallMs }
        lastClosedNative = id
        if (modeChange) {
            checkpoint = checkpoint?.let { checkNotNull(writer).markDiscontinuity(it.copy(fuelMissingInterval = true, electricMissingInterval = true)) }
            if (pendingGap == null && compatible()) pendingGap = PendingGap(id.driveId, profile!!.id, endWallMs, "MODE_CHANGE")
        }
        closeLeg(endWallMs, finishPendingGap = !modeChange); publish(); id
    }
    /** Retire an unfinalized native leg whose physical end edge is unknown. */
    suspend fun abandonNative(nativeOpenStartMs: Long): UsageLegIdentity? = mutex.withLock {
        flush()
        lastAbandonedNative?.takeIf { it.nativeOpenStartMs == nativeOpenStartMs }?.let { return@withLock it }
        val life = checkNotNull(lifecycle)
        val activeId = life.closeNative(nativeOpenStartMs)
        val cp = if (activeId != null) checkpoint else db.usageCheckpointDao()
            .findNativeOpenForInstallationAndStart(install, nativeOpenStartMs).singleOrNull()
        if (cp == null) return@withLock null
        val id = activeId ?: UsageLegIdentity(cp.driveId, cp.legId, nativeOpenStartMs, true, true)
        val abandoned = (if (activeId != null) checkNotNull(writer) else UsageCheckpointWriter(cp)).markDiscontinuity(
            cp.copy(status = "ABANDONED", endTs = null, fuelMissingInterval = true, electricMissingInterval = true))
        if (pendingGap == null && compatible()) pendingGap = PendingGap(id.driveId, profile!!.id, cp.lastWallTs ?: cp.startTs, "MODE_CHANGE")
        if (activeId != null) { checkpoint = null; writer = null }; rememberMetadata(abandoned)
        lastClosed = abandoned
        lastAbandonedNative = id
        enqueue { db.usageCheckpointDao().closeObservation(abandoned) }
        publish()
        id
    }
    private suspend fun closeLeg(endWallMs: Long, finishPendingGap: Boolean = true) {
        val cp = checkpoint ?: return
        val closed = cp.copy(endTs = endWallMs, status = "CLOSED")
        val gap = if (finishPendingGap) finishGap(cp.driveId, endWallMs) else null
        checkpoint = null; writer = null; rememberMetadata(closed); lastClosed = closed
        enqueue { db.withTransaction { db.usageCheckpointDao().closeObservation(closed); UsageRoomReconciler(db).reconcileCheckpoint(closed.driveId, closed.legId, install); com.bydmate.app.data.usage.retryConfirmedGapsForLeg(db, closed, install); if (gap != null) db.usageCoverageGapDao().insert(gap) } }
    }
    suspend fun hasTrackedDrive(sessionStartMs: Long): Boolean = mutex.withLock {
        flush()
        val drive = checkNotNull(lifecycle).driveId(sessionStartMs)
        (checkpoint ?: lastClosed)?.driveId == drive
    }
    suspend fun closeDrive(sessionStartMs: Long, endWallMs: Long) = mutex.withLock {
        flush(); refreshProfile()
        val drive = checkNotNull(lifecycle).driveId(sessionStartMs)
        if (lastCompletedDrive?.let { it.driveId == drive && it.closingEdgeMs == endWallMs } == true) return@withLock
        val cp = checkNotNull((checkpoint ?: lastClosed)?.takeIf { it.driveId == drive }) { "Drive has no matching checkpoint" }
        val finalCheckpoint = if (checkpoint == null) cp else cp.copy(endTs = endWallMs, status = "CLOSED")
        val pid = profile?.takeIf { compatible() }?.id
        val gap = finishGap(drive, endWallMs)
        lifecycle?.currentLeg?.takeIf { it.driveId == drive }?.let { leg ->
            if (leg.nativeOpenStartMs != null) lifecycle?.closeNative(leg.nativeOpenStartMs) else lifecycle?.closePassive()
        }
        checkpoint = null; writer = null; rememberMetadata(finalCheckpoint); lastClosed = null; lastClosedNative = null; lastClosedPassive = null
        val observedEnd = lastDriveObservation?.takeIf { frame ->
            val snapshot = liveLegs[finalCheckpoint.legId]?.snapshot
            snapshot?.monotonicTimeMs == frame.monotonicMs && snapshot.wallTimeMs == frame.wallMs &&
                snapshot.observationRunId == frame.observationRunId
        }?.wallMs
        lastCompletedDrive = CompletedDrive(drive, finalCheckpoint.legId, endWallMs, observedEnd)
        enqueue { db.withTransaction { if (!db.usageCheckpointDao().closeObservation(finalCheckpoint)) noteRejected(finalCheckpoint); UsageRoomReconciler(db).reconcileCheckpoint(finalCheckpoint.driveId, finalCheckpoint.legId, install); com.bydmate.app.data.usage.retryConfirmedGapsForLeg(db, finalCheckpoint, install); pid?.let { completeDrive(it, drive) }; if (gap != null) db.usageCoverageGapDao().insert(gap) } }
        publish()
    }
    /** Marks the drive's windows completed and learns the real-range rates from them. */
    private suspend fun completeDrive(pid: String, drive: String) {
        db.drivingUsageWindowDao().markDriveCompleted(pid, drive)
        rates?.let { learnFromCompletedDrive(db, it, pid, drive) }
    }
    private fun finishGap(driveId: String, end: Long): UsageCoverageGapEntity? {
        val start = pendingGap?.takeIf { it.driveId == driveId && end >= it.start } ?: return null
        pendingGap = null
        return UsageCoverageGapEntity(UUID.randomUUID().toString(), start.profileId, driveId, start.start, end, 7, start.reason)
    }
    private fun clearPoint() {
        val live = mutable.value.live?.copy(observation = null)
        mutable.value = mutable.value.copy(diagnostics = runDiagnostics, current = null,
            condition = null, electric = null, petrol = null, live = live)
        onLive(live)
    }
    suspend fun disconnect() = mutex.withLock {
        expiry?.cancel(); expiry = null; currentCollector().disconnect(); resetSessions()
        clearPoint()
        checkpoint?.let { cp ->
            if (pendingGap == null && compatible() && cp.lastWallTs != null) pendingGap = PendingGap(cp.driveId, profile!!.id, cp.lastWallTs)
            val updated = cp.copy(fuelMissingInterval = true, electricMissingInterval = true,
                distanceMissingInterval = true, durationMissingInterval = true, engineDistanceProvenance = "INFERRED")
            val revised = checkNotNull(writer).markDiscontinuity(updated)
            checkpoint = revised; rememberMetadata(revised); enqueue { saveObservation(revised) }
        }
        publish()
    }
    suspend fun retry() = mutex.withLock { flush(); publish() }
    private suspend fun publish() {
        val c = collector; val p = profile; val reading = c?.currentReading
        val live = if (checkpointWriteRejected) null else liveMetrics()
        mutable.value = mutable.value.copy(diagnostics = runDiagnostics, current = reading, condition = c?.currentCondition,
            live = live, checkpointWriteRejected = checkpointWriteRejected)
        onLive(live)
        val conditions = when (p?.conditions) {
            UsageConditions.LOW -> ExplicitScenario.LOW.conditions()
            UsageConditions.MIXED -> ExplicitScenario.MIXED.conditions()
            UsageConditions.HIGH -> ExplicitScenario.HIGH.conditions()
            else -> c?.currentCondition?.conditions
        }
        var e: UsageCandidateDiagnostic? = null; var f: UsageCandidateDiagnostic? = null
        if (p != null && !p.confirmed && p.installationId == install) {
            e = UsageCandidateDiagnostic(WithholdingReason.MISSING_CONFIGURATION, null, null)
            f = e
        } else if (p != null && compatible() && conditions != null) {
            val now = elapsed()
            if (historyReadAt == null || now < historyReadAt!! || now - historyReadAt!! >= UsagePolicy.EVALUATION_INTERVAL_MS) {
                history = db.drivingUsageWindowDao().all().mapNotNull { it.toWindow() }; historyReadAt = now
            }
            val windows = history
            val age = reading?.let { elapsed() - it.elapsedMs } ?: -1
            val drive = lifecycle?.currentLeg?.driveId
            fun latestAge(source: UsageSource): Long? = windows.asSequence()
                .filter { it.profileId == p.id && it.source == source && it.driveCompleted && it.driveId != drive && it.endWallMs <= wall() }
                .maxOfOrNull { it.endWallMs }?.let { wall() - it }
            val er = electricSession.estimate(UsageSource.ELECTRIC, windows, conditions, drive, null, reading?.soc, p.batteryReservePercent.takeIf { p.confirmed }, readingAgeMs = age, basisKey = p.revision.toString(), profileId = p.id)
            val fr = petrolSession.estimate(UsageSource.PETROL, windows, conditions, drive, null, reading?.fuelPercent, p.petrolReservePercent.takeIf { p.confirmed }, p.usableTankLiters, age, p.gaugeEligibility == FuelGaugeEligibility.APPROXIMATE, p.revision.toString(), p.id)
            e = UsageCandidateDiagnostic(er.reason, er.evidence, latestAge(UsageSource.ELECTRIC)); f = UsageCandidateDiagnostic(fr.reason, fr.evidence, latestAge(UsageSource.PETROL))
        }
        mutable.value = AdaptiveUsageState(runDiagnostics, reading, c?.currentCondition, p, p != null && p.installationId != install, e, f, live, checkpointWriteRejected)
        publishRange()
    }
    /** Cached rates only when they belong to the active, confirmed profile of this installation. */
    private fun activeRates(): RealRangeRates? = cachedRates?.takeIf { it.profileId == profile?.id && compatible() }
    private fun RealRange.toLastKnown(atWallMs: Long): LastKnownRange {
        val e = checkNotNull(electric); val p = checkNotNull(petrol)
        return LastKnownRange(LastKnownPart(e.km, e.lowKm, e.highKm, e.rough), LastKnownPart(p.km, p.lowKm, p.highKm, p.rough), atWallMs)
    }
    /** A failed range compute or write must never break sampling. */
    private suspend fun publishRange() {
        try {
            val p = profile
            val setup = RangeSetup(p?.batteryReservePercent ?: RealRangePolicy.DEFAULT_ENGINE_START_PERCENT,
                p?.usableTankLiters ?: RealRangePolicy.DEFAULT_TANK_LITRES,
                p?.petrolReservePercent ?: RealRangePolicy.DEFAULT_PETROL_RESERVE_PERCENT)
            val active = activeRates()
            val basis = active ?: RealRangeRates.initial(p?.id ?: "",
                RealRangeEstimates(RealRangePolicy.DEFAULT_FULL_BATTERY_KM, RealRangePolicy.DEFAULT_FULL_TANK_KM),
                setup.engineStartPercent, setup.tankLitres, setup.petrolReservePercent, wall())
            val now = elapsed()
            val result = RealRangeCalculator.compute(basis, setup, realInputs, now)
            onRange(result)
            val store = rates ?: return
            if (active == null || result.status != RealRangeStatus.LIVE) return
            persistRange(store, active, result, now)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { /* keep sampling; the next publish retries */ }
    }
    /** Stores the live range as last known (at most once a minute, on change) and new car full-range readings. */
    private suspend fun persistRange(store: RealRangeRatesStore, active: RealRangeRates, result: RealRange, now: Long) {
        val atWall = wall()
        unsavedLive = result to atWall
        val rounded = RealRangeCalculator.roundCombined(checkNotNull(result.combinedKm))
        val writeLastKnown = rounded != lastPersistedRounded &&
            lastPersistElapsed.let { it == null || now - it >= 60_000L }
        val (evFull, fuelFull) = newCarFull(active)
        if (!writeLastKnown && evFull == null && fuelFull == null) return
        var written: RealRangeRates? = null
        store.update { r ->
            r?.takeIf { it.profileId == active.profileId }?.let { row ->
                row.withRangeUpdates(if (writeLastKnown) result.toLastKnown(atWall) else null, evFull, fuelFull)
            }.also { written = it } ?: r
        }
        written?.let { cachedRates = it }
        if (writeLastKnown) { lastPersistedRounded = rounded; lastPersistElapsed = now; unsavedLive = null }
    }
    /** Car full-range readings worth storing: battery at 100 %, and a higher fuel range near a full tank. */
    private fun newCarFull(active: RealRangeRates): Pair<Int?, Int?> {
        val inputs = realInputs ?: return null to null
        val evFull = inputs.takeIf { it.soc == 100 }?.carEvKm?.takeIf { it != active.carFull.evFullKm }
        val fuelFull = inputs.takeIf { (it.fuelPercent ?: 0) >= RealRangePolicy.CAR_FUEL_FULL_MIN_PERCENT }?.carFuelKm
            ?.takeIf { km -> active.carFull.fuelFullKm.let { it == null || km > it } }
        return evFull to fuelFull
    }
    /** Service stop: keep the newest live range so the next start shows it as last known. */
    private suspend fun persistUnsavedLive() {
        try {
            val (range, atWall) = unsavedLive ?: return
            val store = rates ?: return
            val active = activeRates() ?: return
            store.update { r -> r?.takeIf { it.profileId == active.profileId }?.copy(lastKnown = range.toLastKnown(atWall)) ?: r }
            unsavedLive = null
        } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }
}

private fun RealRangeRates.withRangeUpdates(lastKnown: LastKnownRange?, evFull: Int?, fuelFull: Int?): RealRangeRates {
    var next = this
    if (lastKnown != null) next = next.copy(lastKnown = lastKnown)
    if (evFull != null) next = next.copy(carFull = next.carFull.copy(evFullKm = evFull))
    if (fuelFull != null && next.carFull.fuelFullKm.let { it == null || fuelFull > it }) {
        next = next.copy(carFull = next.carFull.copy(fuelFullKm = fuelFull))
    }
    return next
}

private fun safeRejectionCounts(raw: String): Map<String, Int> {
    val json = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    val allowed = WindowRejection.entries.map { it.name }.toSet() + setOf("PRE_RUN", "NON_INCREASING", "EXPIRED")
    return allowed.mapNotNull { key -> json.optInt(key, 0).takeIf { it > 0 }?.let { key to it } }.toMap()
}

private fun DrivingUsageWindow.toEntity(run: String) = DrivingUsageWindowEntity(
    id = id, profileId = profileId, driveId = driveId, source = source.name, startTs = startWallMs, endTs = endWallMs,
    startMonotonicMs = startMonotonicMs, endMonotonicMs = endMonotonicMs, observationRunId = run,
    distanceKm = distanceKm, observedMs = observedMs, lowKm = speed.low * distanceKm, mediumKm = speed.medium * distanceKm, highKm = speed.high * distanceKm,
    stationaryMs = (stationaryFraction * observedMs).toLong(), movingMs = movingMs, meanMovingSpeedKmh = meanMovingSpeedKmh,
    temperatureSumCMs = temperatureSumCMs, temperatureMs = temperatureMs, socStart = socStart, socEnd = socEnd, minSoc = minSoc, maxSoc = maxSoc,
    fuelLiters = fuelLitres, electricKwh = electricKwh, energyProvenance = energyProvenance.name,
    qualityFlags = qualityFlags.fold(0L) { n, f -> n or (1L shl f.ordinal) }, policyVersion = policyVersion)
private fun DrivingUsageWindowEntity.toWindow(): DrivingUsageWindow? {
    val s = runCatching { UsageSource.valueOf(source.uppercase()) }.getOrNull() ?: return null
    val provenance = runCatching { ReadingProvenance.valueOf(energyProvenance.uppercase()) }.getOrNull() ?: return null
    if (distanceKm <= 0 || observedMs <= 0 || socStart == null || socEnd == null || minSoc == null || maxSoc == null || fuelLiters == null || startMonotonicMs == null || endMonotonicMs == null || observationRunId == null) return null
    return DrivingUsageWindow(id, driveId, s, startTs, endTs, distanceKm, observedMs,
        SpeedVector(lowKm / distanceKm, mediumKm / distanceKm, highKm / distanceKm), stationaryMs.toDouble() / observedMs,
        if (temperatureMs > 0 && temperatureSumCMs != null && temperatureMs.toDouble() / observedMs >= UsagePolicy.MIN_TEMPERATURE_COVERAGE) temperatureSumCMs / temperatureMs else null,
        socStart, socEnd, fuelLiters, minSoc, maxSoc, movingMs, electricKwh, provenance, policyVersion,
        temperatureSumCMs ?: 0.0, temperatureMs, startMonotonicMs, endMonotonicMs, profileId,
        WindowRejection.entries.filter { qualityFlags and (1L shl it.ordinal) != 0L }.toSet(), meanMovingSpeedKmh, driveCompleted)
}

/** Reconstruct only persisted subtotals. No counter edge is inferred across runs. */
private fun UsageCheckpointEntity.toLiveSnapshot(): UsageSnapshot? {
    val wall = lastWallTs ?: return null
    val monotonic = lastProducerMs ?: return null
    fun metric(amount: Double?, km: Double?, ms: Long?, missing: Boolean, matched: Double?) =
        MetricCoverage(amount ?: 0.0, if (matched != null) km ?: 0.0 else 0.0, ms ?: 0,
            missing || (amount != null && matched == null), amountKnown = amount != null, distanceMatchedAmount = matched)
    return UsageSnapshot(wall, monotonic, distanceKnownSubtotal ?: 0.0, observedDurationMs ?: 0,
        metric(fuelKnownSubtotal, fuelCoveredKm, fuelCoveredMs, fuelMissingInterval, fuelDistanceMatchedAmount),
        metric(electricKnownSubtotal, electricCoveredKm, electricCoveredMs, electricMissingInterval, electricDistanceMatchedAmount),
        metric(engineDistanceAmount, engineDistanceCoveredKm, engineDistanceCoveredMs, engineDistanceProvenance != "CONTINUOUS", engineDistanceMatchedAmount),
        distanceKnownSubtotal != null, distanceMissingInterval, observedDurationMs != null, durationMissingInterval,
        driveId, legId, observationRunId, generation)
}

/** Teach the real-range rates from one closed drive. The learned-window id guard makes a retried transaction harmless. */
internal suspend fun learnFromCompletedDrive(db: AppDatabase, rates: RealRangeRatesStore, profileId: String, driveId: String) {
    val dao = db.drivingUsageWindowDao()
    val windows = dao.completedForDrive(profileId, driveId).mapNotNull { it.toWindow() }
    val ids = dao.allIds().toSet()
    rates.update { r -> r?.takeIf { it.profileId == profileId }?.let { RealRangeLearner.learnWindows(it, windows, ids) } ?: r }
}
