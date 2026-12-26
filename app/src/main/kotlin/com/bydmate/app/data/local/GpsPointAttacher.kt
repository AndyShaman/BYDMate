package com.bydmate.app.data.local

import android.util.Log
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.diagnostics.PerfMetrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

private const val TAG = "HistoryImporter"

/**
 * Attaches unattached GPS points (`trip_id = 0`) to matching trips by time window.
 * Short-circuits when no unattached points exist and only updates trips overlapping
 * the `[minTs, maxTs]` unattached range.
 */
internal suspend fun attachUnattachedGpsPoints(
    tripPointDao: TripPointDao,
    tripRepository: TripRepository,
): Boolean {
    var ok = true
    runCatching {
        PerfMetrics.recordSqlRead()
        val range = tripPointDao.unattachedRange()
        val minTs = range?.minTs ?: return true
        val maxTs = range.maxTs ?: return true
        PerfMetrics.recordSqlRead()
        val trips = tripRepository.getAllTrips().first()
        var attached = 0
        for (trip in trips) {
            val endTs = trip.endTs
            if (endTs != null && endTs >= minTs && trip.startTs <= maxTs) {
                PerfMetrics.recordSqlWrite()
                val count = tripPointDao.attachToTrip(trip.id, trip.startTs, endTs)
                if (count > 0) attached += count
            }
        }
        Log.d(TAG, "attachGpsPoints: attached $attached points")
    }.onFailure { e ->
        if (e is CancellationException) throw e
        ok = false
        Log.e(TAG, "attachGpsPoints failed", e)
    }
    return ok
}
