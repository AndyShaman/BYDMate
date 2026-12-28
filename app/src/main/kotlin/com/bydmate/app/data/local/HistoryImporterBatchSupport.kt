package com.bydmate.app.data.local

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.bydmate.app.data.local.dao.LinkedTripRef
import com.bydmate.app.data.local.dao.LinkedTripStats
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripTombstoneDao
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripTombstoneEntity
import com.bydmate.app.data.repository.TripRepository
import com.bydmate.app.data.trips.TripSource

internal const val IMPORTER_DEDUP_WINDOW_MS = 300_000L
private const val IMPORTER_TIME_FALLBACK_WINDOW_SEC = 300L
internal const val IMPORTER_SYNC_TX_CHUNK_SIZE = 500
internal const val IMPORTER_BULK_PREFETCH_THRESHOLD = 20
private const val IMPORTER_MIN_DURATION_SEC = 30L
private const val IMPORTER_TAG = "HistoryImporter"

internal data class SyncInput(
    val records: List<BydTripRecord>,
    val sourceRecycled: Boolean,
    val firstDetected: Boolean,
    val nextPrefixDigest: EnergyDataPrefixDigest? = null,
)

internal class BulkLookupCache(
    val byBydId: MutableMap<Long, LinkedTripRef>?,
    val tombstonesById: Map<Long, TripTombstoneEntity>?,
)

internal class LiveTripIndex(liveTrips: List<TripEntity>) {
    private val sorted: List<TripEntity> = liveTrips.sortedBy { it.startTs }
    private val starts: LongArray = LongArray(sorted.size) { sorted[it].startTs }
    private val nextUnmatched: IntArray = IntArray(sorted.size + 1) { it }
    // 1-based predecessor DSU: index i + 1 represents sorted[i]; 0 means no unmatched element <= i.
    private val prevUnmatched: IntArray = IntArray(sorted.size + 1) { it }

    fun takeMatch(startTsMs: Long): TripEntity? {
        if (starts.isEmpty()) return null
        val minTs = startTsMs - IMPORTER_DEDUP_WINDOW_MS + 1L
        val maxTs = startTsMs + IMPORTER_DEDUP_WINDOW_MS - 1L
        val pos = lowerBound(startTsMs)
        val right = findNextUnmatched(pos).takeIf { it < starts.size && starts[it] <= maxTs }
        val left = (findPrevUnmatched(pos) - 1).takeIf { it >= 0 && starts[it] >= minTs }
        val chosen = pickNearest(startTsMs, left, right) ?: return null
        consume(chosen)
        return sorted[chosen]
    }

    private fun pickNearest(target: Long, left: Int?, right: Int?): Int? = when {
        left == null -> right
        right == null -> left
        else -> {
            val leftDist = target - starts[left]
            val rightDist = starts[right] - target
            if (rightDist < leftDist) right else left
        }
    }

    private fun consume(idx: Int) {
        nextUnmatched[idx] = findNextUnmatched(idx + 1)
        prevUnmatched[idx + 1] = findPrevUnmatched(idx)
    }

    private fun lowerBound(target: Long): Int {
        var lo = 0
        var hi = starts.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun findNextUnmatched(start: Int): Int {
        var root = start
        while (nextUnmatched[root] != root) root = nextUnmatched[root]
        var cur = start
        while (cur != root) {
            val next = nextUnmatched[cur]
            nextUnmatched[cur] = root
            cur = next
        }
        return root
    }

    private fun findPrevUnmatched(startOneBased: Int): Int {
        var root = startOneBased
        while (prevUnmatched[root] != root) root = prevUnmatched[root]
        var cur = startOneBased
        while (cur != root) {
            val prev = prevUnmatched[cur]
            prevUnmatched[cur] = root
            cur = prev
        }
        return root
    }
}

internal class BydRecordIndex(private val records: List<BydTripRecord>) {
    private enum class InputOrder { DESCENDING, ASCENDING, UNSORTED }

    private class TimeIndex(
        val sorted: List<BydTripRecord>,
        val startSecs: LongArray,
        val originalIdx: IntArray,
        val order: InputOrder,
    )

    private val byId: HashMap<Long, BydTripRecord> = HashMap<Long, BydTripRecord>(records.size * 2).apply {
        for (rec in records) putIfAbsent(rec.id, rec)
    }
    private val timeIndex: TimeIndex by lazy(LazyThreadSafetyMode.NONE) { buildTimeIndex(records) }

    fun matchTrip(trip: TripEntity): BydTripRecord? {
        if (trip.bydId != null) {
            return byId[trip.bydId]?.takeUnless { isRecycledStartTs(trip.startTs, it) }
        }
        val index = timeIndex
        if (index.startSecs.isEmpty()) return null
        val targetSec = trip.startTs / 1000L
        val minSec = targetSec - (IMPORTER_TIME_FALLBACK_WINDOW_SEC - 1L)
        val maxSec = targetSec + (IMPORTER_TIME_FALLBACK_WINDOW_SEC - 1L)
        val lo = lowerBound(index.startSecs, minSec)
        val hi = upperBound(index.startSecs, maxSec)
        if (lo > hi) return null
        return when (index.order) {
            // Descending input (EnergyDataReader.readTrips): ties sorted by originalIdx DESC, so hi has smallest originalIdx.
            InputOrder.DESCENDING -> index.sorted[hi]
            // Ascending input: ties sorted by originalIdx ASC, so lo has smallest originalIdx.
            InputOrder.ASCENDING -> index.sorted[lo]
            // Arbitrary order: pick the match with the earliest position in records, matching records.firstOrNull.
            InputOrder.UNSORTED -> {
                var bestPos = lo
                var bestOrig = index.originalIdx[lo]
                for (i in (lo + 1)..hi) {
                    val orig = index.originalIdx[i]
                    if (orig < bestOrig) {
                        bestOrig = orig
                        bestPos = i
                    }
                }
                index.sorted[bestPos]
            }
        }
    }

    private fun buildTimeIndex(records: List<BydTripRecord>): TimeIndex {
        val order = detectOrder(records)
        val comparator = when (order) {
            InputOrder.DESCENDING -> compareBy<IndexedValue<BydTripRecord>>({ it.value.startTimestamp }, { -it.index })
            else -> compareBy<IndexedValue<BydTripRecord>>({ it.value.startTimestamp }, { it.index })
        }
        val indexed = records.withIndex().sortedWith(comparator)
        return TimeIndex(
            sorted = indexed.map { it.value },
            startSecs = LongArray(indexed.size) { indexed[it].value.startTimestamp },
            originalIdx = IntArray(indexed.size) { indexed[it].index },
            order = order,
        )
    }

    private fun detectOrder(records: List<BydTripRecord>): InputOrder {
        var asc = true
        var desc = true
        for (i in 1 until records.size) {
            val prev = records[i - 1].startTimestamp
            val cur = records[i].startTimestamp
            if (cur < prev) asc = false
            if (cur > prev) desc = false
            if (!asc && !desc) return InputOrder.UNSORTED
        }
        return if (desc) InputOrder.DESCENDING else InputOrder.ASCENDING
    }

    private fun lowerBound(arr: LongArray, target: Long): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun upperBound(arr: LongArray, target: Long): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] <= target) lo = mid + 1 else hi = mid
        }
        return lo - 1
    }
}

internal data class DeduplicateContext(
    val liveIndex: LiveTripIndex,
    val cache: BulkLookupCache,
    val sourceRecycled: Boolean,
    val hybrid: Boolean,
    val capacity: Double,
    val soh: Double?,
    val tripDao: TripDao,
    val tripRepository: TripRepository,
    val tripTombstoneDao: TripTombstoneDao,
)

internal object HistoryImporterBatchSupport {

    fun isRecycledStartTs(existingStartTs: Long, byd: BydTripRecord): Boolean =
        kotlin.math.abs(existingStartTs - byd.startTimestamp * 1000L) > IMPORTER_DEDUP_WINDOW_MS

    fun isSummarySteadyState(
        summary: EnergyDataSummary?,
        localStats: LinkedTripStats,
        maxKnownId: Long,
    ): Boolean {
        if (summary == null || summary.count <= 0 || summary.maxId == null) return false
        if (summary.maxId < maxKnownId || summary.count < localStats.cnt) return false
        val localMinStart = if (localStats.cnt > 0) localStats.minStartTs else null
        if (localMinStart != null) {
            val srcMinSec = summary.minStartTimestamp ?: return false
            if (localMinStart < srcMinSec * 1000L - IMPORTER_DEDUP_WINDOW_MS) return false
        }
        return true
    }

    suspend fun buildBulkLookupCache(
        recordCount: Int,
        tripDao: TripDao,
        tripTombstoneDao: TripTombstoneDao,
    ): BulkLookupCache {
        if (recordCount <= IMPORTER_BULK_PREFETCH_THRESHOLD) return BulkLookupCache(null, null)
        val byId = tripDao.getLinkedTripsProjection().associateByTo(HashMap()) { it.bydId }
        val tombs = tripTombstoneDao.getAll().associateBy { it.bydId }
        return BulkLookupCache(byId, tombs)
    }

    suspend fun findExistingByBydId(
        bydId: Long,
        prefetchedById: Map<Long, LinkedTripRef>?,
        tripDao: TripDao,
    ): LinkedTripRef? {
        if (prefetchedById != null) return prefetchedById[bydId]
        val existing = tripDao.getByBydId(bydId) ?: return null
        return LinkedTripRef(existing.id, bydId, existing.startTs)
    }

    suspend fun checkTombstoned(
        byd: BydTripRecord,
        sourceRecycled: Boolean,
        prefetchedTombstones: Map<Long, TripTombstoneEntity>?,
        tripTombstoneDao: TripTombstoneDao,
    ): Boolean {
        if (prefetchedTombstones != null) {
            return isTombstonedInMap(byd, sourceRecycled, prefetchedTombstones)
        }
        if (!tripTombstoneDao.exists(byd.id)) return false
        val startTsMs = byd.startTimestamp * 1000L
        if (tripTombstoneDao.isForAnotherTrip(byd.id, startTsMs, IMPORTER_DEDUP_WINDOW_MS, sourceRecycled)) {
            Log.w(
                IMPORTER_TAG,
                "tombstone for id=${byd.id} left by another trip, record start=$startTsMs " +
                    "imported (source recycled=$sourceRecycled)",
            )
            return false
        }
        return true
    }

    fun hasRecycledIds(records: List<BydTripRecord>, linked: List<LinkedTripRef>): Boolean {
        val byId = linked.associateBy { it.bydId }
        val recycled = records.count { byd -> byId[byd.id]?.let { isRecycledStartTs(it.startTs, byd) } == true }
        if (recycled > 0) Log.w(IMPORTER_TAG, "energydata source recycled: $recycled/${records.size} ids held by older trips")
        return recycled > 0
    }

    suspend fun idsWentBack(
        records: List<BydTripRecord>,
        linked: List<LinkedTripRef>,
        watermarkSec: Long,
        tripTombstoneDao: TripTombstoneDao,
    ): Boolean {
        val anchor = linked.maxByOrNull { it.bydId }
        val maxId = listOfNotNull(anchor?.bydId, tripTombstoneDao.maxBydId()).maxOrNull() ?: return false
        val latestStartMs = listOfNotNull(linked.maxOfOrNull { it.startTs }, tripTombstoneDao.maxStartTs()).maxOrNull()
        val newerThanSec = latestStartMs?.let { (it + IMPORTER_DEDUP_WINDOW_MS) / 1000L }
            ?: watermarkSec.takeIf { it > 0L }
            ?: return false
        val record = records.firstOrNull { it.id <= maxId && it.startTimestamp > newerThanSec } ?: return false
        if (anchor != null && records.any { it.id == anchor.bydId && !isRecycledStartTs(anchor.startTs, it) }) {
            Log.w(
                IMPORTER_TAG,
                "energydata id went back: id=${record.id} start=${record.startTimestamp} newer than " +
                    "$newerThanSec, but source still holds trip=${anchor.id} id=${anchor.bydId} -> not recycled",
            )
            return false
        }
        Log.w(
            IMPORTER_TAG,
            "energydata source recycled: id=${record.id} start=${record.startTimestamp} newer than " +
                "every known trip ($newerThanSec), ids known up to $maxId, source lost trip=${anchor?.id ?: "-"}",
        )
        return true
    }

    suspend fun deduplicateChunk(
        chunk: List<BydTripRecord>,
        ctx: DeduplicateContext,
        resolveEnergyFn: (Boolean, Long?, Double, Double?, Int?, Int?, Double, Double?) -> Pair<Double?, String?>,
    ): Pair<Int, Int> {
        var updated = 0
        var inserted = 0
        for (byd in chunk) {
            when (deduplicateRecord(byd, ctx, resolveEnergyFn)) {
                1 -> updated++
                -1 -> inserted++
            }
        }
        return updated to inserted
    }

    private suspend fun deduplicateRecord(
        byd: BydTripRecord,
        ctx: DeduplicateContext,
        resolveEnergyFn: (Boolean, Long?, Double, Double?, Int?, Int?, Double, Double?) -> Pair<Double?, String?>,
    ): Int {
        if (byd.duration < IMPORTER_MIN_DURATION_SEC) return 0
        val existingRef = findExistingByBydId(byd.id, ctx.cache.byBydId, ctx.tripDao)
        if (existingRef != null && !isRecycledStartTs(existingRef.startTs, byd)) return 0
        if (existingRef != null) {
            Log.w(
                IMPORTER_TAG,
                "energydata id recycled: id=${byd.id} start=${byd.startTimestamp * 1000L} " +
                    "held by trip=${existingRef.id} start=${existingRef.startTs} -> old trip unlinked, record not a duplicate",
            )
            ctx.tripDao.unlinkBydId(existingRef.id, byd.id)
            ctx.cache.byBydId?.remove(byd.id)
        }
        if (checkTombstoned(byd, ctx.sourceRecycled, ctx.cache.tombstonesById, ctx.tripTombstoneDao)) return 0
        val startTsMs = byd.startTimestamp * 1000L
        val match = ctx.liveIndex.takeMatch(startTsMs)
        val (kwh, energySource) = resolveEnergyFn(
            ctx.hybrid, byd.id, byd.electricityKwh, byd.tripKm, match?.socStart, match?.socEnd, ctx.capacity, ctx.soh,
        )
        val per100 = TripEnergySanity.per100For(kwh, byd.tripKm)
        return if (match != null) {
            ctx.tripRepository.updateTrip(match.copy(
                source = TripSource.ENERGYDATA, bydId = byd.id, distanceKm = byd.tripKm,
                kwhConsumed = kwh, kwhPer100km = per100, energySource = energySource,
            ))
            ctx.cache.byBydId?.put(byd.id, LinkedTripRef(match.id, byd.id, match.startTs))
            1
        } else {
            val newId = ctx.tripRepository.insertTrip(TripEntity(
                startTs = startTsMs, endTs = byd.endTimestamp * 1000L, distanceKm = byd.tripKm,
                kwhConsumed = kwh, kwhPer100km = per100, source = TripSource.ENERGYDATA,
                bydId = byd.id, energySource = energySource,
            ))
            ctx.cache.byBydId?.put(byd.id, LinkedTripRef(newId, byd.id, startTsMs))
            -1
        }
    }

    private fun isTombstonedInMap(
        byd: BydTripRecord,
        sourceRecycled: Boolean,
        tombstonesById: Map<Long, TripTombstoneEntity>,
    ): Boolean {
        val tomb = tombstonesById[byd.id] ?: return false
        val startTsMs = byd.startTimestamp * 1000L
        val forAnother = if (tomb.startTs == null) {
            sourceRecycled
        } else {
            kotlin.math.abs(tomb.startTs - startTsMs) > IMPORTER_DEDUP_WINDOW_MS
        }
        if (forAnother) {
            Log.w(
                IMPORTER_TAG,
                "tombstone for id=${byd.id} left by another trip, record start=$startTsMs " +
                    "imported (source recycled=$sourceRecycled)",
            )
            return false
        }
        return true
    }
}

@Suppress("LongParameterList") // sync snapshot/fallback resolver extracted from HistoryImporter
internal suspend fun resolveEnergySyncRecords(
    context: Context,
    energyDataReader: EnergyDataReader,
    tripDao: TripDao,
    tripTombstoneDao: TripTombstoneDao,
    lastImportTs: Long,
    remembered: Boolean,
    nowSec: Long,
    detectRecycled: suspend (List<BydTripRecord>) -> Boolean,
): SyncInput {
    if (remembered) {
        val incremental = energyDataReader.readTripsSince(lastImportTs).filter { it.startTimestamp > lastImportTs }
        return SyncInput(records = incremental, sourceRecycled = true, firstDetected = false)
    }
    val localStats = tripDao.getLinkedTripStats()
    val localMaxId = if (localStats.cnt > 0) localStats.maxBydId else null
    val maxKnownId = listOfNotNull(localMaxId, tripTombstoneDao.maxBydId()).maxOrNull()
    if (maxKnownId == null) {
        val loaded = energyDataReader.readSyncSnapshot(lastImportTs, null, null, Long.MIN_VALUE, nowSec)?.takeIf { it.loaded }
        val records = (loaded?.incrementalRecords ?: energyDataReader.readTripsSince(lastImportTs))
            .filter { it.startTimestamp > lastImportTs }
        return SyncInput(records = records, sourceRecycled = false, firstDetected = false, nextPrefixDigest = loaded?.nextPrefixDigest)
    }
    val expectedPrefix = energyDataReader.loadPrefixDigest(context)
    val loaded = energyDataReader.readSyncSnapshot(lastImportTs, expectedPrefix, localStats, maxKnownId, nowSec)?.takeIf { it.loaded }
    if (loaded != null && loaded.steadyStateVerified) {
        return SyncInput(
            records = loaded.incrementalRecords.filter { it.startTimestamp > lastImportTs },
            sourceRecycled = false,
            firstDetected = false,
            nextPrefixDigest = loaded.nextPrefixDigest,
        )
    }
    val fullSource = loaded?.allRecords ?: energyDataReader.readTripsSince(0L)
    return buildFullSyncInput(fullSource, lastImportTs, nowSec, loaded?.nextPrefixDigest, detectRecycled)
}

internal suspend fun buildFullSyncInput(
    fullSource: List<BydTripRecord>,
    lastImportTs: Long,
    nowSec: Long,
    nextPrefixDigest: EnergyDataPrefixDigest?,
    detectRecycled: suspend (List<BydTripRecord>) -> Boolean,
): SyncInput {
    val firstDetected = detectRecycled(fullSource.filterNot { HistoryImporter.isFromFuture(it.startTimestamp, nowSec) })
    val records = if (firstDetected) {
        Log.w(
            IMPORTER_TAG,
            "energydata source recycled, first detection: watermark $lastImportTs reset, " +
                "re-reading all ${fullSource.size} rows",
        )
        fullSource
    } else {
        fullSource.filter { it.startTimestamp > lastImportTs }
    }
    return SyncInput(
        records = records,
        sourceRecycled = firstDetected,
        firstDetected = firstDetected,
        nextPrefixDigest = if (firstDetected) null else nextPrefixDigest,
    )
}

internal suspend inline fun <T> AppDatabase?.runImporterTx(crossinline block: suspend () -> T): T =
    if (this != null) withTransaction { block() } else block()

internal fun isRecycledStartTs(existingStartTs: Long, byd: BydTripRecord): Boolean =
    HistoryImporterBatchSupport.isRecycledStartTs(existingStartTs, byd)
