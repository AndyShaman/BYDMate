package com.bydmate.app.data.usage

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.UsageCoverageGapEntity
import java.util.UUID

/** Retire unmatched checkpoints as explicit unknown coverage. */
class UsageExpiry(private val db: AppDatabase) {
    suspend fun expire(now: Long) = db.withTransaction {
        val cutoff = if (now < Long.MIN_VALUE + RETENTION_MS) Long.MIN_VALUE else now - RETENTION_MS
        for (checkpoint in db.usageCheckpointDao().unownedClosedBefore(cutoff)) {
            val trips = db.tripDao().getAllSnapshot()
            if (trips.any { it.usageDriveId == checkpoint.driveId && it.usageLegId == checkpoint.legId }) continue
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
