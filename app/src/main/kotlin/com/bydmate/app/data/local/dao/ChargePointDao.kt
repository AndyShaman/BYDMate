package com.bydmate.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.bydmate.app.data.local.entity.ChargePointEntity

@Dao
interface ChargePointDao {
    @Insert
    suspend fun insertAll(points: List<ChargePointEntity>)

    @Query("SELECT COUNT(*) FROM charge_points")
    suspend fun getCount(): Int

    @Query("""
        DELETE FROM charge_points
        WHERE timestamp < :cutoff
        AND id NOT IN (
            SELECT MIN(id) FROM charge_points
            WHERE timestamp < :cutoff
            GROUP BY charge_id, (timestamp / :intervalMs)
        )
    """)
    suspend fun thinOldPoints(cutoff: Long, intervalMs: Long): Int

    /**
     * Delete old points within `[fromTs, cutoffTs)`, keeping ~1 point per [intervalMs] per charge.
     * Uses `index_charge_points_timestamp` to bound work to the newly eligible window.
     */
    @Query("""
        DELETE FROM charge_points
        WHERE timestamp >= :fromTs AND timestamp < :cutoffTs
        AND id NOT IN (
            SELECT MIN(id) FROM charge_points
            WHERE timestamp >= :fromTs AND timestamp < :cutoffTs
            GROUP BY charge_id, (timestamp / :intervalMs)
        )
    """)
    suspend fun thinOldPointsInRange(fromTs: Long, cutoffTs: Long, intervalMs: Long): Int
}
