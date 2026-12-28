package com.bydmate.app.data.local

import android.util.Log
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.TripWindow
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.diagnostics.PerfMetrics
import kotlinx.coroutines.CancellationException

private const val TAG = "HistoryImporter"

/**
 * Attaches unattached GPS points (`trip_id = 0`) to matching trips by time window.
 * Short-circuits when no unattached points exist, reads only lightweight trip windows and
 * sorted unattached timestamps from covering indexes, skips trips with zero matching points,
 * and batches all actual updates inside a single Room transaction.
 */
internal suspend fun attachUnattachedGpsPoints(
    tripPointDao: TripPointDao,
    tripRepository: TripRepository,
    withTransaction: suspend (suspend () -> Unit) -> Unit = { block -> tripRepository.runInTransaction(block) },
): Boolean {
    var ok = true
    runCatching {
        PerfMetrics.recordSqlRead()
        val range = tripPointDao.unattachedRange()
        val minTs = range?.minTs ?: return true
        val maxTs = range.maxTs ?: return true

        PerfMetrics.recordSqlRead()
        val windows = tripRepository.getTripWindowsInRange(minTs, maxTs)
        if (windows.isEmpty()) return true

        PerfMetrics.recordSqlRead()
        val unattachedTs = tripPointDao.getUnattachedTimestamps()
        val matchingTrips = findMatchingTrips(windows, unattachedTs)
        if (matchingTrips.isEmpty()) return true

        var attached = 0
        withTransaction {
            for (trip in matchingTrips) {
                PerfMetrics.recordSqlWrite()
                val count = tripPointDao.attachToTrip(trip.id, trip.startTs, trip.endTs)
                if (count > 0) attached += count
            }
        }
        Log.d(TAG, "attachGpsPoints: attached $attached points across ${matchingTrips.size} trips")
    }.onFailure { e ->
        if (e is CancellationException) throw e
        ok = false
        Log.e(TAG, "attachGpsPoints failed", e)
    }
    return ok
}

/**
 * Selects trips (preserving [windows] `start_ts DESC` overlap priority) that contain at least one
 * unclaimed timestamp from sorted [unattachedTs]. Runs in O(N + M) when [windows] are ordered by
 * descending `startTs` (as returned by [TripDao.getTripWindowsInRange]) using a single monotone
 * cursor + path-compressed skip links; falls back to binary search for unsorted callers.
 */
internal fun findMatchingTrips(
    windows: List<TripWindow>,
    unattachedTs: List<Long>,
): List<TripWindow> {
    if (windows.isEmpty() || unattachedTs.isEmpty()) return emptyList()
    val nextUnclaimed = IntArray(unattachedTs.size + 1) { it }
    val matching = ArrayList<TripWindow>()
    val isDescending = isDescendingByStart(windows)
    var cursor = unattachedTs.size
    for (trip in windows) {
        val firstIdx = if (isDescending) {
            while (cursor > 0 && unattachedTs[cursor - 1] >= trip.startTs) cursor--
            cursor
        } else {
            lowerBound(unattachedTs, trip.startTs)
        }
        if (claimWindow(unattachedTs, nextUnclaimed, firstIdx, trip.startTs, trip.endTs)) {
            matching.add(trip)
        }
    }
    return matching
}

private fun isDescendingByStart(windows: List<TripWindow>): Boolean {
    for (i in 1 until windows.size) {
        if (windows[i].startTs > windows[i - 1].startTs) return false
    }
    return true
}

private fun claimWindow(
    unattachedTs: List<Long>,
    nextUnclaimed: IntArray,
    firstIdx: Int,
    startTs: Long,
    endTs: Long,
): Boolean {
    if (startTs > endTs) return false
    val size = unattachedTs.size
    var idx = findNextUnclaimed(nextUnclaimed, firstIdx)
    if (idx >= size || unattachedTs[idx] > endTs) return false
    while (idx < size && unattachedTs[idx] <= endTs) {
        val next = findNextUnclaimed(nextUnclaimed, idx + 1)
        nextUnclaimed[idx] = next
        idx = next
    }
    return true
}

private fun findNextUnclaimed(nextUnclaimed: IntArray, start: Int): Int {
    var root = start
    while (nextUnclaimed[root] != root) {
        root = nextUnclaimed[root]
    }
    var cur = start
    while (cur != root) {
        val next = nextUnclaimed[cur]
        nextUnclaimed[cur] = root
        cur = next
    }
    return root
}

private fun lowerBound(sorted: List<Long>, target: Long): Int {
    var lo = 0
    var hi = sorted.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (sorted[mid] < target) lo = mid + 1 else hi = mid
    }
    return lo
}
