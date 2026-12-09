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
        if (suppressedOverlapCount(window.driveId, window.startTs, window.endTs) != 0 ||
            deletedOverlapCount(window.driveId, window.startTs, window.endTs) != 0) return false
        if (overlapCount(window.profileId, window.driveId, window.source, window.startTs, window.endTs) != 0) return false
        return insertUnchecked(window) != -1L
    }

    @Query("SELECT COUNT(*) FROM usage_checkpoints WHERE drive_id = :driveId AND UPPER(status) = 'SUPPRESSED' AND start_ts < :end AND COALESCE(end_ts, 9223372036854775807) > :start")
    protected abstract suspend fun suppressedOverlapCount(driveId: String, start: Long, end: Long): Int
    @Query("SELECT COUNT(*) FROM usage_coverage_gaps WHERE drive_id = :driveId AND reason = 'trip_deleted' AND start_ts < :end AND end_ts > :start")
    protected abstract suspend fun deletedOverlapCount(driveId: String, start: Long, end: Long): Int
    @Query("""DELETE FROM driving_usage_windows WHERE drive_id = :driveId AND start_ts < :end AND end_ts > :start
        AND NOT EXISTS (SELECT 1 FROM usage_checkpoints c WHERE c.drive_id = :driveId AND c.leg_id != :legId
            AND c.start_ts < driving_usage_windows.end_ts AND COALESCE(c.end_ts, 9223372036854775807) > driving_usage_windows.start_ts)
        AND NOT EXISTS (SELECT 1 FROM usage_coverage_gaps g WHERE g.drive_id = :driveId AND g.leg_id != :legId
            AND g.start_ts < driving_usage_windows.end_ts AND g.end_ts > driving_usage_windows.start_ts)""")
    abstract suspend fun deleteOverlapping(driveId: String, legId: String, start: Long, end: Long): Int

    @Query("""SELECT * FROM driving_usage_windows w WHERE NOT EXISTS (
        SELECT 1 FROM usage_checkpoints c WHERE c.drive_id = w.drive_id AND UPPER(c.status) = 'SUPPRESSED'
            AND c.start_ts < w.end_ts AND COALESCE(c.end_ts, 9223372036854775807) > w.start_ts)
        AND NOT EXISTS (SELECT 1 FROM usage_coverage_gaps g WHERE g.drive_id = w.drive_id AND g.reason = 'trip_deleted'
            AND g.start_ts < w.end_ts AND g.end_ts > w.start_ts)
        ORDER BY end_ts, id""")
    abstract suspend fun all(): List<DrivingUsageWindowEntity>
    @Query("""SELECT * FROM driving_usage_windows w WHERE w.profile_id = :profileId AND w.drive_id = :driveId AND w.drive_completed = 1
        AND NOT EXISTS (SELECT 1 FROM usage_checkpoints c WHERE c.drive_id = w.drive_id AND UPPER(c.status) = 'SUPPRESSED'
            AND c.start_ts < w.end_ts AND COALESCE(c.end_ts, 9223372036854775807) > w.start_ts)
        AND NOT EXISTS (SELECT 1 FROM usage_coverage_gaps g WHERE g.drive_id = w.drive_id AND g.reason = 'trip_deleted'
            AND g.start_ts < w.end_ts AND g.end_ts > w.start_ts)
        ORDER BY end_ts, id""")
    abstract suspend fun completedForDrive(profileId: String, driveId: String): List<DrivingUsageWindowEntity>
    @Query("SELECT id FROM driving_usage_windows")
    abstract suspend fun allIds(): List<String>
    @Query("SELECT source, drive_completed AS completed, COUNT(*) AS count, MAX(end_ts) AS latestEndTs FROM driving_usage_windows WHERE profile_id = :profileId GROUP BY source, drive_completed")
    abstract suspend fun windowCounts(profileId: String): List<UsageWindowCount>
    @Query("UPDATE driving_usage_windows SET drive_completed = 1 WHERE profile_id = :profileId AND drive_id = :driveId")
    abstract suspend fun markDriveCompleted(profileId: String, driveId: String): Int
    @Query("DELETE FROM driving_usage_windows WHERE end_ts < :cutoff")
    protected abstract suspend fun deleteOlderThan(cutoff: Long)
    @Query("DELETE FROM driving_usage_windows WHERE id IN (SELECT id FROM driving_usage_windows ORDER BY end_ts DESC, id ASC LIMIT -1 OFFSET :maxRows)")
    protected abstract suspend fun trim(maxRows: Int)
    @Query("SELECT EXISTS(SELECT 1 FROM driving_usage_windows WHERE profile_id = :profileId)")
    abstract suspend fun hasProfile(profileId: String): Boolean

    @Query("UPDATE driving_usage_windows SET profile_id = :newId WHERE profile_id = :previousId AND drive_completed = 1")
    abstract suspend fun rebindCompleted(previousId: String, newId: String)

    @Query("DELETE FROM driving_usage_windows")
    abstract suspend fun deleteAll()
    @Transaction
    open suspend fun retain(cutoff: Long, maxRows: Int = 2000) { require(maxRows >= 0); deleteOlderThan(cutoff); trim(maxRows) }
}

data class UsageWindowCount(val source: String, val completed: Boolean, val count: Int, val latestEndTs: Long?)
