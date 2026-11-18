package com.bydmate.app.data.usage

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.trips.TripSource

/** Commits a native row and its ownership decision together. */
class UsageTripWriter(private val db: AppDatabase, private val installation: () -> String) {
    suspend fun insert(trip: TripEntity): Long = db.withTransaction {
        val duration = trip.endTs?.minus(trip.startTs)?.takeIf { it > 0 }
        val knownFuel = trip.source == TripSource.NATIVE_POLLING && duration != null && trip.fuelLiters != null &&
            trip.fuelTotalStart != null && trip.fuelTotalEnd != null
        val matched = knownFuel && trip.odometerStartProvenance == "observed" && trip.odometerEndProvenance == "observed" &&
            trip.distanceKm != null && trip.distanceKm > 0
        val row = if (knownFuel) trip.copy(fuelCoveredMs = duration,
            fuelCoveredKm = if (matched) trip.distanceKm else null,
            fuelDistanceMatchedAmount = if (matched) trip.fuelLiters else null) else trip
        val id = db.tripDao().insert(row)
        val installationId = installation()
        UsageRoomReconciler(db).reconcileTrip(id, installationId)
        resolveConfirmedGap(db, id, installationId)
        id
    }
}
