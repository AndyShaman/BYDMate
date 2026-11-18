package com.bydmate.app.data.usage

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.UsageCoverageGapEntity
import com.bydmate.app.data.trips.TripSource
import kotlin.math.abs

/** Resolve only proven full counter boundaries. Attribution comes from the caller's confirmed context. */
class UsageGapResolver(private val db: AppDatabase) {
    suspend fun resolve(tripId: Long, installationId: String?, confirmedProfileId: String?) = db.withTransaction {
        val trip = db.tripDao().getById(tripId) ?: return@withTransaction
        if (trip.endTs == null || trip.endTs <= trip.startTs) return@withTransaction
        val gaps = db.usageCoverageGapDao().all().filter { it.reason == "checkpoint_expired" }
        val trips = db.tripDao().getAllSnapshot()
        fun matches(row: TripEntity, gap: UsageCoverageGapEntity): Boolean {
            val end = row.endTs ?: return false
            if (end <= row.startTs || gap.endTs <= gap.startTs) return false
            if (gap.recordingSource?.lowercase() !in setOf("native", "passive") || gap.installationId == null) return false
            if (installationId == null || installationId != gap.installationId) return false
            if (gap.profileId != null && gap.profileId != confirmedProfileId) return false
            if (row.source == TripSource.NATIVE_POLLING && !gap.recordingSource.equals("native", true)) return false
            if (row.source != TripSource.NATIVE_POLLING && row.source != TripSource.ENERGYDATA) return false
            if (row.usageDriveId != null || row.usageLegId != null) {
                return row.usageDriveId == gap.driveId && row.usageLegId == gap.legId &&
                    row.startTs == gap.startTs && end == gap.endTs &&
                    (gap.relatedTripId == null || gap.relatedTripId == row.id)
            }
            if (row.source == TripSource.NATIVE_POLLING) return gap.recordingSource.equals("native", true) &&
                row.startTs == gap.startTs && end == gap.endTs
            if (row.source != TripSource.ENERGYDATA || gap.profileId == null || confirmedProfileId != gap.profileId) return false
            fun observed(a: Double?, ap: String?, b: Double?, bp: String?) =
                ap == "observed" && bp == "observed" && a != null && b != null && a.isFinite() && b.isFinite() && abs(a - b) <= 1.0
            return abs(row.startTs - gap.startTs) <= 90_000 && abs(end - gap.endTs) <= 90_000 &&
                observed(row.odometerStartKm, row.odometerStartProvenance, gap.odometerStartKm, gap.odometerStartProvenance) &&
                observed(row.odometerEndKm, row.odometerEndProvenance, gap.odometerEndKm, gap.odometerEndProvenance)
        }
        val gap = gaps.filter { matches(trip, it) }.singleOrNull() ?: return@withTransaction
        if (trips.count { matches(it, gap) } != 1) return@withTransaction
        fun counter(value: Double?, start: Double?, end: Double?): Boolean =
            value != null && start != null && end != null && value.isFinite() && start.isFinite() && end.isFinite() &&
                value >= 0 && start >= 0 && end >= start && abs((end - start) - value) < 0.000001
        var mask = gap.affectedMetrics
        if (counter(trip.fuelLiters, trip.fuelTotalStart, trip.fuelTotalEnd)) mask = mask and 1L.inv()
        if (counter(trip.hevKm, trip.mileageHevStart, trip.mileageHevEnd)) mask = mask and 4L.inv()
        if (mask != gap.affectedMetrics) db.usageCoverageGapDao().updateMask(gap.id, mask)
    }
}

/** Only an explicitly confirmed profile for this installation can attribute late evidence. */
internal suspend fun resolveConfirmedGap(db: AppDatabase, tripId: Long, installationId: String) {
    val profile = com.bydmate.app.data.repository.UsageProfileRepository(db).get()
    if (profile?.confirmed == true && profile.installationId == installationId) {
        UsageGapResolver(db).resolve(tripId, installationId, profile.id)
    }
}

/** A queued close can run after expiry; retry only finalized rows near that leg. */
internal suspend fun retryConfirmedGapsForLeg(
    db: AppDatabase, checkpoint: com.bydmate.app.data.local.entity.UsageCheckpointEntity, installationId: String,
) {
    val end = checkpoint.endTs ?: return
    if (checkpoint.installationId != installationId) return
    for (trip in db.tripDao().getAllSnapshot()) {
        val tripEnd = trip.endTs ?: continue
        val bound = trip.usageDriveId == checkpoint.driveId && trip.usageLegId == checkpoint.legId
        val near = kotlin.math.abs(trip.startTs - checkpoint.startTs) <= 90_000 && kotlin.math.abs(tripEnd - end) <= 90_000
        if (bound || near) resolveConfirmedGap(db, trip.id, installationId)
    }
}
