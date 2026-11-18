package com.bydmate.app.data.local.dao
import androidx.room.*
import com.bydmate.app.data.local.entity.UsageCoverageGapEntity
@Dao
interface UsageCoverageGapDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(gap: UsageCoverageGapEntity): Long
    @Query("SELECT * FROM usage_coverage_gaps WHERE drive_id = :driveId ORDER BY start_ts, id") suspend fun forDrive(driveId: String): List<UsageCoverageGapEntity>
    @Query("DELETE FROM usage_coverage_gaps WHERE id = :id AND start_ts = :start AND end_ts = :end") suspend fun deleteExact(id: String, start: Long, end: Long): Int
}
