package com.bydmate.app.data.repository

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.*
import com.bydmate.app.data.trips.TripSource
import com.bydmate.app.data.usage.*
import com.bydmate.app.domain.usage.*

/** The checkpoint frames and result come from the same database transaction. */
data class RecordedUsageSnapshot(val result: UsageScopeResult, val checkpoints: List<UsageCheckpointEntity>,
    val gaps: List<UsageCoverageGapEntity> = emptyList(), val terminalCheckpoints: List<UsageCheckpointEntity> = emptyList())

/** Factual recorded history. Live state can be merged with these records by the caller. */
class HybridUsageRepository(private val db: AppDatabase) {
    suspend fun recordedOverall(): UsageScopeResult = recorded(Long.MIN_VALUE, Long.MAX_VALUE)
    suspend fun recordedOverall(live: UsageLiveMetrics): UsageScopeResult = recorded(Long.MIN_VALUE, Long.MAX_VALUE, live)
    suspend fun recorded(fromMs: Long, toMs: Long): UsageScopeResult = recordedSnapshot(fromMs, toMs).result
    suspend fun recorded(fromMs: Long, toMs: Long, live: UsageLiveMetrics): UsageScopeResult = recordedSnapshot(fromMs, toMs, live).result
    suspend fun recordedSnapshot(fromMs: Long, toMs: Long): RecordedUsageSnapshot = recordedSnapshotInternal(fromMs, toMs, null)
    suspend fun recordedSnapshot(fromMs: Long, toMs: Long, live: UsageLiveMetrics): RecordedUsageSnapshot = recordedSnapshotInternal(fromMs, toMs, live)
    private suspend fun recordedSnapshotInternal(fromMs: Long, toMs: Long, live: UsageLiveMetrics?): RecordedUsageSnapshot = db.withTransaction {
        require(fromMs < toMs)
        val trips = db.tripDao().getAllSnapshot()
        val checkpoints = db.usageCheckpointDao().all()
        val gaps = db.usageCoverageGapDao().all()
        val retired = gaps.filter { it.reason == "trip_deleted" || it.reason == "checkpoint_expired" }
            .mapNotNull { g -> g.legId?.let { g.driveId to it } }.toSet()
        val eligible = setOf("ACTIVE", "CLOSED", "PENDING")
        val active = checkpoints.filter { it.status.uppercase() in eligible && (it.driveId to it.legId) !in retired }.associateBy { it.driveId to it.legId }.toMutableMap()
        val uncertain = mutableListOf<ScopeGap>()
        // Duplicate frames for a leg have no proven ordering as a group.
        live?.legs?.groupBy { it.checkpoint.driveId to it.checkpoint.legId }?.forEach { (key, legs) ->
            val candidate = legs.singleOrNull()?.checkpoint ?: return@forEach
            if (key in retired || candidate.status.uppercase() !in eligible) return@forEach
            val stored = checkpoints.singleOrNull { (it.driveId to it.legId) == key }
            if (stored != null && (stored.status.uppercase() !in eligible || stored.status.equals("CLOSED", true))) return@forEach
            val base = stored ?: candidate.copy(frameRevision = 0, frameWriterId = null, frameBaseRevision = 0, frameBaseWriterId = null)
            when (checkpointRelation(base, candidate)) {
                CheckpointRelation.LIVE_DESCENDANT -> {
                    active[key] = if (stored == null) candidate else candidate.copy(
                        fuelOwnership = stored.fuelOwnership, fuelOwningTripId = stored.fuelOwningTripId,
                        electricOwnership = stored.electricOwnership, electricOwningTripId = stored.electricOwningTripId)
                }
                CheckpointRelation.UNPROVEN -> {
                    val end = candidate.endTs ?: candidate.lastWallTs
                    if (end != null && end > candidate.startTs) uncertain += ScopeGap(candidate.startTs, end, UsageMetric.entries.toSet(), candidate.driveId)
                }
                else -> Unit
            }
        }
        val effective = active.values.toList()
        val records = trips.mapNotNull { trip -> tripRecord(trip, effective) } + effective.mapNotNull { checkpointRecord(it, trips) }
        val scopeGaps = gaps.mapNotNull { gap ->
            val metrics = buildSet {
                if (gap.affectedMetrics and 1L != 0L) add(UsageMetric.FUEL)
                if (gap.affectedMetrics and 2L != 0L) add(UsageMetric.ELECTRICITY)
                if (gap.affectedMetrics and 4L != 0L) add(UsageMetric.ENGINE_DISTANCE)
            }
            if (gap.startTs < gap.endTs && metrics.isNotEmpty()) ScopeGap(gap.startTs, gap.endTs, metrics, gap.driveId) else null
        }
        RecordedUsageSnapshot(UsageScopeAggregator().aggregate(records, fromMs, toMs, gaps = scopeGaps + uncertain), effective, gaps, checkpoints.filter { it.status.uppercase() !in eligible || (it.driveId to it.legId) in retired || it.status.equals("CLOSED", true) })
    }
}

private fun valid(n: Double?) = n?.takeIf { it.isFinite() && it >= 0 }
private fun coverage(amount: Double?, km: Double? = null, ms: Long? = null, matched: Double? = null,
                     unknown: Boolean = true, provenance: ReadingProvenance = ReadingProvenance.MISSING): MetricCoverage {
    val a = valid(amount); val m = valid(matched); val k = valid(km)
    return MetricCoverage(a ?: 0.0, if (m != null) k ?: 0.0 else 0.0, ms?.takeIf { it >= 0 } ?: 0,
        unknown || a == null || (m != null && k == null), provenance, a != null, if (k != null) m else null)
}
private fun edge(km: Double?, provenance: String?) = OdometerEdge(valid(km), provenance.equals("observed", true))
private fun tripRecord(t: TripEntity, checkpoints: List<UsageCheckpointEntity>): ScopeRecord? {
    val end = t.endTs?.takeIf { it > t.startTs } ?: return null
    val cp = checkpoints.singleOrNull { it.driveId == t.usageDriveId && it.legId == t.usageLegId }
    val e = t.observedEvidence
    fun metric(raw: Double?, observed: Double?, km: Double?, ms: Long?, matched: Double?, missing: Boolean?, blocked: Boolean): MetricCoverage {
        if (valid(raw) != null) return coverage(raw, km, ms, matched, true, ReadingProvenance.TRIP_BOUNDARIES)
        if (blocked) return coverage(null)
        return coverage(observed, km, ms, matched, missing != false, ReadingProvenance.CONTINUOUS)
    }
    val metrics = mapOf(
        UsageMetric.DISTANCE to metric(t.distanceKm, e?.distanceKnownSubtotal, null, null, null, e?.distanceMissingInterval, valid(cp?.distanceKnownSubtotal) != null),
        UsageMetric.DURATION to coverage(e?.observedDurationMs?.toDouble() ?: (end - t.startTs).toDouble(), unknown = if (e?.observedDurationMs != null) e.durationMissingInterval != false else true, provenance = if (e?.observedDurationMs != null) ReadingProvenance.CONTINUOUS else ReadingProvenance.TRIP_BOUNDARIES),
        UsageMetric.FUEL to metric(t.fuelLiters, e?.fuelKnownSubtotal, if (t.fuelLiters != null) t.fuelCoveredKm else e?.fuelCoveredKm, if (t.fuelLiters != null) t.fuelCoveredMs else e?.fuelCoveredMs, if (t.fuelLiters != null) t.fuelDistanceMatchedAmount else e?.fuelDistanceMatchedAmount, e?.fuelMissingInterval, cp != null && cp.fuelOwnership != "TRIP" && valid(cp.fuelKnownSubtotal) != null),
        UsageMetric.ELECTRICITY to metric(t.kwhConsumed, e?.electricKnownSubtotal, if (t.kwhConsumed != null) t.electricCoveredKm else e?.electricCoveredKm, if (t.kwhConsumed != null) t.electricCoveredMs else e?.electricCoveredMs, if (t.kwhConsumed != null) t.electricDistanceMatchedAmount else e?.electricDistanceMatchedAmount, e?.electricMissingInterval, cp != null && cp.electricOwnership != "TRIP" && valid(cp.electricKnownSubtotal) != null),
        UsageMetric.ENGINE_DISTANCE to metric(t.hevKm, e?.engineDistanceAmount, if (t.hevKm != null) t.engineCoveredKm else e?.engineDistanceCoveredKm, if (t.hevKm != null) t.engineCoveredMs else e?.engineDistanceCoveredMs, if (t.hevKm != null) t.engineDistanceMatchedAmount else e?.engineDistanceMatchedAmount, e?.engineDistanceProvenance != "CONTINUOUS", valid(cp?.engineDistanceAmount) != null)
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
    val metrics = mapOf(
        UsageMetric.DISTANCE to coverage(c.distanceKnownSubtotal, unknown = c.distanceMissingInterval, provenance = ReadingProvenance.CONTINUOUS),
        UsageMetric.DURATION to coverage(c.observedDurationMs?.toDouble(), unknown = c.durationMissingInterval, provenance = ReadingProvenance.CONTINUOUS),
        UsageMetric.FUEL to if (c.fuelOwnership == "TRIP") coverage(null) else coverage(c.fuelKnownSubtotal, c.fuelCoveredKm, c.fuelCoveredMs, c.fuelDistanceMatchedAmount, c.fuelMissingInterval, ReadingProvenance.CONTINUOUS),
        UsageMetric.ELECTRICITY to if (c.electricOwnership == "TRIP") coverage(null) else coverage(c.electricKnownSubtotal, c.electricCoveredKm, c.electricCoveredMs, c.electricDistanceMatchedAmount, c.electricMissingInterval, ReadingProvenance.CONTINUOUS),
        UsageMetric.ENGINE_DISTANCE to coverage(c.engineDistanceAmount, c.engineDistanceCoveredKm, c.engineDistanceCoveredMs, c.engineDistanceMatchedAmount, c.engineDistanceProvenance != "CONTINUOUS", ReadingProvenance.CONTINUOUS)
    )
    val filtered = metrics.filterNot { (metric, _) ->
        (metric == UsageMetric.FUEL && fuelOwned) ||
            (metric == UsageMetric.ELECTRICITY && electricOwned)
    }
    return ScopeRecord(ReconciliationRecord("checkpoint:${c.driveId}:${c.legId}", ReconciliationSource.NATIVE, c.startTs, end,
        edge(c.odometerStartKm, c.odometerStartProvenance), edge(c.odometerEndKm, c.odometerEndProvenance), filtered, c.legId),
        c.driveId, c.frameRevision, authority = ScopeAuthority.CHECKPOINT)
}
