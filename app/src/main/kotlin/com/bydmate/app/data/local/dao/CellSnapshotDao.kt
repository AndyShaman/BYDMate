package com.bydmate.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.bydmate.app.data.local.entity.CellSnapshotEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface CellSnapshotDao {
    @Insert
    suspend fun insert(snapshot: CellSnapshotEntity): Long

    @Query("SELECT * FROM cell_snapshots ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 30): List<CellSnapshotEntity>

    @Query("SELECT * FROM cell_snapshots WHERE honest = 1 ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentHonest(limit: Int = 14): List<CellSnapshotEntity>

    @Query("SELECT * FROM cell_snapshots WHERE day_key = :dayKey ORDER BY timestamp ASC")
    suspend fun getForDay(dayKey: String): List<CellSnapshotEntity>

    @Query("SELECT * FROM cell_snapshots WHERE honest = 1 ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecentHonest(limit: Int = 14): Flow<List<CellSnapshotEntity>>
}
