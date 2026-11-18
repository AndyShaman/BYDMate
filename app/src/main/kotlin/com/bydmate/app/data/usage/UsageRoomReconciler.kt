package com.bydmate.app.data.usage

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.UsageCheckpointEntity

/** A coherent view of the exact bound row and checkpoint after the ownership decision. */
data class UsageRoomBinding(val trip: TripEntity, val checkpoint: UsageCheckpointEntity)

/** Reconciles explicit native identities only. Imported matching is handled separately. */
class UsageRoomReconciler(private val db: AppDatabase) {
    suspend fun reconcileTrip(tripId: Long, installationId: String): UsageRoomBinding? = db.withTransaction {
        val trip = db.tripDao().getById(tripId) ?: return@withTransaction null
        val drive = trip.usageDriveId ?: return@withTransaction null
        val leg = trip.usageLegId ?: return@withTransaction null
        val dao = db.usageCheckpointDao()
        val checkpoint = dao.get(drive, leg) ?: return@withTransaction null
        if (checkpoint.installationId != installationId || !checkpoint.recordingSource.equals("native", true) ||
            checkpoint.status.uppercase() !in setOf("ACTIVE", "CLOSED", "PENDING")) return@withTransaction null
        fun covered(amount: Double?, km: Double?, ms: Long?): Boolean =
            amount != null && amount.isFinite() && amount >= 0 &&
                (km == null || km.isFinite() && km >= 0) && (ms == null || ms >= 0) &&
                ((km != null && km > 0) || (ms != null && ms > 0))
        val fuel = covered(trip.fuelLiters, trip.fuelCoveredKm, trip.fuelCoveredMs) &&
            (checkpoint.fuelOwningTripId == null || checkpoint.fuelOwningTripId == trip.id)
        val electric = covered(trip.kwhConsumed, trip.electricCoveredKm, trip.electricCoveredMs) &&
            (checkpoint.electricOwningTripId == null || checkpoint.electricOwningTripId == trip.id)
        val updated = checkpoint.copy(
            fuelOwnership = if (fuel) "TRIP" else checkpoint.fuelOwnership,
            fuelOwningTripId = if (fuel) trip.id else checkpoint.fuelOwningTripId,
            electricOwnership = if (electric) "TRIP" else checkpoint.electricOwnership,
            electricOwningTripId = if (electric) trip.id else checkpoint.electricOwningTripId,
        )
        if (updated != checkpoint) dao.upsert(updated)
        UsageRoomBinding(trip, updated)
    }
}
