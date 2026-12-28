package com.bydmate.app.data.local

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
)

internal class BulkLookupCache(
    val byBydId: MutableMap<Long, LinkedTripRef>?,
    val tombstonesById: Map<Long, TripTombstoneEntity>?,
)

internal class LiveTripIndex(liveTrips: List<TripEntity>) {
    private val sorted: List<TripEntity> = liveTrips.sortedBy { it.startTs }
    private val starts: LongArray = LongArray(sorted.size) { sorted[it].startTs }
    private val matched: BooleanArray = BooleanArray(sorted.size)

    fun takeMatch(startTsMs: Long): TripEntity? {
        val minTs = startTsMs - IMPORTER_DEDUP_WINDOW_MS + 1L
        val maxTs = startTsMs + IMPORTER_DEDUP_WINDOW_MS - 1L
        var lo = 0
        var hi = starts.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (starts[mid] < minTs) lo = mid + 1 else hi = mid
        }
        var idx = lo
        while (idx < starts.size && starts[idx] <= maxTs) {
            if (!matched[idx]) {
                matched[idx] = true
                return sorted[idx]
            }
            idx++
        }
        return null
    }
}

internal class BydRecordIndex(private val records: List<BydTripRecord>) {
    private val byId: HashMap<Long, BydTripRecord> = HashMap<Long, BydTripRecord>(records.size * 2).apply {
        for (rec in records) putIfAbsent(rec.id, rec)
    }
    private val timeLookup: Pair<List<BydTripRecord>, LongArray> by lazy(LazyThreadSafetyMode.NONE) {
        val sorted = records.sortedBy { it.startTimestamp }
        sorted to LongArray(sorted.size) { sorted[it].startTimestamp }
    }

    fun matchTrip(trip: TripEntity): BydTripRecord? {
        if (trip.bydId != null) {
            return byId[trip.bydId]?.takeUnless { isRecycledStartTs(trip.startTs, it) }
        }
        val (sorted, startSecs) = timeLookup
        val targetSec = trip.startTs / 1000L
        val minSec = targetSec - (IMPORTER_TIME_FALLBACK_WINDOW_SEC - 1L)
        val maxSec = targetSec + (IMPORTER_TIME_FALLBACK_WINDOW_SEC - 1L)
        var lo = 0
        var hi = startSecs.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (startSecs[mid] < minSec) lo = mid + 1 else hi = mid
        }
        return if (lo < startSecs.size && startSecs[lo] <= maxSec) sorted[lo] else null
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

internal suspend inline fun <T> AppDatabase?.runImporterTx(crossinline block: suspend () -> T): T =
    if (this != null) withTransaction { block() } else block()

internal fun isRecycledStartTs(existingStartTs: Long, byd: BydTripRecord): Boolean =
    HistoryImporterBatchSupport.isRecycledStartTs(existingStartTs, byd)
