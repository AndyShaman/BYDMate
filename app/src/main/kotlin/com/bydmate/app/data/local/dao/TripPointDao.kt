package com.bydmate.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.bydmate.app.data.local.entity.TripPointEntity

data class UnattachedPointRange(
    val minTs: Long?,
    val maxTs: Long?,
)

@Dao
interface TripPointDao {
    @Insert
    suspend fun insertAll(points: List<TripPointEntity>)

    @Query("SELECT * FROM trip_points WHERE trip_id = :tripId ORDER BY timestamp ASC")
    suspend fun getByTripId(tripId: Long): List<TripPointEntity>

    @Query("SELECT COUNT(*) FROM trip_points")
    suspend fun getCount(): Int

    /** Timestamp bounds of unattached GPS points (trip_id = 0), or null min/max when none exist. */
    @Query(
        "SELECT (SELECT MIN(timestamp) FROM trip_points WHERE trip_id = 0) AS minTs, " +
            "(SELECT MAX(timestamp) FROM trip_points WHERE trip_id = 0) AS maxTs"
    )
    suspend fun unattachedRange(): UnattachedPointRange?

    /** Sorted timestamps of unattached GPS points (trip_id = 0), served from the covering index. */
    @Query("SELECT timestamp FROM trip_points WHERE trip_id = 0 ORDER BY timestamp ASC")
    suspend fun getUnattachedTimestamps(): List<Long>

    /**
     * Delete old points keeping every Nth one per trip.
     * Points older than [cutoff] are thinned to ~1 per [intervalMs].
     */
    @Query("""
        DELETE FROM trip_points
        WHERE timestamp < :cutoff
        AND id NOT IN (
            SELECT MIN(id) FROM trip_points
            WHERE timestamp < :cutoff
            GROUP BY trip_id, (timestamp / :intervalMs)
        )
    """)
    suspend fun thinOldPoints(cutoff: Long, intervalMs: Long): Int

    /**
     * Delete old points within `[fromTs, cutoffTs)`, keeping ~1 point per [intervalMs] per trip.
     * Uses `index_trip_points_timestamp` to bound work to the newly eligible window.
     */
    @Query("""
        DELETE FROM trip_points
        WHERE timestamp >= :fromTs AND timestamp < :cutoffTs
        AND id NOT IN (
            SELECT MIN(id) FROM trip_points
            WHERE timestamp >= :fromTs AND timestamp < :cutoffTs
            GROUP BY trip_id, (timestamp / :intervalMs)
        )
    """)
    suspend fun thinOldPointsInRange(fromTs: Long, cutoffTs: Long, intervalMs: Long): Int

    @Query("UPDATE trip_points SET trip_id = :tripId WHERE timestamp BETWEEN :from AND :to AND trip_id = 0")
    suspend fun attachToTrip(tripId: Long, from: Long, to: Long): Int

    @Query("DELETE FROM trip_points WHERE trip_id = :tripId")
    suspend fun deleteByTripId(tripId: Long): Int
}
