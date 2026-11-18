package com.bydmate.app.data.local.entity

import androidx.room.*

@Entity(tableName = "usage_coverage_gaps", indices = [Index(value = ["drive_id"]), Index(value = ["start_ts"]), Index(value = ["end_ts"])])
data class UsageCoverageGapEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "profile_id") val profileId: String?,
    @ColumnInfo(name = "drive_id") val driveId: String,
    @ColumnInfo(name = "start_ts") val startTs: Long,
    @ColumnInfo(name = "end_ts") val endTs: Long,
    @ColumnInfo(name = "affected_metrics") val affectedMetrics: Long,
    @ColumnInfo(name = "reason") val reason: String,
    @ColumnInfo(name = "related_trip_id") val relatedTripId: Long? = null,
    @ColumnInfo(name = "leg_id") val legId: String? = null,
)
