package com.bydmate.app.data.local.dao
import androidx.room.*
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
@Dao
interface UsageCheckpointDao {
    @Upsert suspend fun upsert(checkpoint: UsageCheckpointEntity)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertOpenUnchecked(checkpoint: UsageCheckpointEntity)
    @Query("SELECT COUNT(*) FROM usage_coverage_gaps WHERE drive_id = :driveId AND leg_id = :legId AND reason IN ('checkpoint_expired', 'trip_deleted')")
    suspend fun expiredCount(driveId: String, legId: String): Int
    @Transaction suspend fun insertOpen(checkpoint: UsageCheckpointEntity) {
        if (expiredCount(checkpoint.driveId, checkpoint.legId) == 0) insertOpenUnchecked(checkpoint)
    }
    /** Merge observations with ownership from the same transaction; never revive a retired row. */
    @Transaction suspend fun updateObservation(checkpoint: UsageCheckpointEntity): Boolean =
        mergeActive(checkpoint, false)
    @Transaction suspend fun closeObservation(checkpoint: UsageCheckpointEntity): Boolean =
        mergeActive(checkpoint, true)
    /** False means the caller's cumulative branch is stale and must be reloaded. */
    @Transaction suspend fun mergeActive(checkpoint: UsageCheckpointEntity, terminal: Boolean): Boolean {
        val current = get(checkpoint.driveId, checkpoint.legId) ?: return false
        if (!current.status.equals("ACTIVE", ignoreCase = true)) return false
        if (checkpoint.installationId != current.installationId || checkpoint.profileId != current.profileId ||
            checkpoint.generation < current.generation || checkpoint.frameRevision < current.frameRevision) return false
        if (checkpoint.frameRevision > current.frameRevision && checkpoint.frameWriterId != current.frameWriterId &&
            (checkpoint.frameBaseRevision != current.frameRevision || checkpoint.frameBaseWriterId != current.frameWriterId)) return false
        val merged = checkpoint.copy(
            status = current.status, endTs = current.endTs,
            fuelOwnership = current.fuelOwnership, fuelOwningTripId = current.fuelOwningTripId,
            electricOwnership = current.electricOwnership, electricOwningTripId = current.electricOwningTripId,
        )
        val factual = merged.copy(freshRpmCount = current.freshRpmCount, freshFuelCount = current.freshFuelCount,
            freshSocCount = current.freshSocCount, freshHevCount = current.freshHevCount,
            samplingGapCount = current.samplingGapCount, rejectionCountsJson = current.rejectionCountsJson,
            lastRejectionReason = current.lastRejectionReason)
        if (current.frameRevision > 0 && checkpoint.frameRevision == current.frameRevision && factual != current) {
            if (!terminal || checkpoint.frameWriterId != current.frameWriterId || checkpoint.generation != current.generation) return false
            upsert(current.copy(status = checkpoint.status, endTs = checkpoint.endTs))
            return true
        }
        upsert(merged.copy(status = if (terminal) checkpoint.status else current.status,
            endTs = if (terminal) checkpoint.endTs else current.endTs))
        return true
    }
    @Query("SELECT * FROM usage_checkpoints") suspend fun all(): List<UsageCheckpointEntity>
    @Query("SELECT * FROM usage_checkpoints WHERE drive_id = :driveId AND leg_id = :legId") suspend fun get(driveId: String, legId: String): UsageCheckpointEntity?
    @Query("SELECT * FROM usage_checkpoints WHERE installation_id = :installationId AND start_ts = :startTs AND end_ts IS NULL LIMIT 2")
    suspend fun findOpenForInstallationAndStart(installationId: String, startTs: Long): List<UsageCheckpointEntity>
    @Query("SELECT * FROM usage_checkpoints WHERE installation_id = :installationId AND start_ts = :startTs AND recording_source = 'native' AND end_ts IS NULL AND UPPER(status) = 'ACTIVE' LIMIT 2")
    suspend fun findNativeOpenForInstallationAndStart(installationId: String, startTs: Long): List<UsageCheckpointEntity>
    @Query("SELECT * FROM usage_checkpoints WHERE installation_id = :installationId AND start_ts = :startTs AND recording_source = 'native' AND UPPER(status) NOT IN ('SUPPRESSED', 'ABANDONED') LIMIT 2")
    suspend fun findForInstallationAndStart(installationId: String, startTs: Long): List<UsageCheckpointEntity>
    @Query("SELECT * FROM usage_checkpoints WHERE installation_id = :installationId AND start_ts = :startTs AND recording_source = 'native' AND UPPER(status) IN ('ACTIVE', 'CLOSED') LIMIT 2")
    suspend fun findPriorNativeForInstallationAndStart(installationId: String, startTs: Long): List<UsageCheckpointEntity>
    @Query("SELECT * FROM usage_checkpoints WHERE installation_id = :installationId AND UPPER(status) = 'CLOSED' AND end_ts IS NOT NULL AND recording_source IN ('native', 'passive') AND start_ts BETWEEN :from AND :to")
    suspend fun findClosedForImport(installationId: String, from: Long, to: Long): List<UsageCheckpointEntity>
    @Query("SELECT * FROM usage_checkpoints WHERE installation_id = :installationId AND drive_id = :driveId AND UPPER(status) IN ('ACTIVE', 'CLOSED') ORDER BY start_ts, leg_id")
    suspend fun forDrive(installationId: String, driveId: String): List<UsageCheckpointEntity>
    @Query("UPDATE usage_checkpoints SET status = 'SUPPRESSED' WHERE drive_id = :driveId AND leg_id = :legId")
    suspend fun suppress(driveId: String, legId: String): Int
    @Query("SELECT * FROM usage_checkpoints WHERE UPPER(status) = 'CLOSED' AND end_ts IS NOT NULL AND end_ts <= :cutoff AND end_ts > start_ts AND fuel_owning_trip_id IS NULL AND electric_owning_trip_id IS NULL")
    suspend fun unownedClosedBefore(cutoff: Long): List<UsageCheckpointEntity>
    @Query("SELECT * FROM usage_checkpoints WHERE UPPER(status) = 'CLOSED' AND end_ts IS NOT NULL AND end_ts <= :cutoff AND end_ts > start_ts")
    suspend fun closedBefore(cutoff: Long): List<UsageCheckpointEntity>
    @Query("DELETE FROM usage_checkpoints WHERE drive_id = :driveId AND leg_id = :legId") suspend fun delete(driveId: String, legId: String)
}
