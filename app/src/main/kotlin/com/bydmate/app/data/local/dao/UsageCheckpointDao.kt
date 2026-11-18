package com.bydmate.app.data.local.dao
import androidx.room.*
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
@Dao
interface UsageCheckpointDao {
    @Upsert suspend fun upsert(checkpoint: UsageCheckpointEntity)
    @Query("SELECT * FROM usage_checkpoints WHERE drive_id = :driveId AND leg_id = :legId") suspend fun get(driveId: String, legId: String): UsageCheckpointEntity?
    @Query("DELETE FROM usage_checkpoints WHERE drive_id = :driveId AND leg_id = :legId") suspend fun delete(driveId: String, legId: String)
}
