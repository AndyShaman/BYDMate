package com.bydmate.app.data.repository

import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import com.bydmate.app.data.local.entity.UsageCoverageGapEntity
import com.bydmate.app.data.usage.CheckpointRelation
import com.bydmate.app.data.usage.ReconciliationReason
import com.bydmate.app.data.usage.UsageMetric
import com.bydmate.app.data.usage.checkpointRelation
import com.bydmate.app.domain.usage.ScopeGap

/** Selects in-memory checkpoint frames against a single snapshot of stored checkpoints. */
internal class HybridLiveFrames(
    private val storedByLeg: Map<Pair<String, String>, UsageCheckpointEntity>,
    private val retired: Set<Pair<String, String>>,
    eligible: Set<String>,
) {
    private val effective = storedByLeg.filter { (key, cp) -> cp.status.uppercase() in eligible && key !in retired }.toMutableMap()
    private val acceptedLegs = mutableMapOf<Pair<String, String>, UsageLiveLeg>()
    private val rejectedFrames = mutableListOf<LiveFrameIssue>()
    val frames: List<UsageCheckpointEntity> get() = effective.values.toList()
    val admitted: Map<Pair<String, String>, UsageLiveLeg> get() = acceptedLegs
    val issues: List<LiveFrameIssue> get() = rejectedFrames

    fun add(legs: List<UsageLiveLeg>) {
        legs.groupBy { it.checkpoint.driveId to it.checkpoint.legId }.forEach { (key, entries) -> addLeg(key, entries) }
    }

    private fun addLeg(key: Pair<String, String>, entries: List<UsageLiveLeg>) {
        val stored = storedByLeg[key]
        if (key in retired || (stored != null && !stored.status.equals("ACTIVE", true))) return
        val leg = singleCandidate(entries) ?: return
        val candidate = leg.checkpoint
        if (!candidate.status.equals("ACTIVE", true) || candidate.endTs != null) return
        val normalized = normalize(candidate, stored) ?: return
        val base = stored ?: candidate.copy(frameRevision = 0, frameWriterId = null, frameBaseRevision = 0, frameBaseWriterId = null)
        when (checkpointRelation(base, normalized)) {
            CheckpointRelation.LIVE_DESCENDANT -> {
                effective[key] = normalized
                acceptedLegs[key] = leg.copy(checkpoint = normalized)
            }
            CheckpointRelation.EQUIVALENT -> if (stored != null) acceptedLegs[key] = leg.copy(checkpoint = normalized)
            CheckpointRelation.UNPROVEN -> rejectedFrames += LiveFrameIssue(candidate, ReconciliationReason.UNPROVEN_LIVE_FRAME)
            CheckpointRelation.STORED_DESCENDANT -> Unit
        }
    }

    private fun singleCandidate(entries: List<UsageLiveLeg>): UsageLiveLeg? {
        val candidates = entries.distinct()
        candidates.singleOrNull()?.let { return it }
        if (candidates.any { it.checkpoint.status.equals("ACTIVE", true) }) {
            rejectedFrames += candidates.map { LiveFrameIssue(it.checkpoint, ReconciliationReason.CONFLICTING_LIVE_FRAMES) }
        }
        return null
    }

    private fun normalize(candidate: UsageCheckpointEntity, stored: UsageCheckpointEntity?): UsageCheckpointEntity? {
        if (stored == null) return candidate
        val normalized = candidate.withRecordedMetadata(stored)
        if (normalized.startTs == stored.startTs && normalized.recordingSource == stored.recordingSource) return normalized
        rejectedFrames += LiveFrameIssue(candidate, ReconciliationReason.UNPROVEN_LIVE_FRAME)
        return null
    }
}

internal fun UsageCoverageGapEntity.asScopeGap(): ScopeGap? {
    val metrics = buildSet {
        if (affectedMetrics and 1L != 0L) add(UsageMetric.FUEL)
        if (affectedMetrics and 2L != 0L) add(UsageMetric.ELECTRICITY)
        if (affectedMetrics and 4L != 0L) add(UsageMetric.ENGINE_DISTANCE)
    }
    if (startTs >= endTs || metrics.isEmpty()) return null
    return ScopeGap(startTs, endTs, metrics, driveId)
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

internal data class LiveFrameIssue(val checkpoint: UsageCheckpointEntity, val reason: ReconciliationReason) {
    fun overlaps(fromMs: Long, toMs: Long): Boolean {
        val end = checkpoint.endTs ?: checkpoint.lastWallTs ?: checkpoint.startTs
        return if (end > checkpoint.startTs) checkpoint.startTs < toMs && fromMs < end
        else checkpoint.startTs >= fromMs && checkpoint.startTs < toMs
    }
}
