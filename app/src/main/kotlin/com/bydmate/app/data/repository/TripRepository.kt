package com.bydmate.app.data.repository

import androidx.room.withTransaction
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.dao.TripPointDao
import com.bydmate.app.data.local.dao.TripSocSpan
import com.bydmate.app.data.local.dao.TripTombstoneDao
import com.bydmate.app.data.local.dao.TripWindow
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.local.entity.TripTombstoneEntity
import com.bydmate.app.domain.calculator.RangeAvgSource
import com.bydmate.app.domain.calculator.RangeHistoryMath
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TripRepository(
    private val tripDao: TripDao,
    private val tripPointDao: TripPointDao,
    private val tripTombstoneDao: TripTombstoneDao,
    private val db: AppDatabase,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    @Inject constructor(
        tripDao: TripDao,
        tripPointDao: TripPointDao,
        tripTombstoneDao: TripTombstoneDao,
        db: AppDatabase,
    ) : this(
        tripDao = tripDao,
        tripPointDao = tripPointDao,
        tripTombstoneDao = tripTombstoneDao,
        db = db,
        nowMs = { System.currentTimeMillis() },
    )

    private data class SeasonalCache(val tempC: Int?, val fallback: Double, val avg: Double)
    private data class CapacityCache(val nominalKwh: Double, val sohPercent: Double?, val effectiveKwh: Double)

    // Cached EMA consumption (kWh/100km). Null = needs recompute.
    // Shared between DashboardViewModel and TrackingService via @Singleton.
    @Volatile private var cachedEmaConsumption: Double? = null
    private val emaMutex = Mutex()

    // Cached range-history snapshot & derived values (TTL 60s so 1 Hz range ticks hit zero DB queries).
    private val rangeHistoryMutex = Mutex()
    private val rangeCacheVersion = AtomicLong(0L)
    @Volatile private var cachedRangeTrips: List<TripEntity>? = null
    @Volatile private var cachedRangeTripsAtMs: Long = 0L
    @Volatile private var cachedSeasonal: SeasonalCache? = null
    @Volatile private var cachedCapacity: CapacityCache? = null

    suspend fun insertTrip(trip: TripEntity): Long {
        val id = tripDao.insert(trip)
        invalidateCaches()
        return id
    }

    suspend fun updateTrip(trip: TripEntity) {
        tripDao.update(trip)
        invalidateCaches()
    }

    /**
     * Manual trip delete (issue #81): remove the trip and its GPS points; for
     * energydata-backed trips also drop a tombstone so import paths never resurrect it.
     * All three DAO calls run in a single Room transaction — a crash between deleteByTripId
     * and deleteById cannot leave the trip record pointing to non-existent GPS points.
     * invalidateCaches() runs outside the transaction (no DB write, just volatile clears).
     */
    suspend fun deleteTrip(trip: TripEntity) {
        db.withTransaction {
            trip.bydId?.let { tripTombstoneDao.insert(TripTombstoneEntity(it, trip.startTs)) }
            tripPointDao.deleteByTripId(trip.id)
            tripDao.deleteById(trip.id)
        }
        invalidateCaches()
    }

    fun getAllTrips(): Flow<List<TripEntity>> = tripDao.getAll()

    suspend fun getTripWindowsInRange(minTs: Long, maxTs: Long): List<TripWindow> =
        tripDao.getTripWindowsInRange(minTs, maxTs)

    suspend fun <R> runInTransaction(block: suspend () -> R): R = db.withTransaction(block)

    suspend fun getTripSocSpans(): List<TripSocSpan> = tripDao.getSocSpans()

    fun getTripsByDateRange(from: Long, to: Long): Flow<List<TripEntity>> =
        tripDao.getByDateRange(from, to)

    fun getRecentTrips(limit: Int = 5): Flow<List<TripEntity>> = tripDao.getRecent(limit)

    suspend fun getTripCount(): Int = tripDao.getCount()

    /**
     * Exponential Moving Average of consumption (kWh/100km) over recent trips.
     * Reacts to style/season changes without flipping on outliers.
     * Formula: ema_n = alpha * trip_n + (1 - alpha) * ema_{n-1}, oldest → newest.
     * Excludes trips < 1 km and consumption > 50 kWh/100km (sanity ceiling).
     * Cached via @Singleton; invalidated on insertTrip/updateTrip.
     */
    suspend fun getEmaConsumption(alpha: Double = 0.3, limit: Int = 10): Double = emaMutex.withLock {
        cachedEmaConsumption?.let { return it }
        val trips = tripDao.getRecentForEma(limit)
        if (trips.isEmpty()) {
            cachedEmaConsumption = 0.0
            return 0.0
        }
        val ordered = trips.asReversed()
        val first = ordered.first()
        var ema = (first.kwhConsumed ?: 0.0) / (first.distanceKm ?: 1.0) * 100.0
        for (t in ordered.drop(1)) {
            val km = t.distanceKm ?: continue
            val kwh = t.kwhConsumed ?: continue
            if (km <= 0.0) continue
            val c = kwh / km * 100.0
            ema = alpha * c + (1.0 - alpha) * ema
        }
        cachedEmaConsumption = ema
        ema
    }

    /**
     * Weighted historical consumption (kWh/100km) over the most recent trips with
     * distance_km >= [minKm]. Used as the historical component for range estimation.
     *
     * Trips are taken newest-first, paired with [weights] in order. If fewer trips
     * qualify than weights, weights are renormalized over available trips. If no
     * trips qualify, returns [fallback].
     *
     * Default weights 50/30/20 mirror Rivian's published approach.
     */
    suspend fun getWeightedHistoricalAvg(
        minKm: Double = 3.0,
        weights: List<Double> = listOf(0.5, 0.3, 0.2),
        fallback: Double = 18.0,
    ): Double {
        require(weights.isNotEmpty()) { "weights must not be empty" }
        val trips = tripDao.getRecentForEmaFiltered(minKm = minKm, limit = weights.size)
        val tripAvgs = trips.mapNotNull { t ->
            val km = t.distanceKm ?: return@mapNotNull null
            val kwh = t.kwhConsumed ?: return@mapNotNull null
            if (km <= 0.0 || kwh < 0.0) return@mapNotNull null
            val avg = kwh / km * 100.0
            // A single glitched trip (BMS spike, GPS/odometer hiccup) can send avg
            // consumption to absurd values, which would zero out the range estimate.
            avg.takeIf { it in AVG_SANE_KWH_PER_100KM }
        }
        if (tripAvgs.isEmpty()) return fallback
        val active = weights.take(tripAvgs.size)
        val sumW = active.sum()
        if (sumW <= 0.0) return fallback
        var avg = 0.0
        for (i in tripAvgs.indices) {
            avg += tripAvgs[i] * (active[i] / sumW)
        }
        return avg
    }

    /**
     * Average consumption (kWh/100km) of the most recent eligible completed trip.
     * Used by the floating widget's big-number when no active trip is in progress
     * and during the first 500 m of a freshly started trip (smooth fade from
     * "your last drive" to "your current drive").
     *
     * Eligible: distanceKm >= 1.0 AND kwhConsumed > 0 (filtering done in DAO).
     * Returns null when no eligible trip exists (cold install).
     */
    suspend fun getLastTripAvgConsumption(): Double? {
        val pick = tripDao.getRecentForEma(limit = 1).firstOrNull() ?: return null
        val km = pick.distanceKm ?: return null
        val kwh = pick.kwhConsumed ?: return null
        if (km <= 0.0) return null
        return kwh / km * 100.0
    }

    /**
     * Auto-calibrated effective battery capacity (kWh) from recent measured trips,
     * backed by a 60s cached chronological trip snapshot.
     */
    suspend fun getEffectiveCapacityKwh(
        nominalCapacityKwh: Double,
        sohPercent: Double? = null,
    ): Double = rangeHistoryMutex.withLock {
        val (trips, reloaded) = loadRangeTripsLocked(nowMs())
        val cached = if (reloaded) null else cachedCapacity
        if (cached != null && cached.nominalKwh == nominalCapacityKwh && cached.sohPercent == sohPercent) {
            return@withLock cached.effectiveKwh
        }
        val computed = RangeHistoryMath.effectiveCapacityKwh(trips, nominalCapacityKwh, sohPercent)
        if (cachedRangeTrips != null) {
            cachedCapacity = CapacityCache(nominalCapacityKwh, sohPercent, computed)
        }
        computed
    }

    /**
     * Seasonal gross historical consumption (kWh/100km) over recent ~150 km blended with
     * ±5 °C historical driving trips, backed by the same 60s cached trip snapshot.
     */
    suspend fun getSeasonalGrossHistoricalAvg(
        exteriorTempC: Int? = null,
        fallback: Double = RangeAvgSource.FALLBACK_KWH_PER_100KM,
    ): Double = rangeHistoryMutex.withLock {
        val (trips, reloaded) = loadRangeTripsLocked(nowMs())
        val cached = if (reloaded) null else cachedSeasonal
        if (cached != null && cached.tempC == exteriorTempC && cached.fallback == fallback) {
            return@withLock cached.avg
        }
        val computed = RangeHistoryMath.seasonalGrossConsumption(trips, exteriorTempC, fallback)
        if (cachedRangeTrips != null) {
            cachedSeasonal = SeasonalCache(exteriorTempC, fallback, computed)
        }
        computed
    }

    private suspend fun loadRangeTripsLocked(now: Long): Pair<List<TripEntity>, Boolean> {
        val cached = cachedRangeTrips
        val fresh = cached != null && now >= cachedRangeTripsAtMs && now - cachedRangeTripsAtMs < RANGE_HISTORY_CACHE_TTL_MS
        if (fresh) return cached!! to false
        val versionBefore = rangeCacheVersion.get()
        val snapshot = tripDao.getAllSnapshot()
        if (rangeCacheVersion.get() == versionBefore) {
            cachedRangeTrips = snapshot
            cachedRangeTripsAtMs = now
        } else {
            cachedRangeTrips = null
        }
        cachedSeasonal = null
        cachedCapacity = null
        return snapshot to true
    }

    /** Clears both the EMA consumption cache and the range-history snapshot/derived caches. */
    fun invalidateCaches() {
        cachedEmaConsumption = null
        rangeCacheVersion.incrementAndGet()
        cachedRangeTrips = null
        cachedSeasonal = null
        cachedCapacity = null
    }

    suspend fun getPeriodSummary(from: Long, to: Long) = tripDao.getPeriodSummary(from, to)

    fun observeCounterStats(from: Long, sessionStart: Long) = tripDao.observeCounterStats(from, sessionStart)

    fun observeHasDrivingTripInRange(from: Long, to: Long, minKm: Double = 0.1): Flow<Boolean> =
        tripDao.observeHasDrivingTripInRange(from, to, minKm)

    companion object {
        /**
         * Plausible EV consumption bounds, kWh/100km. Shared with LiveTripBuffer and
         * RangeAvgSource so a single glitched sample can't crater the range estimate.
         */
        val AVG_SANE_KWH_PER_100KM = 3.0..100.0

        /** TTL for the cached chronological trip snapshot used by range calculations. */
        const val RANGE_HISTORY_CACHE_TTL_MS = 60_000L
    }
}
