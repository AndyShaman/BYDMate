package com.bydmate.app.data.repository

import com.bydmate.app.diagnostics.DiagnosticOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import com.bydmate.app.diagnostics.DiagnosticLogCapture
import android.os.SystemClock
import androidx.room.invalidationTrackerFlow
import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.*
import com.bydmate.app.data.trips.TripSource
import com.bydmate.app.data.trips.TripCounterUi
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.data.usage.*
import com.bydmate.app.domain.usage.*
import com.bydmate.app.domain.cost.TariffSchedule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest

/** The checkpoint frames and result come from the same database transaction. */
data class RecordedUsageSnapshot(val result: UsageScopeResult, val checkpoints: List<UsageCheckpointEntity>,
    val gaps: List<UsageCoverageGapEntity> = emptyList(), val terminalCheckpoints: List<UsageCheckpointEntity> = emptyList())

data class HybridUsageSnapshot(val recorded: UsageScopeResult, val currentDrive: CurrentDriveUsage?)

data class CurrentDriveUsage(
    val driveId: String,
    val startMs: Long,
    val observedThroughMs: Long?,
    val recordedThroughMs: Long?,
    val completedAtMs: Long?,
    val wholeDrive: UsageScopeResult,
    val currentLegId: String?,
    val currentLeg: UsageScopeResult?,
    val cut: UsageDriveCut?,
)

enum class UsageCutBaseline { CHECKPOINT, REQUIRES_SOURCE_PROOF, UNAVAILABLE }

/** CHECKPOINT permits comparison with a proven descendant of this observed bundle.
 * A different source needs its own observed-bundle or raw boundary proof. */
data class UsageDriveCut(
    val observation: UsageObservationFrame,
    val checkpoint: UsageCheckpointEntity,
    val baselines: Map<UsageMetric, UsageCutBaseline>,
    val wholeDriveBaselines: Map<UsageMetric, UsageCutBaseline>,
)

/** Factual scopes and producer observations, with ownership and retirement read from Room. */
class HybridUsageRepository(
    private val db: AppDatabase,
    private val bridge: UsageLiveBridge = UsageLiveBridge(),
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val diagnosticCapture: DiagnosticLogCapture?,
) {
    constructor(db: AppDatabase, bridge: UsageLiveBridge = UsageLiveBridge(), elapsed: () -> Long = SystemClock::elapsedRealtime) :
        this(db, bridge, elapsed, null)

    private val reconciliation = diagnosticCapture?.let { ReconciliationDiagnostics(it, elapsed) }

    suspend fun recordedOverall(): UsageScopeResult = recorded(Long.MIN_VALUE, Long.MAX_VALUE)
    suspend fun recordedOverall(live: UsageLiveMetrics): UsageScopeResult = recorded(Long.MIN_VALUE, Long.MAX_VALUE, live)
    suspend fun recorded(fromMs: Long, toMs: Long): UsageScopeResult = recordedSnapshot(fromMs, toMs).result
    suspend fun recorded(fromMs: Long, toMs: Long, live: UsageLiveMetrics): UsageScopeResult = recordedSnapshot(fromMs, toMs, live).result
    suspend fun recordedSnapshot(fromMs: Long, toMs: Long): RecordedUsageSnapshot = readSnapshot(fromMs, toMs, null).first
    suspend fun recordedSnapshot(fromMs: Long, toMs: Long, live: UsageLiveMetrics): RecordedUsageSnapshot = readSnapshot(fromMs, toMs, live).first

    suspend fun currentDrive(live: UsageLiveMetrics, nowElapsedMs: Long = elapsed()): CurrentDriveUsage? =
        readSnapshot(Long.MIN_VALUE, Long.MAX_VALUE, live, nowElapsedMs).second

    suspend fun snapshot(fromMs: Long = Long.MIN_VALUE, toMs: Long = Long.MAX_VALUE): HybridUsageSnapshot {
        while (true) {
            val publication = bridge.publications.value
            val result = snapshotFor(fromMs, toMs, publication?.live)
            if (bridge.publications.value === publication) return result
        }
    }

    suspend fun tripCounter(reset: TripResetState): TripCounterUi {
        while (true) {
            val publication = bridge.publications.value
            val result = readCounter(reset, publication?.live)
            if (bridge.publications.value === publication) return result
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeTripCounter(reset: TripResetState): Flow<TripCounterUi> =
        db.invalidationTrackerFlow("trips", "usage_checkpoints", "usage_coverage_gaps", "tariff_periods")
            .combine(bridge.publications) { _, publication -> publication }
            .transformLatest { publication ->
                val result = readCounter(reset, publication?.live)
                if (bridge.publications.value === publication) emit(result)
            }
            .buffer(0)
            .distinctUntilChanged()

    private suspend fun readCounter(reset: TripResetState, live: UsageLiveMetrics?): TripCounterUi = read(live) { data ->
        accountTripCounter(reset, data.records, data.frames, data.trips, data.scopeGaps.map { it.second },
            TariffSchedule(db.tariffPeriodDao().getAllAsc()), data.issues.any {
                it.overlaps(reset.usageFrom, Long.MAX_VALUE) || it.checkpoint.driveId == reset.usageWholeDriveId
            }, data.reconciler)
    }

    /** Pin a fresh producer frame so a restart can recover this exact cumulative baseline.
     * Use the checkpoint writer's guarded merge and commit it with the reset settings. */
    internal suspend fun <T> withResetCut(now: Long, save: suspend (UsageDriveCut?) -> T): T =
        db.withTransaction {
            val cut = snapshot().currentDrive?.cut?.takeIf { it.observation.wallMs <= now }
            val pinned = cut?.takeIf {
                val cp = it.checkpoint
                val dao = db.usageCheckpointDao()
                dao.get(cp.driveId, cp.legId) == cp || dao.updateObservation(cp)
            }
            save(pinned)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(fromMs: Long = Long.MIN_VALUE, toMs: Long = Long.MAX_VALUE): Flow<HybridUsageSnapshot> =
        db.invalidationTrackerFlow("trips", "usage_checkpoints", "usage_coverage_gaps")
            .combine(bridge.publications) { _, publication -> publication }
            .transformLatest { publication ->
                val result = snapshotFor(fromMs, toMs, publication?.live)
                if (bridge.publications.value === publication) emit(result)
            }
            .buffer(0)
            .distinctUntilChanged()

    private suspend fun snapshotFor(fromMs: Long, toMs: Long, live: UsageLiveMetrics?): HybridUsageSnapshot {
        val (recorded, current) = readSnapshot(fromMs, toMs, live, elapsed())
        val fresh = current?.cut?.observation?.isFresh(elapsed()) == true
        return HybridUsageSnapshot(recorded.result, if (fresh) current else current?.copy(cut = null))
    }

    private data class UsageRead(
        val frames: List<UsageCheckpointEntity>,
        val terminalFrames: List<UsageCheckpointEntity>,
        val trips: List<TripEntity>,
        val records: List<ScopeRecord>,
        val admitted: Map<Pair<String, String>, UsageLiveLeg>,
        val gaps: List<UsageCoverageGapEntity>,
        val retainedGaps: List<UsageCoverageGapEntity>,
        val scopeGaps: List<Pair<UsageCoverageGapEntity, ScopeGap>>,
        val issues: List<LiveFrameIssue>,
        val reconciler: UsageReconciler,
    )

    private suspend fun readSnapshot(
        fromMs: Long, toMs: Long, live: UsageLiveMetrics?, nowElapsedMs: Long? = null,
    ): Pair<RecordedUsageSnapshot, CurrentDriveUsage?> = read(live) { data ->
        val recorded = RecordedUsageSnapshot(
            UsageScopeAggregator(data.reconciler).aggregate(data.records, fromMs, toMs, gaps = data.scopeGaps.map { it.second })
                .withLiveIssues(data.issues.filter { it.overlaps(fromMs, toMs) }),
            data.frames, data.gaps, data.terminalFrames,
        )
        val current = if (live != null && nowElapsedMs != null) {
            currentDriveFrom(live, nowElapsedMs, data.frames, data.admitted, data.records, data.scopeGaps,
                data.retainedGaps, data.issues, UsageScopeAggregator(data.reconciler))
        } else null
        recorded to current
    }

    private suspend fun <T> read(live: UsageLiveMetrics?, assemble: suspend (UsageRead) -> T): T {
        val attempt = reconciliation?.begin(bridge.publications.value?.owner)
        val result = try {
            db.withTransaction { readInTransaction(live, attempt, assemble) }
        } catch (error: Exception) {
            if (attempt != null && error !is CancellationException) {
                attempt.failed = true
                attempt.observations.clear()
                reconciliation?.record(attempt, bridge.publications.value?.owner)
                if (error is android.database.SQLException) {
                    diagnosticCapture?.submitLifecycle(attempt.session, "dependency", DiagnosticOutcome.FAILURE, "database")
                }
            }
            throw error
        }
        if (attempt != null) reconciliation?.record(attempt, bridge.publications.value?.owner)
        return result
    }

    private suspend fun <T> readInTransaction(
        live: UsageLiveMetrics?,
        diagnostics: ReconciliationAttempt?,
        assemble: suspend (UsageRead) -> T,
    ): T {
        val checkpoints = db.usageCheckpointDao().all()
        val gaps = db.usageCoverageGapDao().all()
        val deleted = gaps.filter { it.reason == "trip_deleted" }.mapNotNull { gap ->
            gap.legId?.let { gap.driveId to it }
        }.toSet()
        val retired = deleted + gaps.filter { it.reason == "checkpoint_expired" }.mapNotNull { gap ->
            gap.legId?.let { gap.driveId to it }
        }
        val trips = db.tripDao().getAllSnapshot().filterNot { (it.usageDriveId to it.usageLegId) in deleted }
        val eligible = setOf("ACTIVE", "CLOSED", "PENDING")
        val storedByLeg = checkpoints.associateBy { it.driveId to it.legId }
        val effective = storedByLeg.filter { (key, cp) -> cp.status.uppercase() in eligible && key !in retired }.toMutableMap()
        val admitted = mutableMapOf<Pair<String, String>, UsageLiveLeg>()
        val issues = mutableListOf<LiveFrameIssue>()
        live?.legs?.groupBy { it.checkpoint.driveId to it.checkpoint.legId }?.forEach { (key, entries) ->
            val stored = storedByLeg[key]
            if (key in retired || (stored != null && !stored.status.equals("ACTIVE", true))) return@forEach
            val candidates = entries.distinct()
            if (candidates.size != 1) {
                if (candidates.any { it.checkpoint.status.equals("ACTIVE", true) }) {
                    issues += candidates.map { LiveFrameIssue(it.checkpoint, ReconciliationReason.CONFLICTING_LIVE_FRAMES) }
                }
                return@forEach
            }
            val leg = candidates.single()
            val candidate = leg.checkpoint
            if (!candidate.status.equals("ACTIVE", true) || candidate.endTs != null) return@forEach
            val normalized = if (stored == null) candidate else candidate.withRecordedMetadata(stored)
            if (stored != null && (normalized.startTs != stored.startTs || normalized.recordingSource != stored.recordingSource)) {
                issues += LiveFrameIssue(candidate, ReconciliationReason.UNPROVEN_LIVE_FRAME)
                return@forEach
            }
            val base = stored ?: candidate.copy(frameRevision = 0, frameWriterId = null, frameBaseRevision = 0, frameBaseWriterId = null)
            when (checkpointRelation(base, normalized)) {
                CheckpointRelation.LIVE_DESCENDANT -> {
                    effective[key] = normalized
                    admitted[key] = leg.copy(checkpoint = normalized)
                }
                CheckpointRelation.EQUIVALENT -> if (stored != null) admitted[key] = leg.copy(checkpoint = normalized)
                CheckpointRelation.UNPROVEN -> issues += LiveFrameIssue(candidate, ReconciliationReason.UNPROVEN_LIVE_FRAME)
                CheckpointRelation.STORED_DESCENDANT -> Unit
            }
        }
        val frames = effective.values.toList()
        val records = trips.mapNotNull { trip -> tripRecord(trip, frames) } + frames.mapNotNull { checkpointRecord(it, trips) }
        val retainedGaps = gaps.filterNot { it.reason == "trip_deleted" }
        val scopeGaps = retainedGaps.mapNotNull { gap ->
            val metrics = buildSet {
                if (gap.affectedMetrics and 1L != 0L) add(UsageMetric.FUEL)
                if (gap.affectedMetrics and 2L != 0L) add(UsageMetric.ELECTRICITY)
                if (gap.affectedMetrics and 4L != 0L) add(UsageMetric.ENGINE_DISTANCE)
            }
            if (gap.startTs >= gap.endTs || metrics.isEmpty()) return@mapNotNull null
            gap to ScopeGap(gap.startTs, gap.endTs, metrics, gap.driveId)
        }
        val terminal = checkpoints.filter {
            it.status.uppercase() !in eligible || (it.driveId to it.legId) in retired || it.status.equals("CLOSED", true)
        }
        if (diagnostics != null) {
            admitted.values.forEach { diagnostics.admitted(it.checkpoint) }
            issues.groupBy { issue -> Triple(issue.reason, issue.checkpoint.driveId, issue.checkpoint.legId) }
                .forEach { (key, group) -> diagnostics.rejectedFrames(key.first, group) }
        }
        return assemble(UsageRead(frames, terminal, trips, records, admitted, gaps, retainedGaps, scopeGaps, issues,
            diagnostics?.reconciler ?: UsageReconciler()))
    }
}

private data class ReconciliationCategory(val outcome: String, val name: String)

// These keys stay in memory. Only the category and count cross the capture boundary.
private data class ReconciliationObservation(
    val category: ReconciliationCategory,
    val records: Set<String> = emptySet(),
    val frames: Set<FrameIdentity> = emptySet(),
)

private data class FrameIdentity(val drive: String, val leg: String, val writer: String?, val revision: Long)

private fun UsageCheckpointEntity.frameIdentity() = FrameIdentity(driveId, legId, frameWriterId, frameRevision)

private class ReconciliationAttempt(
    val session: DiagnosticLogCapture.Session,
    val run: UsageLiveBridge.ServiceRun?,
) {
    val observations = mutableSetOf<ReconciliationObservation>()
    var failed = false
    val reconciler = UsageReconciler { reason, a, b ->
        observations += ReconciliationObservation(
            ReconciliationCategory("rejected", reason.name.lowercase()),
            records = if (b == null) setOf(a) else setOf(a, b),
        )
    }

    fun admitted(checkpoint: UsageCheckpointEntity) {
        observations += ReconciliationObservation(
            ReconciliationCategory("success", "live_frame_admitted"),
            frames = setOf(checkpoint.frameIdentity()),
        )
    }

    fun rejectedFrames(reason: ReconciliationReason, group: List<LiveFrameIssue>) {
        observations += ReconciliationObservation(
            ReconciliationCategory("rejected", reason.name.lowercase()),
            frames = group.map { it.checkpoint.frameIdentity() }.toSet(),
        )
    }
}

private class ReconciliationDiagnostics(
    private val capture: DiagnosticLogCapture,
    private val elapsed: () -> Long,
) {
    private var session: DiagnosticLogCapture.Session? = null
    private var run: UsageLiveBridge.ServiceRun? = null
    private var startedAt = 0L
    private var timer: Job? = null
    private var timerGeneration = 0L
    private val seen = mutableSetOf<ReconciliationObservation>()
    private val pending = mutableMapOf<ReconciliationCategory, Long>()

    fun begin(run: UsageLiveBridge.ServiceRun?): ReconciliationAttempt? =
        capture.expandedSession()?.let { ReconciliationAttempt(it, run) }

    @Synchronized
    fun record(attempt: ReconciliationAttempt, currentRun: UsageLiveBridge.ServiceRun?) {
        if (capture.expandedSession() !== attempt.session || attempt.run !== currentRun) return
        val now = elapsed()
        if (session !== attempt.session || run !== currentRun) {
            if (session === attempt.session) submit()
            cancelTimer()
            seen.clear()
            pending.clear()
            session = attempt.session
            run = currentRun
            startedAt = now
        } else if (now < startedAt || now - startedAt >= INTERVAL_MS) {
            flush(now)
        }
        attempt.observations.forEach { if (seen.add(it)) increment(it.category) }
        if (attempt.failed) increment(ReconciliationCategory("failure", "read_failed"))
        schedule()
    }

    private fun increment(category: ReconciliationCategory) {
        pending[category] = (pending[category] ?: 0) + 1
    }

    private fun submit() {
        val active = session ?: return
        val atMs = System.currentTimeMillis()
        val entries = pending.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val (category, count) = entry
            val accepted = capture.submitHybridCount(active, "reconciliation", category.outcome, category.name, count, atMs)
            if (accepted == count) entries.remove()
            else entry.setValue(count - accepted)
        }
    }

    private fun cancelTimer() {
        timer?.cancel()
        timer = null
        timerGeneration++
    }

    private fun flush(now: Long) {
        cancelTimer()
        submit()
        startedAt = now
    }

    private fun schedule() {
        if (pending.isEmpty() || timer != null) return
        val delayMs = (INTERVAL_MS - (elapsed() - startedAt)).coerceIn(1, INTERVAL_MS)
        val generation = timerGeneration
        timer = capture.scheduleSummary(delayMs) { onTick(generation) }
    }

    @Synchronized
    private fun onTick(generation: Long) {
        if (generation != timerGeneration) return
        if (capture.expandedSession() !== session) {
            seen.clear()
            pending.clear()
        }
        flush(elapsed())
        schedule()
    }

    private companion object {
        const val INTERVAL_MS = 60_000L
    }
}

private fun UsageCheckpointEntity.withRecordedMetadata(stored: UsageCheckpointEntity): UsageCheckpointEntity {
    val withOwners = copy(fuelOwnership = stored.fuelOwnership, fuelOwningTripId = stored.fuelOwningTripId,
        electricOwnership = stored.electricOwnership, electricOwningTripId = stored.electricOwningTripId)
    // Room can save diagnostic counts independently of the factual frame.
    return if (frameRevision == stored.frameRevision) withOwners.copy(
        freshRpmCount = stored.freshRpmCount, freshFuelCount = stored.freshFuelCount,
        freshSocCount = stored.freshSocCount, freshHevCount = stored.freshHevCount,
        samplingGapCount = stored.samplingGapCount, rejectionCountsJson = stored.rejectionCountsJson,
        lastRejectionReason = stored.lastRejectionReason,
    ) else withOwners
}

private data class LiveFrameIssue(val checkpoint: UsageCheckpointEntity, val reason: ReconciliationReason) {
    fun overlaps(fromMs: Long, toMs: Long): Boolean {
        val end = checkpoint.endTs ?: checkpoint.lastWallTs ?: checkpoint.startTs
        return if (end > checkpoint.startTs) checkpoint.startTs < toMs && fromMs < end
        else checkpoint.startTs >= fromMs && checkpoint.startTs < toMs
    }
}

private fun UsageScopeResult.withLiveIssues(issues: List<LiveFrameIssue>): UsageScopeResult {
    val liveReasons = issues.map { it.reason }.toSet()
    if (liveReasons.isEmpty()) return this
    return copy(metrics = UsageMetric.entries.associateWith { metrics[it]?.copy(hasUnknown = true) ?: coverage(null) },
        reasons = UsageMetric.entries.associateWith { reasons[it].orEmpty() + liveReasons })
}

private fun aggregateDriveBounds(
    records: List<ScopeRecord>, gaps: List<ScopeGap>, fromMs: Long, throughMs: Long?,
    aggregator: UsageScopeAggregator,
): UsageScopeResult = if (throughMs != null && throughMs > fromMs) {
    aggregator.aggregate(records, fromMs, throughMs, gaps = gaps)
} else aggregator.aggregate(emptyList())

private fun currentDriveFrom(
    live: UsageLiveMetrics,
    nowElapsedMs: Long,
    frames: List<UsageCheckpointEntity>,
    admitted: Map<Pair<String, String>, UsageLiveLeg>,
    records: List<ScopeRecord>,
    gaps: List<Pair<UsageCoverageGapEntity, ScopeGap>>,
    storedGaps: List<UsageCoverageGapEntity>,
    issues: List<LiveFrameIssue>,
    aggregator: UsageScopeAggregator,
): CurrentDriveUsage? {
    // The cached drive supplies identity only. All contributions come from canonical records.
    val driveId = live.drive.driveId ?: return null
    val requestedLeg = live.activeLegId
    val driveFrames = frames.filter { it.driveId == driveId }
    val driveRecords = records.filter { it.driveId == driveId }
    val driveGaps = gaps.filter { (entity, _) -> entity.driveId == driveId }
    val driveIssues = issues.filter { it.checkpoint.driveId == driveId }
    val retirementGuards = storedGaps.filter { it.driveId == driveId && it.reason == "checkpoint_expired" }
    val start = (driveFrames.map { it.startTs } + retirementGuards.map { it.startTs } +
        driveIssues.map { it.checkpoint.startTs }).minOrNull() ?: return null
    val observedThrough = driveFrames.mapNotNull { it.lastWallTs }.maxOrNull()
    val recordedThrough = (driveFrames.mapNotNull { it.endTs ?: it.lastWallTs } + retirementGuards.map { it.endTs })
        .maxOrNull()
    val whole = aggregateDriveBounds(driveRecords, driveGaps.map { it.second }, start, recordedThrough, aggregator)
        .withLiveIssues(driveIssues)
    val currentFrame = driveFrames.singleOrNull { it.legId == requestedLeg && it.status.equals("ACTIVE", true) }
    val legIssues = driveIssues.filter { it.checkpoint.legId == requestedLeg }
    val legRecords = driveRecords.filter { it.record.legId == requestedLeg }
    val legStart = currentFrame?.startTs ?: legIssues.minOfOrNull { it.checkpoint.startTs }
    val leg = legStart?.let { from ->
        val legGaps = driveGaps.filter { (entity, _) -> entity.legId == null || entity.legId == requestedLeg }
        aggregateDriveBounds(legRecords, legGaps.map { it.second }, from, currentFrame?.lastWallTs, aggregator)
            .withLiveIssues(legIssues)
    }
    val observation = live.observation
    val accepted = requestedLeg?.let { admitted[driveId to it] }
    val cut = if (leg != null && accepted != null && observation != null && observation.isFresh(nowElapsedMs) &&
        observation.wallMs >= accepted.checkpoint.startTs && observation.matches(accepted)) {
        UsageDriveCut(observation, accepted.checkpoint, cutBaselines(legRecords, leg, accepted.checkpoint, observation),
            cutBaselines(driveRecords, whole, accepted.checkpoint, observation))
    } else null
    val completedAt = live.completedAtMs?.takeIf { end ->
        driveFrames.any { it.legId == live.completedLegId && it.status.equals("CLOSED", true) && it.lastWallTs == end }
    }
    return CurrentDriveUsage(driveId, start, observedThrough, recordedThrough, completedAt, whole,
        requestedLeg.takeIf { leg != null }, leg, cut)
}

private fun UsageObservationFrame.isFresh(nowElapsedMs: Long): Boolean =
    nowElapsedMs >= monotonicMs && nowElapsedMs - monotonicMs <= UsagePolicy.MAX_SAMPLE_AGE_MS

private fun UsageObservationFrame.matches(leg: UsageLiveLeg): Boolean {
    val cp = leg.checkpoint
    val snapshot = leg.snapshot
    return cp.frameWriterId != null && cp.frameRevision == snapshot.frameRevision &&
        cp.observationRunId == observationRunId && snapshot.observationRunId == observationRunId &&
        cp.lastProducerMs == monotonicMs && snapshot.monotonicTimeMs == monotonicMs &&
        cp.lastWallTs == wallMs && snapshot.wallTimeMs == wallMs &&
        cp.driveId == snapshot.driveId && cp.legId == snapshot.legId &&
        valid(odometerKm) == valid(cp.odometerEndKm) && valid(fuelLitres) == valid(cp.fuelLastCounter) &&
        valid(electricKwh) == valid(cp.electricLastCounter) && valid(engineKm) == valid(cp.engineDistanceEnd)
}

private fun cutBaselines(
    records: List<ScopeRecord>, result: UsageScopeResult, cp: UsageCheckpointEntity, observation: UsageObservationFrame,
): Map<UsageMetric, UsageCutBaseline> = UsageMetric.entries.associateWith { metric ->
    val checkpointId = checkpointRecordId(cp)
    val observed = when (metric) {
        UsageMetric.DISTANCE -> valid(observation.odometerKm) != null
        UsageMetric.DURATION -> true
        UsageMetric.FUEL -> valid(observation.fuelLitres) != null
        UsageMetric.ELECTRICITY -> valid(observation.electricKwh) != null
        UsageMetric.ENGINE_DISTANCE -> valid(observation.engineKm) != null
    }
    val selected = result.selectedIds[metric].orEmpty()
    val alternative = records.any { scope ->
        val record = scope.record
        val crossesCut = record.startMs <= observation.wallMs && observation.wallMs < record.endMs
        val overlapsLeg = record.legId == cp.legId &&
            record.startMs < observation.wallMs && cp.startTs < record.endMs
        record.id != checkpointId && record.metrics[metric]?.amountKnown == true && (crossesCut || overlapsLeg)
    }
    when {
        !observed -> UsageCutBaseline.UNAVAILABLE
        alternative -> UsageCutBaseline.REQUIRES_SOURCE_PROOF
        checkpointId in selected -> UsageCutBaseline.CHECKPOINT
        else -> UsageCutBaseline.UNAVAILABLE
    }
}

internal fun checkpointRecordId(cp: UsageCheckpointEntity) = "checkpoint:${cp.driveId}:${cp.legId}"

private fun valid(n: Double?) = n?.takeIf { it.isFinite() && it >= 0 }
internal fun coverage(amount: Double?, km: Double? = null, ms: Long? = null, matched: Double? = null,
                     unknown: Boolean = true, provenance: ReadingProvenance = ReadingProvenance.MISSING): MetricCoverage {
    val a = valid(amount); val m = valid(matched); val k = valid(km)
    return MetricCoverage(a ?: 0.0, if (m != null) k ?: 0.0 else 0.0, ms?.takeIf { it >= 0 } ?: 0,
        unknown || a == null || (m != null && k == null),
        if (a == null) ReadingProvenance.MISSING else provenance, a != null, if (k != null) m else null)
}
private fun provenance(value: String?) =
    ReadingProvenance.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: ReadingProvenance.MISSING

private fun edge(km: Double?, provenance: String?) = OdometerEdge(valid(km), provenance.equals("observed", true))
private fun tripRecord(t: TripEntity, checkpoints: List<UsageCheckpointEntity>): ScopeRecord? {
    val end = t.endTs?.takeIf { it > t.startTs } ?: return null
    val cp = checkpoints.singleOrNull { it.driveId == t.usageDriveId && it.legId == t.usageLegId }
    val e = t.observedEvidence
    fun metric(raw: Double?, observed: Double?, km: Double?, ms: Long?, matched: Double?, missing: Boolean?,
               blocked: Boolean, observedProvenance: ReadingProvenance = ReadingProvenance.CONTINUOUS): MetricCoverage {
        if (valid(raw) != null) return coverage(raw, km, ms, matched, true, ReadingProvenance.TRIP_BOUNDARIES)
        if (blocked) return coverage(null)
        return coverage(observed, km, ms, matched, missing != false, observedProvenance)
    }
    val metrics = mapOf(
        UsageMetric.DISTANCE to metric(t.distanceKm, e?.distanceKnownSubtotal, null, null, null, e?.distanceMissingInterval, valid(cp?.distanceKnownSubtotal) != null),
        UsageMetric.DURATION to coverage(e?.observedDurationMs?.toDouble() ?: (end - t.startTs).toDouble(), unknown = if (e?.observedDurationMs != null) e.durationMissingInterval != false else true, provenance = if (e?.observedDurationMs != null) ReadingProvenance.CONTINUOUS else ReadingProvenance.TRIP_BOUNDARIES),
        UsageMetric.FUEL to metric(t.fuelLiters, e?.fuelKnownSubtotal, if (t.fuelLiters != null) t.fuelCoveredKm else e?.fuelCoveredKm, if (t.fuelLiters != null) t.fuelCoveredMs else e?.fuelCoveredMs, if (t.fuelLiters != null) t.fuelDistanceMatchedAmount else e?.fuelDistanceMatchedAmount, e?.fuelMissingInterval, cp != null && cp.fuelOwnership != "TRIP" && valid(cp.fuelKnownSubtotal) != null),
        UsageMetric.ELECTRICITY to metric(t.kwhConsumed, e?.electricKnownSubtotal, if (t.kwhConsumed != null) t.electricCoveredKm else e?.electricCoveredKm, if (t.kwhConsumed != null) t.electricCoveredMs else e?.electricCoveredMs, if (t.kwhConsumed != null) t.electricDistanceMatchedAmount else e?.electricDistanceMatchedAmount, e?.electricMissingInterval, cp != null && cp.electricOwnership != "TRIP" && valid(cp.electricKnownSubtotal) != null),
        UsageMetric.ENGINE_DISTANCE to metric(t.hevKm, e?.engineDistanceAmount, if (t.hevKm != null) t.engineCoveredKm else e?.engineDistanceCoveredKm, if (t.hevKm != null) t.engineCoveredMs else e?.engineDistanceCoveredMs, if (t.hevKm != null) t.engineDistanceMatchedAmount else e?.engineDistanceMatchedAmount, e?.engineDistanceProvenance != "CONTINUOUS", valid(cp?.engineDistanceAmount) != null, provenance(e?.engineDistanceProvenance))
    )
    val filtered = metrics.filterNot { (metric, value) -> !value.amountKnown && cp != null && when (metric) {
        UsageMetric.FUEL -> cp.fuelOwnership != "TRIP" && valid(cp.fuelKnownSubtotal) != null
        UsageMetric.ELECTRICITY -> cp.electricOwnership != "TRIP" && valid(cp.electricKnownSubtotal) != null
        UsageMetric.ENGINE_DISTANCE -> valid(cp.engineDistanceAmount) != null
        UsageMetric.DISTANCE -> valid(cp.distanceKnownSubtotal) != null
        else -> false
    } }
    return ScopeRecord(ReconciliationRecord("trip:${t.id}", if (t.source == TripSource.ENERGYDATA) ReconciliationSource.CAR else ReconciliationSource.NATIVE,
        t.startTs, end, edge(t.odometerStartKm, t.odometerStartProvenance), edge(t.odometerEndKm, t.odometerEndProvenance), filtered, t.usageLegId, true), t.usageDriveId)
}
private fun checkpointRecord(c: UsageCheckpointEntity, trips: List<TripEntity>): ScopeRecord? {
    val fuelOwned = c.fuelOwnership == "TRIP" && trips.any { it.id == c.fuelOwningTripId }
    val electricOwned = c.electricOwnership == "TRIP" && trips.any { it.id == c.electricOwningTripId }
    val end = (c.endTs ?: c.lastWallTs)?.takeIf { it > c.startTs } ?: return null
    val metrics = checkpointMetrics(c).mapValues { (metric, amount) ->
        if ((metric == UsageMetric.FUEL && c.fuelOwnership == "TRIP") ||
            (metric == UsageMetric.ELECTRICITY && c.electricOwnership == "TRIP")) coverage(null) else amount
    }
    val filtered = metrics.filterNot { (metric, _) ->
        (metric == UsageMetric.FUEL && fuelOwned) ||
            (metric == UsageMetric.ELECTRICITY && electricOwned)
    }
    return ScopeRecord(ReconciliationRecord(checkpointRecordId(c), ReconciliationSource.NATIVE, c.startTs, end,
        edge(c.odometerStartKm, c.odometerStartProvenance), edge(c.odometerEndKm, c.odometerEndProvenance), filtered, c.legId),
        c.driveId, c.frameRevision, authority = ScopeAuthority.CHECKPOINT)
}

internal fun checkpointMetrics(c: UsageCheckpointEntity) = mapOf(
    UsageMetric.DISTANCE to coverage(c.distanceKnownSubtotal, unknown = c.distanceMissingInterval, provenance = ReadingProvenance.CONTINUOUS),
    UsageMetric.DURATION to coverage(c.observedDurationMs?.toDouble(), unknown = c.durationMissingInterval, provenance = ReadingProvenance.CONTINUOUS),
    UsageMetric.FUEL to coverage(c.fuelKnownSubtotal, c.fuelCoveredKm, c.fuelCoveredMs, c.fuelDistanceMatchedAmount, c.fuelMissingInterval, ReadingProvenance.CONTINUOUS),
    UsageMetric.ELECTRICITY to coverage(c.electricKnownSubtotal, c.electricCoveredKm, c.electricCoveredMs, c.electricDistanceMatchedAmount, c.electricMissingInterval, ReadingProvenance.CONTINUOUS),
    UsageMetric.ENGINE_DISTANCE to coverage(c.engineDistanceAmount, c.engineDistanceCoveredKm, c.engineDistanceCoveredMs,
        c.engineDistanceMatchedAmount, c.engineDistanceProvenance != "CONTINUOUS", provenance(c.engineDistanceProvenance)),
)
