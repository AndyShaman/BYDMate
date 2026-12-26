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
    @Query("SELECT MIN(timestamp) AS minTs, MAX(timestamp) AS maxTs FROM trip_points WHERE trip_id = 0")
    suspend fun unattachedRange(): UnattachedPointRange?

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

    @Query("UPDATE trip_points SET trip_id = :tripId WHERE timestamp BETWEEN :from AND :to AND trip_id = 0")
    suspend fun attachToTrip(tripId: Long, from: Long, to: Long): Int

    @Query("DELETE FROM trip_points WHERE trip_id = :tripId")
    suspend fun deleteByTripId(tripId: Long): Int
}
