package com.bydmate.app.data.usage

import androidx.room.withTransaction
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import com.bydmate.app.data.trips.TripSource

/** A coherent view of the exact bound row and checkpoint after the ownership decision. */
data class UsageRoomBinding(val trip: TripEntity, val checkpoint: UsageCheckpointEntity)

/** Binds and reconciles a trip and checkpoint in one transaction. */
class UsageRoomReconciler(private val db: AppDatabase) {
    /** Retry a finalized row when its checkpoint arrives after the row. */
    suspend fun reconcileCheckpoint(driveId: String, legId: String, installationId: String) = db.withTransaction {
        val cp = db.usageCheckpointDao().get(driveId, legId) ?: return@withTransaction
        if (cp.installationId != installationId || cp.status != "CLOSED" || cp.endTs == null) return@withTransaction
        val candidates = db.tripDao().getAllSnapshot().filter { trip ->
            if (trip.endTs == null) false
            else if (trip.usageDriveId == driveId && trip.usageLegId == legId) true
            else if (trip.usageDriveId != null || trip.usageLegId != null) false
            else if (trip.source == TripSource.NATIVE_POLLING) cp.recordingSource.equals("native", true) && trip.startTs == cp.startTs
            else if (trip.source == TripSource.ENERGYDATA && trip.endTs > trip.startTs && cp.endTs > cp.startTs) {
                fun record(id: String, start: Long, end: Long, startKm: Double?, endKm: Double?, startProvenance: String?, endProvenance: String?, source: ReconciliationSource) =
                    ReconciliationRecord(id, source, start, end, OdometerEdge(startKm, startProvenance.equals("observed", ignoreCase = true)), OdometerEdge(endKm, endProvenance.equals("observed", ignoreCase = true)))
                val row = record("trip", trip.startTs, trip.endTs, trip.odometerStartKm, trip.odometerEndKm, trip.odometerStartProvenance, trip.odometerEndProvenance, ReconciliationSource.CAR)
                val checkpoint = record("checkpoint", cp.startTs, cp.endTs, cp.odometerStartKm, cp.odometerEndKm, cp.odometerStartProvenance, cp.odometerEndProvenance, ReconciliationSource.NATIVE)
                UsageReconciler().matchImported(row, listOf(checkpoint)) is BindingDecision.Bound
            } else false
        }
        candidates.singleOrNull()?.let { reconcileTrip(it.id, installationId) }
    }

    /** Supply the current drive ID to distinguish an interrupted active native checkpoint. */
    suspend fun reconcileTrip(tripId: Long, installationId: String, currentDriveId: String? = null): UsageRoomBinding? = db.withTransaction {
        var trip = db.tripDao().getById(tripId) ?: return@withTransaction null
        val dao = db.usageCheckpointDao()
        if (trip.usageDriveId == null && trip.usageLegId == null && trip.endTs != null) {
            val prior = when (trip.source) {
                TripSource.NATIVE_POLLING -> dao.findPriorNativeForInstallationAndStart(installationId, trip.startTs).singleOrNull()?.takeIf {
                    it.driveId != currentDriveId && (it.status.equals("CLOSED", true) && it.endTs != null ||
                        it.status.equals("ACTIVE", true) && currentDriveId != null)
                }
                TripSource.ENERGYDATA -> {
                    val candidates = dao.findClosedForImport(installationId, trip.startTs - 90_000, trip.startTs + 90_000)
                    fun record(id: String, start: Long, end: Long, startKm: Double?, endKm: Double?, startProvenance: String?, endProvenance: String?, source: ReconciliationSource) =
                        ReconciliationRecord(id, source, start, end, OdometerEdge(startKm, startProvenance.equals("observed", ignoreCase = true)), OdometerEdge(endKm, endProvenance.equals("observed", ignoreCase = true)))
                    if (trip.endTs!! <= trip.startTs) return@withTransaction null
                    val row = record("trip", trip.startTs, trip.endTs!!, trip.odometerStartKm, trip.odometerEndKm, trip.odometerStartProvenance, trip.odometerEndProvenance, ReconciliationSource.CAR)
                    val valid = candidates.filter { it.endTs!! > it.startTs }
                    val records = valid.mapIndexed { index, cp -> record(index.toString(), cp.startTs, cp.endTs!!, cp.odometerStartKm, cp.odometerEndKm, cp.odometerStartProvenance, cp.odometerEndProvenance, ReconciliationSource.NATIVE) }
                    val decision = UsageReconciler().matchImported(row, records)
                    (decision as? BindingDecision.Bound)?.checkpointId?.toIntOrNull()?.let { valid[it] }
                }
                else -> null
            } ?: return@withTransaction null
            if ((prior.fuelOwningTripId != null && prior.fuelOwningTripId != trip.id) ||
                (prior.electricOwningTripId != null && prior.electricOwningTripId != trip.id) ||
                prior.recordingSource.lowercase() !in setOf("native", "passive") ||
                (trip.source != TripSource.ENERGYDATA && !prior.recordingSource.equals("native", true))) return@withTransaction null
            if (db.tripDao().countOtherTripsWithUsageIdentity(prior.driveId, prior.legId, tripId) != 0) return@withTransaction null
            trip = trip.copy(usageDriveId = prior.driveId, usageLegId = prior.legId)
            db.tripDao().update(trip)
        }
        val drive = trip.usageDriveId ?: return@withTransaction null
        val leg = trip.usageLegId ?: return@withTransaction null
        val checkpoint = dao.get(drive, leg) ?: return@withTransaction null
        if (checkpoint.installationId != installationId || checkpoint.recordingSource.lowercase() !in setOf("native", "passive") ||
            (trip.source != TripSource.ENERGYDATA && !checkpoint.recordingSource.equals("native", true)) ||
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
