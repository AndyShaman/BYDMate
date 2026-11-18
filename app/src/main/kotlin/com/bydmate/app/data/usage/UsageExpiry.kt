package com.bydmate.app.data.usage

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.UsageCoverageGapEntity
import com.bydmate.app.data.local.entity.toObservedTripEvidence
import java.util.UUID

/** Retire unmatched checkpoints as explicit unknown coverage. */
class UsageExpiry(private val db: AppDatabase) {
    suspend fun expire(now: Long) = db.withTransaction {
        val cutoff = if (now < Long.MIN_VALUE + RETENTION_MS) Long.MIN_VALUE else now - RETENTION_MS
        for (candidate in db.usageCheckpointDao().closedBefore(cutoff)) {
            var checkpoint = db.usageCheckpointDao().get(candidate.driveId, candidate.legId) ?: continue
            if (checkpoint.status != "CLOSED" || checkpoint.endTs == null || checkpoint.endTs > cutoff) continue
            UsageRoomReconciler(db).reconcileCheckpoint(checkpoint.driveId, checkpoint.legId, checkpoint.installationId)
            checkpoint = db.usageCheckpointDao().get(candidate.driveId, candidate.legId) ?: continue
            val trips = db.tripDao().getAllSnapshot()
            val bound = trips.filter { it.usageDriveId == checkpoint.driveId && it.usageLegId == checkpoint.legId }
            if (bound.size > 1) continue
            val trip = bound.singleOrNull()
            if (trip != null) {
                if (UsageRoomReconciler(db).reconcileTrip(trip.id, checkpoint.installationId) == null) continue
                checkpoint = db.usageCheckpointDao().get(candidate.driveId, candidate.legId) ?: continue
                if (trip.endTs == null || checkpoint.recordingSource.lowercase() !in setOf("native", "passive") ||
                    (checkpoint.fuelOwningTripId != null && checkpoint.fuelOwningTripId != trip.id) ||
                    (checkpoint.electricOwningTripId != null && checkpoint.electricOwningTripId != trip.id)) continue
                val incoming = checkpoint.toObservedTripEvidence()
                val old = trip.observedEvidence
                // Preserve an existing source bundle for each metric; alternatives are never summed.
                val hasFuel = old?.let { it.fuelKnownSubtotal != null || it.fuelCoveredKm != null || it.fuelCoveredMs != null || it.fuelDistanceMatchedAmount != null } == true
                val hasElectric = old?.let { it.electricKnownSubtotal != null || it.electricCoveredKm != null || it.electricCoveredMs != null || it.electricDistanceMatchedAmount != null } == true
                val hasEngine = old?.let { it.engineDistanceAmount != null || it.engineDistanceCoveredKm != null || it.engineDistanceCoveredMs != null || it.engineDistanceMatchedAmount != null } == true
                val evidence = if (old == null) incoming else incoming.copy(
                    fuelKnownSubtotal = if (hasFuel) old.fuelKnownSubtotal else incoming.fuelKnownSubtotal,
                    fuelCoveredKm = if (hasFuel) old.fuelCoveredKm else incoming.fuelCoveredKm,
                    fuelCoveredMs = if (hasFuel) old.fuelCoveredMs else incoming.fuelCoveredMs,
                    fuelMissingInterval = if (hasFuel) old.fuelMissingInterval else incoming.fuelMissingInterval,
                    fuelDistanceMatchedAmount = if (hasFuel) old.fuelDistanceMatchedAmount else incoming.fuelDistanceMatchedAmount,
                    electricKnownSubtotal = if (hasElectric) old.electricKnownSubtotal else incoming.electricKnownSubtotal,
                    electricCoveredKm = if (hasElectric) old.electricCoveredKm else incoming.electricCoveredKm,
                    electricCoveredMs = if (hasElectric) old.electricCoveredMs else incoming.electricCoveredMs,
                    electricMissingInterval = if (hasElectric) old.electricMissingInterval else incoming.electricMissingInterval,
                    electricDistanceMatchedAmount = if (hasElectric) old.electricDistanceMatchedAmount else incoming.electricDistanceMatchedAmount,
                    engineDistanceAmount = if (hasEngine) old.engineDistanceAmount else incoming.engineDistanceAmount,
                    engineDistanceCoveredKm = if (hasEngine) old.engineDistanceCoveredKm else incoming.engineDistanceCoveredKm,
                    engineDistanceCoveredMs = if (hasEngine) old.engineDistanceCoveredMs else incoming.engineDistanceCoveredMs,
                    engineDistanceProvenance = if (hasEngine) old.engineDistanceProvenance else incoming.engineDistanceProvenance,
                    engineDistanceMatchedAmount = if (hasEngine) old.engineDistanceMatchedAmount else incoming.engineDistanceMatchedAmount,
                    distanceKnownSubtotal = old.distanceKnownSubtotal ?: incoming.distanceKnownSubtotal,
                    distanceMissingInterval = if (old.distanceKnownSubtotal != null) old.distanceMissingInterval else incoming.distanceMissingInterval,
                    observedDurationMs = old.observedDurationMs ?: incoming.observedDurationMs,
                    durationMissingInterval = if (old.observedDurationMs != null) old.durationMissingInterval else incoming.durationMissingInterval,
                )
                db.tripDao().update(trip.copy(observedEvidence = evidence))
                fun complete(amount: Double?, missing: Boolean?, km: Double?, ms: Long?) = amount != null && amount.isFinite() && amount >= 0 && missing == false && ((km != null && km > 0) || (ms != null && ms > 0))
                val fuelComplete = (checkpoint.fuelOwningTripId == trip.id && trip.fuelLiters != null) || complete(evidence.fuelKnownSubtotal, evidence.fuelMissingInterval, evidence.fuelCoveredKm, evidence.fuelCoveredMs)
                val electricComplete = (checkpoint.electricOwningTripId == trip.id && trip.kwhConsumed != null) || complete(evidence.electricKnownSubtotal, evidence.electricMissingInterval, evidence.electricCoveredKm, evidence.electricCoveredMs)
                val engineComplete = trip.hevKm != null || (evidence.engineDistanceAmount != null && evidence.engineDistanceProvenance != null && evidence.engineDistanceProvenance != "unknown")
                val missing = (if (fuelComplete) 0L else 1L) or (if (electricComplete) 0L else 2L) or (if (engineComplete) 0L else 4L)
                db.usageCoverageGapDao().insert(UsageCoverageGapEntity(
                    id = UUID.randomUUID().toString(), profileId = checkpoint.profileId, driveId = checkpoint.driveId,
                    startTs = checkpoint.startTs, endTs = checkpoint.endTs!!, affectedMetrics = missing,
                    reason = "checkpoint_expired", legId = checkpoint.legId, relatedTripId = trip.id,
                    odometerStartKm = checkpoint.odometerStartKm, odometerEndKm = checkpoint.odometerEndKm,
                    odometerStartProvenance = checkpoint.odometerStartProvenance, odometerEndProvenance = checkpoint.odometerEndProvenance,
                ))
                db.usageCheckpointDao().delete(checkpoint.driveId, checkpoint.legId)
                continue
            }
            if (checkpoint.fuelOwningTripId != null || checkpoint.electricOwningTripId != null) continue
            val overlaps = trips.count {
                it.startTs < checkpoint.endTs!! && (it.endTs == null || it.endTs > checkpoint.startTs)
            }
            // A single candidate may be bindable; preserve its evidence until the
            // bound-checkpoint transfer is available. Multiple candidates are ambiguous.
            val duplicateNativeCandidates = checkpoint.recordingSource.equals("native", true) && trips.count {
                it.source == "native_polling" && it.startTs == checkpoint.startTs && it.endTs != null &&
                    it.usageDriveId == null && it.usageLegId == null
            } > 1
            if (overlaps > 0 && !duplicateNativeCandidates) continue
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity(
                id = UUID.randomUUID().toString(), profileId = checkpoint.profileId, driveId = checkpoint.driveId,
                startTs = checkpoint.startTs, endTs = checkpoint.endTs!!, affectedMetrics = 7,
                reason = "checkpoint_expired", legId = checkpoint.legId,
                odometerStartKm = checkpoint.odometerStartKm, odometerEndKm = checkpoint.odometerEndKm,
                odometerStartProvenance = checkpoint.odometerStartProvenance,
                odometerEndProvenance = checkpoint.odometerEndProvenance,
            ))
            db.usageCheckpointDao().delete(checkpoint.driveId, checkpoint.legId)
        }
    }

    private companion object { const val RETENTION_MS = 48 * 60 * 60 * 1000L }
}
