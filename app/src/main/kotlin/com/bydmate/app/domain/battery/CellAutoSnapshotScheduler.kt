package com.bydmate.app.domain.battery

import kotlin.math.abs

/**
 * Which stored snapshot a capture fills: the day's first honest rest, a second one once the pack
 * has warmed up, or one the driver took by opening the cells window.
 */
enum class AutoSnapshotSlot { REST, WARM, MANUAL }

/** The live conditions of one tick, as the scheduler needs them. */
data class AutoSnapshotSample(
    val elapsedMs: Long,
    val dayKey: String,
    val gearIsPark: Boolean,
    val speedKmh: Double,
    val currentA: Double,
    val isCharging: Boolean,
    val soc: Int?,
    val batTempAvgC: Int?,
)

/**
 * Decides when the app takes its automatic cell snapshots: at most two a day, so the car is not
 * loaded with stream reads. REST is taken at the first honest moment of the day; WARM once the
 * pack is [WARM_DELTA_C] warmer than at REST and the car has stood honestly for [WARM_HOLD_MS],
 * which gives the history the same cells at two temperatures. A manual snapshot from the cells
 * window is kept at most once per [MANUAL_COOLDOWN_MS] within a day.
 *
 * Not thread-safe: the caller serialises the calls.
 */
class CellAutoSnapshotScheduler {

    companion object {
        /** Stricter than the abort limit, so a capture does not start on the edge of it. */
        const val TRIGGER_MAX_CURRENT_A = 5.0
        const val ABORT_MAX_CURRENT_A = 10.0
        const val WARM_HOLD_MS = 120_000L
        const val WARM_DELTA_C = 5
        const val MANUAL_COOLDOWN_MS = 3_600_000L
    }

    private var dayKey: String? = null
    private var hasRest = false
    private var restBatTempC: Int? = null
    private var hasWarm = false
    private var manualDayKey: String? = null
    private var lastManualElapsedMs: Long? = null
    private var honestSinceMs: Long? = null

    /**
     * Keeps the WARM rest hold continuous: any tick that is not an honest rest restarts it. Fed
     * on every tick, also those that cannot start a capture (window open, capture running).
     * True when the tick is an honest rest.
     */
    fun observeRestContinuity(sample: AutoSnapshotSample): Boolean {
        val honest = isTriggerHonest(sample)
        honestSinceMs = if (honest) honestSinceMs ?: sample.elapsedMs else null
        return honest
    }

    /** The slot to capture now, or null. */
    fun checkAutoTrigger(sample: AutoSnapshotSample): AutoSnapshotSlot? {
        rollDay(sample.dayKey)
        if (!observeRestContinuity(sample)) return null
        val since = honestSinceMs ?: return null
        if (!hasRest) return AutoSnapshotSlot.REST
        if (hasWarm) return null
        val restTemp = restBatTempC ?: return null
        val temp = sample.batTempAvgC ?: return null
        if (temp - restTemp < WARM_DELTA_C) return null
        return if (sample.elapsedMs - since >= WARM_HOLD_MS) AutoSnapshotSlot.WARM else null
    }

    /** True when a running capture has to stop: the car moved, plugged in, or draws real current. */
    fun shouldAbortCapture(sample: AutoSnapshotSample): Boolean =
        !sample.gearIsPark ||
            sample.speedKmh > CellAnalyzer.MAX_PARKED_SPEED_KMH ||
            sample.isCharging ||
            abs(sample.currentA) > ABORT_MAX_CURRENT_A

    fun markCaptured(slot: AutoSnapshotSlot, dayKey: String, batTempAvgC: Int?, elapsedMs: Long) {
        rollDay(dayKey)
        when (slot) {
            AutoSnapshotSlot.REST -> {
                hasRest = true
                restBatTempC = batTempAvgC
            }
            AutoSnapshotSlot.WARM -> hasWarm = true
            AutoSnapshotSlot.MANUAL -> {
                manualDayKey = dayKey
                lastManualElapsedMs = elapsedMs
            }
        }
    }

    /** Restores the day from the stored snapshots, so a process restart does not repeat them. */
    fun seedDayState(
        dayKey: String,
        hasRest: Boolean,
        restBatTempC: Int?,
        hasWarm: Boolean,
        lastManualElapsedMs: Long?,
    ) {
        this.dayKey = dayKey
        this.hasRest = hasRest
        this.restBatTempC = restBatTempC
        this.hasWarm = hasWarm
        if (lastManualElapsedMs != null) {
            manualDayKey = dayKey
            this.lastManualElapsedMs = lastManualElapsedMs
        }
    }

    fun canSaveManualSnapshot(elapsedMs: Long, dayKey: String): Boolean {
        val last = lastManualElapsedMs
        if (manualDayKey != dayKey || last == null) return true
        return elapsedMs - last >= MANUAL_COOLDOWN_MS
    }

    private fun rollDay(key: String) {
        if (dayKey == key) return
        dayKey = key
        hasRest = false
        restBatTempC = null
        hasWarm = false
    }

    private fun isTriggerHonest(s: AutoSnapshotSample): Boolean =
        s.gearIsPark &&
            s.speedKmh <= CellAnalyzer.MAX_PARKED_SPEED_KMH &&
            !s.isCharging &&
            abs(s.currentA) <= TRIGGER_MAX_CURRENT_A &&
            s.soc != null && s.soc in CellAnalyzer.SOC_BAND_MIN..CellAnalyzer.SOC_BAND_MAX
}
