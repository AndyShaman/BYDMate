package com.bydmate.app.data.repository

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
    private var watermark = 0L
    private var checkpoint: UsageCheckpointEntity? = null
    private var lastClosed: UsageCheckpointEntity? = null
    private var lastClosedNative: UsageLegIdentity? = null
    private var lastAbandonedNative: UsageLegIdentity? = null
    private var lastClosedPassive: UsageLegIdentity? = null
    private var lastCompletedDrive: Pair<String, Long>? = null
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
    private val pending = mutableListOf<suspend () -> Unit>()
    private var incompleteSample: Triple<TimedSnapshot, Long?, Boolean>? = null
    private var electricSession = AdaptiveRangeSession(AdaptiveRangeEstimator(wall), elapsed)
    private var petrolSession = AdaptiveRangeSession(AdaptiveRangeEstimator(wall), elapsed)

    suspend fun startRun() = mutex.withLock {
        check(lifecycle == null)
        try {
            incompleteSample = null
            install = installation(); run = UUID.randomUUID().toString(); watermark = elapsed(); lastPassiveElapsed = null; passiveMissingStart = false; lastClosed = null; lastClosedNative = null; lastAbandonedNative = null; lastClosedPassive = null; lastCompletedDrive = null; pendingGap = null
            runDiagnostics = UsageDiagnostics(run)
            profile = profiles.get(); lifecycle = UsageDriveLifecycle(install)
            collector = UsageObservationCollector(watermark, run, profile?.id ?: "")
            prune(); publish()
            observer = scope.launch { profiles.observe().collect { mutex.withLock { refreshProfile(); publish() } } }
            timer = scope.launch { while (isActive) { tick(); mutex.withLock { expireReading(); runCatching { flush() }; if (wall() - lastPrune >= 86_400_000L) runCatching { prune() }; publish() } } }
        } catch (failure: Throwable) {
            observer?.cancel(); timer?.cancel(); expiry?.cancel()
            observer = null; timer = null; expiry = null
            lifecycle = null; collector = null; checkpoint = null
            throw failure
        }
    }
    suspend fun stopRun() {
        observer?.cancelAndJoin(); timer?.cancelAndJoin(); expiry?.cancelAndJoin()
        mutex.withLock {
            flush(); collector?.disconnect(); publish(); observer = null; timer = null; expiry = null
            lifecycle = null; collector = null; checkpoint = null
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
        expiry = scope.launch {
            delayExpiry((deadline - elapsed()).coerceAtLeast(0))
            mutex.withLock { expireReading(); runCatching { flush() }; publish() }
        }
    }
    private suspend fun prune() { db.drivingUsageWindowDao().retain(wall() - UsagePolicy.MAX_HISTORY_AGE_DAYS * 86_400_000L); lastPrune = wall() }
    private suspend fun flush() {
        while (pending.isNotEmpty()) { pending.first().invoke(); pending.removeAt(0) }
    }
    private fun expireReading() {
        val c = collector ?: return
        val update = c.clock(elapsed(), wall())
        if ("EXPIRED" in update.rejections) {
            val old = checkNotNull(runDiagnostics)
            runDiagnostics = old.copy(rejectionCounts = old.rejectionCounts + ("EXPIRED" to ((old.rejectionCounts["EXPIRED"] ?: 0) + 1)))
            checkpoint?.let { cp ->
                val counts = JSONObject(safeRejectionCounts(cp.rejectionCountsJson))
                counts.put("EXPIRED", counts.optInt("EXPIRED", 0) + 1)
                val updated = cp.copy(rejectionCountsJson = counts.toString(), lastRejectionReason = "EXPIRED")
                checkpoint = updated; pending.add { db.usageCheckpointDao().upsert(updated) }
            }
        }
        if (c.currentReading == null) mutable.value = mutable.value.copy(diagnostics = runDiagnostics, current = null, condition = null, electric = null, petrol = null)
    }
    private suspend fun enqueue(op: suspend () -> Unit) { pending.add(op); flush() }
    private fun compatible() = profile != null && profile!!.installationId == install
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
        checkpoint = previous?.copy(generation = previous.generation + 1, observationRunId = run, fuelMissingInterval = true, electricMissingInterval = true)
            ?: newCheckpoint(id, nativeOpenStartMs, resumed)
        val cp = checkpoint!!
        if (resumed && pendingGap == null && compatible()) {
            pendingGap = PendingGap(id.driveId, profile!!.id, previous?.lastWallTs ?: nativeOpenStartMs, "RESTART")
        }
        enqueue { db.usageCheckpointDao().upsert(cp) }
        publish(); id
    }
    private fun newCheckpoint(id: UsageLegIdentity, start: Long, missing: Boolean) = UsageCheckpointEntity(
        driveId = id.driveId, legId = id.legId, installationId = install, generation = 0, startTs = start,
        odometerStartProvenance = "MISSING", odometerEndProvenance = "MISSING", status = "ACTIVE",
        recordingSource = if (id.nativeOpenStartMs != null) "native" else "passive",
        fuelOwnership = "UNKNOWN", electricOwnership = "UNKNOWN", engineDistanceProvenance = "MISSING",
        fuelMissingInterval = missing, electricMissingInterval = missing, observationRunId = run)
    suspend fun sample(snapshot: TimedSnapshot, sessionStartMs: Long? = null, passive: Boolean = false, passiveEndWallMs: Long? = null, passiveIgnitionOn: Boolean? = null) = mutex.withLock {
        flush(); refreshProfile()
        val sampleKey = Triple(snapshot, sessionStartMs, passive)
        if (incompleteSample == sampleKey) { incompleteSample = null; publish(); return@withLock }
        incompleteSample = null
        val life = checkNotNull(lifecycle)
        val timestamp = snapshot.measuredAtElapsedMs
        if (passive && (timestamp < watermark || elapsed() - timestamp !in 0..UsagePolicy.MAX_SAMPLE_AGE_MS)) return@withLock
        if (passive && sessionStartMs != null && (lastPassiveElapsed == null || timestamp > lastPassiveElapsed!!) && (snapshot.measuredAtWallMs != null || life.currentLeg == null)) {
            lastPassiveElapsed = timestamp
            val change = life.observePassive(sessionStartMs, snapshot.data, snapshot.measuredAtElapsedMs, passiveIgnitionOn)
            change.opened?.let { passiveMissingStart = snapshot.measuredAtWallMs == null; lastCompletedDrive = null; lastClosedPassive = null }
            change.closed?.let { closeLeg(passiveEndWallMs ?: checkNotNull(snapshot.measuredAtWallMs)) }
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
        if (checkpoint == null && leg.nativeOpenStartMs == null && snapshot.measuredAtWallMs != null) {
            checkpoint = newCheckpoint(leg, snapshot.measuredAtWallMs, passiveMissingStart)
            passiveMissingStart = false
        }
        val cp = checkpoint ?: run { publish(); return@withLock }
        val oldRejections = safeRejectionCounts(cp.rejectionCountsJson)
        checkpoint = cp.copy(lastProducerMs = c.currentReading?.elapsedMs, lastWallTs = c.currentReading?.wallMs ?: cp.lastWallTs,
            fuelMissingInterval = cp.fuelMissingInterval || (update.fresh && snapshot.measuredAtWallMs == null),
            electricMissingInterval = cp.electricMissingInterval || (update.fresh && snapshot.measuredAtWallMs == null),
            freshRpmCount = cp.freshRpmCount + diag.freshRpmCount - before.freshRpmCount,
            freshFuelCount = cp.freshFuelCount + diag.freshFuelCount - before.freshFuelCount,
            freshSocCount = cp.freshSocCount + diag.freshSocCount - before.freshSocCount,
            freshHevCount = cp.freshHevCount + diag.freshHevCount - before.freshHevCount,
            samplingGapCount = cp.samplingGapCount + diag.samplingGapCount - before.samplingGapCount,
            rejectionCountsJson = JSONObject(merge(oldRejections)).toString(), lastRejectionReason = update.rejections.lastOrNull() ?: cp.lastRejectionReason, observationRunId = run)
        val updatedCp = checkpoint!!
        val rows = if (compatible()) update.windows.map { it.toEntity(run) } else emptyList()
        val observedProfile = profile
        val gap = if (update.fresh && snapshot.measuredAtWallMs != null) finishGap(leg.driveId, snapshot.measuredAtWallMs) else null
        incompleteSample = sampleKey
        enqueue { db.withTransaction {
            val activeProfile = profiles.get()
            if (activeProfile?.id == observedProfile?.id && activeProfile?.installationId == install) rows.forEach { db.drivingUsageWindowDao().insert(it) }
            if (gap != null) db.usageCoverageGapDao().insert(gap)
            db.usageCheckpointDao().upsert(updatedCp)
        } }
        incompleteSample = null
        publish()
    }
    /** Close only the passive leg on a recorder mode change; the drive remains open. */
    suspend fun closePassive(): UsageLegIdentity? = mutex.withLock {
        flush()
        val id = checkNotNull(lifecycle).closePassive() ?: return@withLock lastClosedPassive
        lastClosedPassive = id
        val cp = checkpoint
        checkpoint = cp?.copy(fuelMissingInterval = true, electricMissingInterval = true)
        val gap = cp?.lastWallTs?.let { start -> profile?.takeIf { compatible() }?.let { PendingGap(id.driveId, it.id, start, "MODE_CHANGE") } }
        if (pendingGap == null) pendingGap = gap
        cp?.lastWallTs?.let { closeLeg(it, finishPendingGap = false) }
        publish()
        id
    }
    suspend fun closeNative(nativeOpenStartMs: Long, endWallMs: Long, modeChange: Boolean = false): UsageLegIdentity? = mutex.withLock {
        flush(); val id = checkNotNull(lifecycle).closeNative(nativeOpenStartMs) ?: return@withLock lastClosedNative?.takeIf { it.nativeOpenStartMs == nativeOpenStartMs && lastClosed?.endTs == endWallMs }
        lastClosedNative = id
        if (modeChange) {
            checkpoint = checkpoint?.copy(fuelMissingInterval = true, electricMissingInterval = true)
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
        val abandoned = cp.copy(status = "ABANDONED", endTs = null, fuelMissingInterval = true, electricMissingInterval = true)
        if (pendingGap == null && compatible()) pendingGap = PendingGap(id.driveId, profile!!.id, cp.lastWallTs ?: cp.startTs, "MODE_CHANGE")
        if (activeId != null) checkpoint = null
        lastClosed = abandoned
        lastAbandonedNative = id
        enqueue { db.usageCheckpointDao().upsert(abandoned) }
        publish()
        id
    }
    private suspend fun closeLeg(endWallMs: Long, finishPendingGap: Boolean = true) {
        val cp = checkpoint ?: return
        val closed = cp.copy(endTs = endWallMs, status = "CLOSED")
        val gap = if (finishPendingGap) finishGap(cp.driveId, endWallMs) else null
        checkpoint = null; lastClosed = closed
        enqueue { db.withTransaction { db.usageCheckpointDao().upsert(closed); if (gap != null) db.usageCoverageGapDao().insert(gap) } }
    }
    suspend fun hasTrackedDrive(sessionStartMs: Long): Boolean = mutex.withLock {
        flush()
        val drive = checkNotNull(lifecycle).driveId(sessionStartMs)
        (checkpoint ?: lastClosed)?.driveId == drive
    }
    suspend fun closeDrive(sessionStartMs: Long, endWallMs: Long) = mutex.withLock {
        flush(); refreshProfile()
        val drive = checkNotNull(lifecycle).driveId(sessionStartMs)
        if (lastCompletedDrive == (drive to endWallMs)) return@withLock
        val cp = checkNotNull((checkpoint ?: lastClosed)?.takeIf { it.driveId == drive }) { "Drive has no matching checkpoint" }
        val finalCheckpoint = if (checkpoint == null) cp else cp.copy(endTs = endWallMs, status = "CLOSED")
        val pid = profile?.takeIf { compatible() }?.id
        val gap = finishGap(drive, endWallMs)
        lifecycle?.currentLeg?.takeIf { it.driveId == drive }?.let { leg ->
            if (leg.nativeOpenStartMs != null) lifecycle?.closeNative(leg.nativeOpenStartMs) else lifecycle?.closePassive()
        }
        checkpoint = null; lastClosed = null; lastClosedNative = null; lastClosedPassive = null; lastCompletedDrive = drive to endWallMs
        enqueue { db.withTransaction { db.usageCheckpointDao().upsert(finalCheckpoint); if (pid != null) db.drivingUsageWindowDao().markDriveCompleted(pid, drive); if (gap != null) db.usageCoverageGapDao().insert(gap) } }
        publish()
    }
    private fun finishGap(driveId: String, end: Long): UsageCoverageGapEntity? {
        val start = pendingGap?.takeIf { it.driveId == driveId && end >= it.start } ?: return null
        pendingGap = null
        return UsageCoverageGapEntity(UUID.randomUUID().toString(), start.profileId, driveId, start.start, end, 7, start.reason)
    }
    suspend fun disconnect() = mutex.withLock {
        expiry?.cancel(); expiry = null; currentCollector().disconnect(); resetSessions()
        mutable.value = mutable.value.copy(current = null, condition = null, electric = null, petrol = null)
        checkpoint?.let { cp ->
            if (pendingGap == null && compatible() && cp.lastWallTs != null) pendingGap = PendingGap(cp.driveId, profile!!.id, cp.lastWallTs)
            val updated = cp.copy(fuelMissingInterval = true, electricMissingInterval = true)
            checkpoint = updated; enqueue { db.usageCheckpointDao().upsert(updated) }
        }
        publish()
    }
    suspend fun retry() = mutex.withLock { flush(); publish() }
    private suspend fun publish() {
        val c = collector; val p = profile; val reading = c?.currentReading
        val conditions = when (p?.conditions) {
            UsageConditions.LOW -> ExplicitScenario.LOW.conditions()
            UsageConditions.MIXED -> ExplicitScenario.MIXED.conditions()
            UsageConditions.HIGH -> ExplicitScenario.HIGH.conditions()
            else -> c?.currentCondition?.conditions
        }
        var e: UsageCandidateDiagnostic? = null; var f: UsageCandidateDiagnostic? = null
        if (p != null && compatible() && conditions != null) {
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
        mutable.value = AdaptiveUsageState(runDiagnostics, reading, c?.currentCondition, p, p != null && !compatible(), e, f)
    }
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
