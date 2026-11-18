package com.bydmate.app.data.usage

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.UsageCoverageGapEntity
import java.util.UUID

/** Retire only empty, unowned checkpoints until measured subtotals can be transferred safely. */
class UsageExpiry(private val db: AppDatabase) {
    suspend fun expire(now: Long) = db.withTransaction {
        val cutoff = if (now < Long.MIN_VALUE + RETENTION_MS) Long.MIN_VALUE else now - RETENTION_MS
        for (checkpoint in db.usageCheckpointDao().emptyClosedBefore(cutoff)) {
            if (db.tripDao().getAllSnapshot().any {
                    (it.usageDriveId == checkpoint.driveId && it.usageLegId == checkpoint.legId) ||
                        (it.startTs < checkpoint.endTs!! && (it.endTs == null || it.endTs > checkpoint.startTs))
                }) continue
            db.usageCoverageGapDao().insert(UsageCoverageGapEntity(
                id = UUID.randomUUID().toString(), profileId = checkpoint.profileId, driveId = checkpoint.driveId,
                startTs = checkpoint.startTs, endTs = checkpoint.endTs!!, affectedMetrics = 7,
                reason = "checkpoint_expired", legId = checkpoint.legId,
            ))
            db.usageCheckpointDao().delete(checkpoint.driveId, checkpoint.legId)
        }
    }

    private companion object { const val RETENTION_MS = 48 * 60 * 60 * 1000L }
}
