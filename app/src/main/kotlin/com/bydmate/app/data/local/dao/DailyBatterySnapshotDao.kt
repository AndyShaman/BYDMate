package com.bydmate.app.data.local.dao

import androidx.room.Dao
import androidx.room.Query
import com.bydmate.app.data.local.entity.BatterySnapshotEntity

/**
 * The daily rows of battery_snapshots (no charge behind them: charge_id null, kwh_charged 0).
 * A DAO of its own rather than new members of [BatterySnapshotDao]: that interface is implemented
 * by hand in many unit tests, and an abstract Room query there would break every one of them.
 * Rows are inserted through [BatterySnapshotDao.insert].
 */
@Dao
interface DailyBatterySnapshotDao {
    /** The day's row: the newest charge-less row in [startMs, endMs). */
    @Query(
        "SELECT * FROM battery_snapshots WHERE charge_id IS NULL AND kwh_charged = 0 " +
            "AND timestamp >= :startMs AND timestamp < :endMs ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun getDailyBetween(startMs: Long, endMs: Long): BatterySnapshotEntity?

    @Query(
        "UPDATE battery_snapshots SET voltage_12v = :voltage12v, soh_percent = :sohPercent, " +
            "odometer_km = :odometerKm, ext_temp = :extTemp WHERE id = :id"
    )
    suspend fun updateDaily(id: Long, voltage12v: Double?, sohPercent: Double?, odometerKm: Double?, extTemp: Int?)

    @Query("SELECT * FROM battery_snapshots WHERE voltage_12v IS NOT NULL ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentWith12v(limit: Int): List<BatterySnapshotEntity>

    /** Most recent valid SoH (%) in `[50.0, 100.0]`, reading backwards via `index_battery_snapshots_timestamp`. */
    @Query(
        "SELECT soh_percent FROM battery_snapshots " +
            "WHERE soh_percent >= 50.0 AND soh_percent <= 100.0 " +
            "ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun getLastValidSoh(): Double?

    /** Most recent non-null SoH (%) recorded in `[from, to]`. */
    @Query(
        "SELECT soh_percent FROM battery_snapshots " +
            "WHERE timestamp >= :from AND timestamp <= :to AND soh_percent IS NOT NULL " +
            "ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun getLatestSohInRange(from: Long, to: Long): Double?
}
