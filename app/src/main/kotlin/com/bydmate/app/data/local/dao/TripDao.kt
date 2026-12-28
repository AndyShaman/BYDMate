package com.bydmate.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.bydmate.app.data.local.entity.TripEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface TripDao {
    @Insert
    suspend fun insert(trip: TripEntity): Long

    @Update
    suspend fun update(trip: TripEntity)

    /** Targeted cost-only update for bulk tariff recalculation inside a single transaction. */
    @Query("UPDATE trips SET cost = :cost, fuel_cost = :fuelCost WHERE id = :id")
    suspend fun updateCost(id: Long, cost: Double?, fuelCost: Double?)

    @Query("SELECT * FROM trips ORDER BY start_ts DESC")
    fun getAll(): Flow<List<TripEntity>>

    @Query("SELECT * FROM trips WHERE id = :id")
    suspend fun getById(id: Long): TripEntity?

    @Query("SELECT * FROM trips WHERE start_ts >= :from AND start_ts <= :to ORDER BY start_ts DESC")
    fun getByDateRange(from: Long, to: Long): Flow<List<TripEntity>>

    @Query("SELECT * FROM trips ORDER BY start_ts DESC LIMIT :limit")
    fun getRecent(limit: Int = 5): Flow<List<TripEntity>>

    /** Lightweight completed trip time windows overlapping `[minTs, maxTs]`, newest start first. */
    @Query(
        "SELECT id, start_ts AS startTs, end_ts AS endTs FROM trips " +
            "WHERE end_ts IS NOT NULL AND end_ts >= :minTs AND start_ts <= :maxTs " +
            "ORDER BY start_ts DESC"
    )
    suspend fun getTripWindowsInRange(minTs: Long, maxTs: Long): List<TripWindow>

    @Query("SELECT COUNT(*) FROM trips")
    suspend fun getCount(): Int

    @Query("SELECT * FROM trips WHERE byd_id = :bydId LIMIT 1")
    suspend fun getByBydId(bydId: Long): TripEntity?

    /** Frees a recycled energydata id (#348); conditional, so a stale full-row write cannot be undone by it. */
    @Query("UPDATE trips SET byd_id = NULL WHERE id = :id AND byd_id = :bydId")
    suspend fun unlinkBydId(id: Long, bydId: Long): Int

    /**
     * DM-i: energydata trips since [sinceTs] that have no fuel counters attached yet. Older
     * trips are left out: their snapshot pair can no longer appear.
     */
    @Query("""
        SELECT * FROM trips
        WHERE source = 'energydata' AND fuel_total_start IS NULL AND end_ts IS NOT NULL
          AND start_ts >= :sinceTs
    """)
    suspend fun getEnergyDataTripsWithoutCounters(sinceTs: Long): List<TripEntity>

    /**
     * DM-i: [getTripsWithoutCost] plus trips that burned fuel but carry no kWh, plus priced trips
     * whose litres arrived after their electricity was priced (no fuel part yet).
     */
    @Query("""
        SELECT * FROM trips
        WHERE (cost IS NULL AND (kwh_consumed IS NOT NULL OR fuel_liters IS NOT NULL))
           OR (fuel_liters > 0 AND fuel_cost IS NULL)
    """)
    suspend fun getHybridTripsWithoutCost(): List<TripEntity>

    @Query("SELECT * FROM trips WHERE cost IS NULL AND kwh_consumed IS NOT NULL")
    suspend fun getTripsWithoutCost(): List<TripEntity>

    @Query("""
        SELECT COALESCE(SUM(distance_km), 0.0) as totalKm,
               COALESCE(SUM(kwh_consumed), 0.0) as totalKwh,
               COUNT(*) as tripCount,
               COALESCE(SUM(cost), 0.0) as totalCost,
               COALESCE(SUM(fuel_liters), 0.0) as totalFuelLiters,
               COALESCE(SUM(fuel_cost), 0.0) as totalFuelCost,
               COALESCE(SUM(CASE WHEN kwh_consumed IS NOT NULL THEN distance_km ELSE 0.0 END), 0.0) as kwhKm,
               COALESCE(SUM(CASE WHEN distance_km IS NOT NULL THEN COALESCE(kwh_consumed, 0.0) ELSE 0.0 END), 0.0) as knownDistKwh
        FROM trips
        WHERE start_ts >= :from AND start_ts <= :to
    """)
    suspend fun getPeriodSummary(from: Long, to: Long): TripSummary

    @Query("SELECT * FROM trips WHERE source = 'live'")
    suspend fun getLiveTrips(): List<TripEntity>

    /**
     * The stored trip an energydata record starting at [startTs] already is: one without a byd id
     * (a live or unlinked trip) within [windowMs], nearest first. A trip linked to another byd id is
     * another record (two short drives minutes apart) unless it starts at the very same second.
     */
    @Query("""
        SELECT * FROM trips
        WHERE start_ts >= :startTs - :windowMs AND start_ts <= :startTs + :windowMs
          AND (byd_id IS NULL OR start_ts = :startTs)
        ORDER BY ABS(start_ts - :startTs)
        LIMIT 1
    """)
    suspend fun getSameTripByTime(startTs: Long, windowMs: Long): TripEntity?

    @Query("SELECT * FROM trips ORDER BY start_ts")
    suspend fun getAllSnapshot(): List<TripEntity>

    /** Chronological trip snapshot in [from]..[to]; uses index_trips_start_ts. */
    @Query("SELECT * FROM trips WHERE start_ts >= :from AND start_ts <= :to ORDER BY start_ts ASC")
    suspend fun getInRangeSnapshot(from: Long, to: Long): List<TripEntity>

    /** Lightweight projection of energydata-linked trips for #348 recycled-ID checks and bulk prefetch. */
    @Query("SELECT id, byd_id AS bydId, start_ts AS startTs FROM trips WHERE byd_id IS NOT NULL")
    suspend fun getLinkedTripsProjection(): List<LinkedTripRef>

    /** Single-row aggregate of energydata-linked trips for the steady-state sync fast path. */
    @Query("""
        SELECT MAX(byd_id) AS maxBydId,
               MAX(start_ts) AS maxStartTs,
               MIN(start_ts) AS minStartTs,
               COUNT(*) AS cnt
        FROM trips
        WHERE byd_id IS NOT NULL
    """)
    suspend fun getLinkedTripStats(): LinkedTripStats

    /** Unfilled energydata trips inside the odometer marks window; start_ts lower bound hits index_trips_start_ts. */
    @Query("""
        SELECT * FROM trips
        WHERE source = 'energydata'
          AND end_ts >= :since
          AND start_ts >= :sinceStart
          AND odometer_start_km IS NULL
          AND odometer_end_km IS NULL
    """)
    suspend fun getEnergyDataTripsWithoutOdometer(since: Long, sinceStart: Long): List<TripEntity>

    /** Narrow SOC projection for time-weighted average SOC calculation. */
    @Query("""
        SELECT start_ts AS startTs, end_ts AS endTs, soc_start AS socStart, soc_end AS socEnd
        FROM trips
        WHERE soc_start IS NOT NULL OR soc_end IS NOT NULL
    """)
    suspend fun getSocSpans(): List<TripSocSpan>

    /** Recalculation input: trips inside the range that carry kWh or (DM-i) litres to price. */
    @Query("""
        SELECT * FROM trips
        WHERE start_ts >= :from AND start_ts <= :to AND (kwh_consumed IS NOT NULL OR fuel_liters > 0)
        ORDER BY start_ts ASC
    """)
    suspend fun getWithEnergyInRange(from: Long, to: Long): List<TripEntity>

    @Query("DELETE FROM trips WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM trips WHERE COALESCE(distance_km, 0.0) = 0.0 AND source = 'energydata'")
    suspend fun deleteZeroKmTrips(): Int

    /** Odometer fill that never overwrites: a row whose odometer became known meanwhile is left alone. */
    @Query("""
        UPDATE trips SET odometer_start_km = :startKm, odometer_end_km = :endKm
        WHERE id = :id AND odometer_start_km IS NULL AND odometer_end_km IS NULL
    """)
    suspend fun fillOdometerIfEmpty(id: Long, startKm: Double?, endKm: Double?): Int

    @Query("""
        SELECT * FROM trips
        WHERE distance_km >= 1
          AND kwh_consumed > 0
          AND (kwh_consumed * 100.0 / distance_km) <= 50
        ORDER BY start_ts DESC LIMIT :limit
    """)
    suspend fun getRecentForEma(limit: Int = 10): List<TripEntity>

    @Query("""
        SELECT * FROM trips
        WHERE distance_km >= :minKm
          AND kwh_consumed > 0
          AND (kwh_consumed * 100.0 / distance_km) BETWEEN 3.0 AND 100.0
        ORDER BY start_ts DESC LIMIT :limit
    """)
    suspend fun getRecentForEmaFiltered(minKm: Double, limit: Int): List<TripEntity>

    /** Trip 1/2 counter aggregate since a reset anchor. Filter is by trip END so the
     *  trip a reset happened inside still lands in the counter whole — the caller
     *  subtracts the pre-reset correction ONLY once the straddling row actually lands
     *  (straddling* buckets), and never more than the straddling row contributed.
     *  Idle (parking drain) rows are zero-km trips written by HistoryImporter —
     *  their kWh/cost is inside the totals; the idle bucket only splits it out for
     *  display. Only driving rows are counted in straddling buckets: corrections always
     *  describe driving sessions, never idle drain.
     *  Landed-session buckets (landedSession*) = driving rows already written to Room
     *  for the current live session (start_ts >= :sessionStart). The live contribution
     *  in compute() is treated as the not-yet-landed remainder: live - landedSession,
     *  clamped >= 0. This prevents double-counting when TripRecorder closes a trip at
     *  the DRIVE->ACC transition while the live session is still active (powerState >= 1).
     *  Window integrity is guaranteed by the TrackingService liveWholeSession flag: when
     *  the flag is false the counter suppresses live km/kWh entirely (Room-only mode).
     *  @param sessionStart lower bound of the live-session window; Long.MAX_VALUE when no
     *  active session (DAO returns zero for all landedSession buckets). */
    @Query(
        """
        SELECT COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from THEN distance_km ELSE 0.0 END), 0.0) AS totalKm,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from THEN kwh_consumed ELSE 0.0 END), 0.0) AS totalKwh,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from THEN cost ELSE 0.0 END), 0.0) AS totalCost,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND COALESCE(distance_km, 0) > 0 THEN COALESCE(kwh_consumed, 0) ELSE 0 END), 0.0) AS drivingKwh,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND distance_km IS NOT NULL AND distance_km <= 0 THEN COALESCE(kwh_consumed, 0) ELSE 0 END), 0.0) AS idleKwh,
               COUNT(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND COALESCE(distance_km, 0) > 0 THEN 1 END) AS tripCount,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND COALESCE(distance_km, 0) > 0 AND end_ts IS NOT NULL THEN end_ts - start_ts ELSE 0 END), 0) AS drivingMs,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts < :from AND COALESCE(distance_km, 0) > 0 THEN COALESCE(distance_km, 0) ELSE 0 END), 0.0) AS straddlingKm,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts < :from AND COALESCE(distance_km, 0) > 0 THEN COALESCE(kwh_consumed, 0) ELSE 0 END), 0.0) AS straddlingKwh,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts < :from AND COALESCE(distance_km, 0) > 0 AND end_ts IS NOT NULL THEN end_ts - start_ts ELSE 0 END), 0) AS straddlingMs,
               COUNT(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts < :from AND COALESCE(distance_km, 0) > 0 THEN 1 END) AS straddlingTripCount,
               COALESCE(SUM(CASE WHEN start_ts >= :sessionStart AND COALESCE(distance_km, 0) > 0 THEN COALESCE(distance_km, 0) ELSE 0 END), 0.0) AS landedSessionKm,
               COALESCE(SUM(CASE WHEN start_ts >= :sessionStart AND COALESCE(distance_km, 0) > 0 THEN COALESCE(kwh_consumed, 0) ELSE 0 END), 0.0) AS landedSessionKwh,
               COALESCE(SUM(CASE WHEN start_ts >= :sessionStart AND COALESCE(distance_km, 0) > 0 AND end_ts IS NOT NULL THEN end_ts - start_ts ELSE 0 END), 0) AS landedSessionMs,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts >= :sessionStart AND COALESCE(distance_km, 0) > 0 AND end_ts IS NOT NULL THEN end_ts - start_ts ELSE 0 END), 0) AS landedPostResetMs,
               COALESCE(SUM(CASE
                   WHEN COALESCE(end_ts, start_ts) >= :from AND COALESCE(distance_km, 0) > 0 AND exterior_temp IS NOT NULL AND exterior_temp_end IS NOT NULL THEN (exterior_temp + exterior_temp_end) / 2.0
                   WHEN COALESCE(end_ts, start_ts) >= :from AND COALESCE(distance_km, 0) > 0 AND exterior_temp IS NOT NULL THEN CAST(exterior_temp AS REAL)
                   WHEN COALESCE(end_ts, start_ts) >= :from AND COALESCE(distance_km, 0) > 0 AND exterior_temp_end IS NOT NULL THEN CAST(exterior_temp_end AS REAL)
                   ELSE 0.0
               END), 0.0) AS tempSum,
               COUNT(CASE
                   WHEN COALESCE(end_ts, start_ts) >= :from AND COALESCE(distance_km, 0) > 0 AND (exterior_temp IS NOT NULL OR exterior_temp_end IS NOT NULL) THEN 1
               END) AS tempCount,
               COALESCE(SUM(CASE
                   WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts < :from AND COALESCE(distance_km, 0) > 0 AND exterior_temp IS NOT NULL AND exterior_temp_end IS NOT NULL THEN (exterior_temp + exterior_temp_end) / 2.0
                   WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts < :from AND COALESCE(distance_km, 0) > 0 AND exterior_temp IS NOT NULL THEN CAST(exterior_temp AS REAL)
                   WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts < :from AND COALESCE(distance_km, 0) > 0 AND exterior_temp_end IS NOT NULL THEN CAST(exterior_temp_end AS REAL)
                   ELSE 0.0
               END), 0.0) AS straddlingTempSum,
               COUNT(CASE
                   WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts < :from AND COALESCE(distance_km, 0) > 0 AND (exterior_temp IS NOT NULL OR exterior_temp_end IS NOT NULL) THEN 1
               END) AS straddlingTempCount,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND kwh_consumed IS NOT NULL THEN distance_km ELSE 0.0 END), 0.0) AS kwhKm,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND start_ts < :from AND COALESCE(distance_km, 0) > 0 AND kwh_consumed IS NOT NULL THEN distance_km ELSE 0.0 END), 0.0) AS straddlingKwhKm,
               COALESCE(SUM(CASE WHEN start_ts >= :sessionStart AND COALESCE(distance_km, 0) > 0 AND kwh_consumed IS NOT NULL THEN distance_km ELSE 0.0 END), 0.0) AS landedSessionKwhKm,
               COALESCE(SUM(CASE WHEN COALESCE(end_ts, start_ts) >= :from AND distance_km IS NOT NULL THEN COALESCE(kwh_consumed, 0) ELSE 0 END), 0.0) AS knownDistKwh
        FROM trips WHERE end_ts >= :from OR (end_ts IS NULL AND start_ts >= :from) OR start_ts >= :sessionStart
        """
    )
    fun observeCounterStats(from: Long, sessionStart: Long): Flow<TripCounterStats>

    /**
     * Driving totals already landed in Room for the current live session ([sessionStart]).
     * Queries [trips] directly via `index_trips_start_ts` without running the full counter query.
     */
    @Query(
        """
        SELECT COALESCE(SUM(CASE WHEN COALESCE(distance_km, 0) > 0 THEN COALESCE(distance_km, 0) ELSE 0 END), 0.0) AS km,
               COALESCE(SUM(CASE WHEN COALESCE(distance_km, 0) > 0 THEN COALESCE(kwh_consumed, 0) ELSE 0 END), 0.0) AS kwh,
               COALESCE(SUM(CASE WHEN COALESCE(distance_km, 0) > 0 AND end_ts IS NOT NULL THEN end_ts - start_ts ELSE 0 END), 0) AS ms
        FROM trips
        WHERE start_ts >= :sessionStart
        """
    )
    suspend fun getLandedSessionTotals(sessionStart: Long): LandedSessionTotals

    @Query(
        "SELECT EXISTS(SELECT 1 FROM trips WHERE start_ts >= :from AND start_ts <= :to " +
            "AND distance_km > :minKm AND distance_km < :maxKm)",
    )
    fun observeHasDrivingTripInRange(
        from: Long,
        to: Long,
        minKm: Double,
        maxKm: Double = 50_000.0,
    ): Flow<Boolean>
}

data class TripWindow(
    val id: Long,
    val startTs: Long,
    val endTs: Long,
)

data class LandedSessionTotals(
    val km: Double,
    val kwh: Double,
    val ms: Long,
)

data class LinkedTripRef(
    val id: Long,
    val bydId: Long,
    val startTs: Long,
)

data class LinkedTripStats(
    val maxBydId: Long?,
    val maxStartTs: Long?,
    val minStartTs: Long?,
    val cnt: Int,
)

data class TripSocSpan(
    val startTs: Long,
    val endTs: Long?,
    val socStart: Int?,
    val socEnd: Int?,
)

data class TripSummary(
    val totalKm: Double,
    val totalKwh: Double,
    val tripCount: Int = 0,
    val totalCost: Double = 0.0,
    val totalFuelLiters: Double = 0.0,
    val totalFuelCost: Double = 0.0,
    val kwhKm: Double = totalKm,
    val knownDistKwh: Double = totalKwh,
)

data class TripCounterStats(
    val totalKm: Double,
    val totalKwh: Double,
    val totalCost: Double,
    val drivingKwh: Double,
    val idleKwh: Double,
    val tripCount: Int,
    val drivingMs: Long,
    /** Km contributed by the trip that straddled the reset anchor (start_ts < from, driving only).
     *  Zero when no such trip has landed yet. Used as the cap on Room-side correction subtraction
     *  so a lost straddling trip never makes the correction bite into later trips. */
    val straddlingKm: Double,
    /** kWh contributed by the straddling trip (same row as straddlingKm). */
    val straddlingKwh: Double,
    /** Duration ms contributed by the straddling trip (same row as straddlingKm). */
    val straddlingMs: Long,
    /** Number of driving rows straddling the reset anchor (same rows as straddlingKm);
     *  subtracted from tripCount when the reset excludes the straddling row whole. */
    val straddlingTripCount: Int,
    /** Km from driving rows already written to Room for the current live session
     *  (start_ts >= sessionStart). Subtracted from the live contribution so Room and live
     *  don't double-count the same trip when TripRecorder closes at DRIVE→ACC while the
     *  session is still alive. Zero when sessionStart = Long.MAX_VALUE (no active session). */
    val landedSessionKm: Double,
    /** kWh from driving rows already landed for the current live session. */
    val landedSessionKwh: Double,
    /** Duration ms from driving rows already landed for the current live session. */
    val landedSessionMs: Long,
    /** Sum of per-trip mean outside temperatures (°C) across driving rows with a recorded temp. */
    val tempSum: Double = 0.0,
    /** Number of driving rows contributing to [tempSum]. */
    val tempCount: Int = 0,
    /** Same as [tempSum], restricted to straddling driving rows (start_ts < from). */
    val straddlingTempSum: Double = 0.0,
    /** Number of straddling driving rows contributing to [straddlingTempSum]. */
    val straddlingTempCount: Int = 0,
    /** Distance (km) across rows that have a recorded kWh reading (consumption denominator). */
    val kwhKm: Double = totalKm,
    /** Same as [kwhKm], restricted to straddling driving rows (start_ts < from). */
    val straddlingKwhKm: Double = straddlingKm,
    /** Same as [kwhKm], restricted to landed driving rows of the current session. */
    val landedSessionKwhKm: Double = landedSessionKm,
    /** Energy (kWh) across rows with a known distance (driving + confirmed zero-km idle). */
    val knownDistKwh: Double = drivingKwh + idleKwh,
    /** Duration ms from driving rows of the current live session that ended at or after the reset anchor. */
    val landedPostResetMs: Long = landedSessionMs,
)
