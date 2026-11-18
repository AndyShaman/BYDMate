package com.bydmate.app.data.local.dao

import androidx.room.*
import com.bydmate.app.data.local.entity.DrivingUsageWindowEntity

@Dao
abstract class DrivingUsageWindowDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertUnchecked(window: DrivingUsageWindowEntity): Long

    @Query("SELECT COUNT(*) FROM driving_usage_windows WHERE profile_id = :profileId AND drive_id = :driveId AND source = :source AND start_ts < :end AND end_ts > :start")
    protected abstract suspend fun overlapCount(profileId: String, driveId: String, source: String, start: Long, end: Long): Int

    @Transaction
    open suspend fun insert(window: DrivingUsageWindowEntity): Boolean {
        require(window.startTs < window.endTs)
        if (overlapCount(window.profileId, window.driveId, window.source, window.startTs, window.endTs) != 0) return false
        return insertUnchecked(window) != -1L
    }

    @Query("SELECT * FROM driving_usage_windows ORDER BY end_ts, id")
    abstract suspend fun all(): List<DrivingUsageWindowEntity>
    @Query("UPDATE driving_usage_windows SET drive_completed = 1 WHERE profile_id = :profileId AND drive_id = :driveId")
    abstract suspend fun markDriveCompleted(profileId: String, driveId: String): Int
    @Query("DELETE FROM driving_usage_windows WHERE end_ts < :cutoff")
    protected abstract suspend fun deleteOlderThan(cutoff: Long)
    @Query("DELETE FROM driving_usage_windows WHERE id IN (SELECT id FROM driving_usage_windows ORDER BY end_ts DESC, id DESC LIMIT -1 OFFSET :maxRows)")
    protected abstract suspend fun trim(maxRows: Int)
    @Query("DELETE FROM driving_usage_windows")
    abstract suspend fun deleteAll()
    @Transaction
    open suspend fun retain(cutoff: Long, maxRows: Int = 2000) { require(maxRows >= 0); deleteOlderThan(cutoff); trim(maxRows) }
}
