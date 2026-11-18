package com.bydmate.app.data.local.dao
import androidx.room.*
import com.bydmate.app.data.local.entity.UsageCoverageGapEntity
@Dao
interface UsageCoverageGapDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(gap: UsageCoverageGapEntity): Long
    @Query("SELECT * FROM usage_coverage_gaps WHERE drive_id = :driveId ORDER BY start_ts, id") suspend fun forDrive(driveId: String): List<UsageCoverageGapEntity>
    @Query("SELECT * FROM usage_coverage_gaps") suspend fun all(): List<UsageCoverageGapEntity>
    @Query("UPDATE usage_coverage_gaps SET affected_metrics = :mask WHERE id = :id") suspend fun updateMask(id: String, mask: Long): Int
    @Query("UPDATE usage_coverage_gaps SET reason = 'trip_deleted', affected_metrics = 0 WHERE id = :id AND reason = 'checkpoint_expired'") suspend fun markDeleted(id: String): Int
    @Query("DELETE FROM usage_coverage_gaps WHERE id = :id AND start_ts = :start AND end_ts = :end") suspend fun deleteExact(id: String, start: Long, end: Long): Int
}
