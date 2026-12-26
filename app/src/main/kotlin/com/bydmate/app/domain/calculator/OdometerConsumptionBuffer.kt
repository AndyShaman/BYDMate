package com.bydmate.app.domain.calculator

import com.bydmate.app.data.local.dao.OdometerSampleDao
import com.bydmate.app.data.local.entity.OdometerSampleEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Singleton

data class BufferStatus(
    val rowCount: Int,
    val newestMileageKm: Double?,
    val oldestMileageKm: Double?,
    val recentAvg: Double,
    val shortAvg: Double?,
)

/**
 * Persistent rolling window of (mileage, totalElec, soc, sessionId, ts) snapshots.
 * Single source of truth for widget consumption display, trend arrow, and range
 * estimation. See spec 3.1 for algorithm details.
 *
 * SessionId boundary: pairs of consecutive samples (by mileage ASC) with
 * different sessionId values are skipped during averaging — they straddle an
 * ignition cycle, so the energy delta does not reflect "consumption while
 * driving" (could be overnight BMS drain, AC charging, etc).
 */
@Singleton
class OdometerConsumptionBuffer(
    private val dao: OdometerSampleDao,
    private val fallbackEmaProvider: suspend () -> Double,
) : ConsumptionAvgSource {
    private val mutex = Mutex()
    // In-memory mirror of the rolling window, lazily loaded once from SQLite.
    // Guarded by [mutex] so onSample/recentAvg/shortAvg never race and ticks with
    // unchanged mileage or repeated reads pay zero SQLite queries.
    private var cachedWindow: ArrayList<OdometerSampleEntity>? = null

    private suspend fun ensureLoadedLocked(): ArrayList<OdometerSampleEntity> {
        cachedWindow?.let { return it }
        com.bydmate.app.diagnostics.PerfMetrics.recordSqlRead()
        val loaded = ArrayList(dao.windowFrom(0.0))
        cachedWindow = loaded
        return loaded
    }

    suspend fun onSample(
        mileage: Double?,
        totalElec: Double?,
        socPercent: Int?,
        sessionId: Long?,
    ): Unit = mutex.withLock {
        // Charging is handled by the built-in delta guards: mileage stays constant
        // during charging, so MIN_MILEAGE_DELTA suppresses inserts and dKm<=0
        // skips the pair during averaging. An explicit isCharging flag was
        // dropped in v2.4.7 because chargeGunState semantics differ per model
        // and the mis-detection silently blocked all driving samples.
        if (mileage == null) return@withLock
        // DiPlus startup race: occasionally returns Mileage:0 before the CAN
        // bus delivers the real odometer. Persisting that zero would poison
        // the buffer permanently — every real reading afterwards looks like a
        // jump > 100 km and gets rejected. Real BYD vehicles always report
        // odometers far above 1 km, so a sub-1-km reading is always a glitch.
        if (mileage < MIN_VALID_ODOMETER_KM) return@withLock
        val window = ensureLoadedLocked()
        val prev = window.lastOrNull()
        if (prev != null) {
            if (mileage < prev.mileageKm) return@withLock // odometer regression
            if (mileage - prev.mileageKm > 100.0) {
                // Unrealistic jump: prev row is stale (corrupt baseline from a
                // legacy startup-race or a DiPars hiccup). Wipe and re-anchor
                // on the new reading instead of silently rejecting forever.
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    com.bydmate.app.diagnostics.PerfMetrics.recordSqlWrite()
                    dao.clear()
                    window.clear()
                }
            } else {
                val sameSession = prev.sessionId == sessionId
                val tinyMove = mileage - prev.mileageKm < MIN_MILEAGE_DELTA
                if (sameSession && tinyMove) return@withLock // spam suppression
            }
        }
        val entity = OdometerSampleEntity(
            mileageKm = mileage,
            totalElecKwh = totalElec,
            socPercent = socPercent,
            sessionId = sessionId,
            timestamp = System.currentTimeMillis(),
        )
        // Keep SQLite mutation and in-memory rolling window atomic even if caller cancels mid-write.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            com.bydmate.app.diagnostics.PerfMetrics.recordSqlWrite()
            dao.insert(entity)
            window.add(entity)
            val cutoff = mileage - WINDOW_KM - TRIM_HYSTERESIS_KM
            if (window.first().mileageKm < cutoff) {
                com.bydmate.app.diagnostics.PerfMetrics.recordSqlWrite()
                dao.trimBelow(cutoff)
                window.removeAll { it.mileageKm < cutoff }
            }
            if (window.size > MAX_BUFFER_ROWS) {
                val excess = window.size - MAX_BUFFER_ROWS
                com.bydmate.app.diagnostics.PerfMetrics.recordSqlWrite()
                dao.deleteOldest(excess)
                window.subList(0, excess).clear()
            }
        }
    }

    override suspend fun recentAvgConsumption(): Double = mutex.withLock { computeAvg(WINDOW_KM, fallbackOnShort = true) }

    suspend fun shortAvgConsumption(): Double? = mutex.withLock {
        val v = computeAvg(SHORT_WINDOW_KM, fallbackOnShort = false)
        if (v.isNaN()) null else v
    }

    /**
     * One-shot cleanup for buffers poisoned by the v2.4.5–v2.4.7 startup race
     * (DiPars returned `Mileage:0` on first poll and the row stuck around).
     * Returns the number of rows cleared so the caller can log it. Safe to
     * call on every service start — no-op when the buffer is already healthy.
     */
    suspend fun cleanupCorruptStartupRows(): Int = mutex.withLock {
        val all = ensureLoadedLocked()
        val oldest = all.firstOrNull() ?: return@withLock 0
        if (oldest.mileageKm < MIN_VALID_ODOMETER_KM) {
            val n = all.size
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                com.bydmate.app.diagnostics.PerfMetrics.recordSqlWrite()
                dao.clear()
                all.clear()
            }
            n
        } else {
            0
        }
    }

    suspend fun status(): BufferStatus = mutex.withLock {
        val all = ensureLoadedLocked()
        BufferStatus(
            rowCount = all.size,
            newestMileageKm = all.lastOrNull()?.mileageKm,
            oldestMileageKm = all.firstOrNull()?.mileageKm,
            recentAvg = computeAvgUnlocked(all, WINDOW_KM, fallbackOnShort = true),
            shortAvg = run {
                val v = computeAvgUnlocked(all, SHORT_WINDOW_KM, fallbackOnShort = false)
                if (v.isNaN()) null else v
            },
        )
    }

    private suspend fun computeAvg(windowKm: Double, fallbackOnShort: Boolean): Double {
        val window = ensureLoadedLocked()
        val newest = window.lastOrNull() ?: return if (fallbackOnShort) fallbackEmaProvider() else Double.NaN
        val minMileage = newest.mileageKm - windowKm
        var startIdx = 0
        while (startIdx < window.size && window[startIdx].mileageKm < minMileage) {
            startIdx++
        }
        return computeAvgUnlocked(window, windowKm, fallbackOnShort, startIdx)
    }

    private suspend fun computeAvgUnlocked(
        samples: List<OdometerSampleEntity>,
        windowKm: Double,
        fallbackOnShort: Boolean,
        startIdx: Int = 0,
    ): Double {
        if (samples.size - startIdx < 2) return if (fallbackOnShort) fallbackEmaProvider() else Double.NaN
        var totalKm = 0.0
        var totalKwh = 0.0
        for (i in (startIdx + 1)..samples.lastIndex) {
            val prev = samples[i - 1]
            val cur = samples[i]
            val dKm = validPairKm(prev, cur) ?: continue
            val dKwh = validPairKwh(prev, cur) ?: continue
            totalKm += dKm
            totalKwh += dKwh
        }
        // windowFrom(newest - SHORT_WINDOW_KM) returns samples with mileage_km >=
        // newest - SHORT_WINDOW_KM, but the oldest such sample almost never sits
        // exactly on that boundary — poll-jitter at real speeds makes
        // oldest_in_window a hair above the cut, so totalKm = (last -
        // oldest_in_window) is typically slightly under SHORT_WINDOW_KM. On top of
        // that, regen / idle pairs inside the window are skipped, shrinking the
        // valid distance further. The window was widened to 3 km (v3.1.x) so a
        // regen tail no longer starves it below the threshold. Requiring totalKm
        // == SHORT_WINDOW_KM here would reject the window most of the time and the
        // widget would oscillate between coloured arrow and grey "no trend" all
        // trip long. 1.5 km of valid pair data is enough to call the short-window
        // trend.
        val minOk = if (fallbackOnShort) MIN_BUFFER_KM else MIN_SHORT_BUFFER_KM
        if (totalKm < minOk) return if (fallbackOnShort) fallbackEmaProvider() else Double.NaN
        return totalKwh / totalKm * 100.0
    }

    private fun validPairKm(prev: OdometerSampleEntity, cur: OdometerSampleEntity): Double? {
        if (prev.sessionId != cur.sessionId) return null
        val dKm = cur.mileageKm - prev.mileageKm
        return dKm.takeIf { it > 0.0 }
    }

    private fun validPairKwh(prev: OdometerSampleEntity, cur: OdometerSampleEntity): Double? {
        val pe = prev.totalElecKwh ?: return null
        val ce = cur.totalElecKwh ?: return null
        val dKwh = ce - pe
        return dKwh.takeIf { it >= 0.0 }
    }

    companion object {
        const val WINDOW_KM = 25.0
        const val SHORT_WINDOW_KM = 3.0
        const val MIN_BUFFER_KM = 5.0
        const val MIN_SHORT_BUFFER_KM = 1.5
        const val MIN_MILEAGE_DELTA = 0.05
        const val MAX_BUFFER_ROWS = 500
        const val TRIM_HYSTERESIS_KM = 1.0
        const val MIN_VALID_ODOMETER_KM = 1.0
    }
}
