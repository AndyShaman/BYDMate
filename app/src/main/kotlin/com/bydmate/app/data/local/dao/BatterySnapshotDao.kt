package com.bydmate.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull

@Dao
interface BatterySnapshotDao {
    @Insert
    suspend fun insert(snapshot: BatterySnapshotEntity): Long

    @Query("SELECT * FROM battery_snapshots ORDER BY timestamp DESC")
    fun getAll(): Flow<List<BatterySnapshotEntity>>

    @Query("SELECT * FROM battery_snapshots ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLast(): BatterySnapshotEntity?

    /**
     * Most recent valid SoH (%) in [50.0..100.0], skipping newer null or out-of-range snapshots.
     * Implemented as a default interface method delegating to [getAll]/[getLast] so existing
     * manual test stubs keep compiling without changes while Room queries inspect newest-first rows.
     */
    suspend fun getLastValidSoh(): Double? =
        getAll().firstOrNull()?.firstOrNull {
            val soh = it.sohPercent
            soh != null && soh in 50.0..100.0
        }?.sohPercent ?: getLast()?.sohPercent?.takeIf { it in 50.0..100.0 }
}
