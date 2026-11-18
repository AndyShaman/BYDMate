package com.bydmate.app.data.local.entity

import androidx.room.*

@Entity(tableName = "driving_usage_windows", indices = [Index(value = ["drive_id"]), Index(value = ["start_ts"]), Index(value = ["end_ts"]), Index(value = ["profile_id", "drive_id", "source", "start_ts", "end_ts"], unique = true)])
data class DrivingUsageWindowEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "profile_id") val profileId: String,
    @ColumnInfo(name = "drive_id") val driveId: String,
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "start_ts") val startTs: Long,
    @ColumnInfo(name = "end_ts") val endTs: Long,
    @ColumnInfo(name = "start_monotonic_ms") val startMonotonicMs: Long? = null,
    @ColumnInfo(name = "end_monotonic_ms") val endMonotonicMs: Long? = null,
    @ColumnInfo(name = "observation_run_id") val observationRunId: String? = null,
    @ColumnInfo(name = "distance_km") val distanceKm: Double,
    @ColumnInfo(name = "observed_ms") val observedMs: Long,
    @ColumnInfo(name = "low_km") val lowKm: Double,
    @ColumnInfo(name = "medium_km") val mediumKm: Double,
    @ColumnInfo(name = "high_km") val highKm: Double,
    @ColumnInfo(name = "stationary_ms") val stationaryMs: Long,
    @ColumnInfo(name = "moving_ms") val movingMs: Long,
    @ColumnInfo(name = "mean_moving_speed_kmh") val meanMovingSpeedKmh: Double? = null,
    @ColumnInfo(name = "temperature_sum_c_ms") val temperatureSumCMs: Double? = null,
    @ColumnInfo(name = "temperature_ms") val temperatureMs: Long,
    @ColumnInfo(name = "soc_start") val socStart: Int? = null,
    @ColumnInfo(name = "soc_end") val socEnd: Int? = null,
    @ColumnInfo(name = "min_soc") val minSoc: Int? = null,
    @ColumnInfo(name = "max_soc") val maxSoc: Int? = null,
    @ColumnInfo(name = "drive_completed", defaultValue = "0") val driveCompleted: Boolean = false,
    @ColumnInfo(name = "fuel_liters") val fuelLiters: Double? = null,
    @ColumnInfo(name = "electric_kwh") val electricKwh: Double? = null,
    @ColumnInfo(name = "energy_provenance") val energyProvenance: String,
    @ColumnInfo(name = "quality_flags") val qualityFlags: Long,
    @ColumnInfo(name = "policy_version") val policyVersion: Int,
)
