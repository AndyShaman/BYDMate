package com.bydmate.app.data.repository

import android.util.Log
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.dao.DailyBatterySnapshotDao
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.vehicle.VehicleApi
import com.bydmate.app.domain.battery.DailyBatteryRules
import com.bydmate.app.domain.battery.V12NoiseFilter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.ContinuationInterceptor

/**
 * Keeps one battery_snapshots row per day without a charge behind it: the day's lowest confirmed
 * 12 V (the resting voltage before the DC-DC lifts it to 13.9 V), the BMS SoH and the odometer.
 * The 12 V trend on «Зарядки» and the early 12 V warning read these rows.
 *
 * Fed with every poll tick; Room is touched only when today has no row yet, when the confirmed
 * minimum went down, or when the odometer or a BMS SoH first became available that day. The SoH
 * is one BMS read a day (retried every [SOH_RETRY_MS] while it has none), never derived.
 */
@Singleton
class DailyBatteryRecorder internal constructor(
    private val batterySnapshotDao: BatterySnapshotDao,
    private val dailyDao: DailyBatterySnapshotDao,
    private val vehicleApi: VehicleApi,
    private val batteryHealthRepository: BatteryHealthRepository,
    ioScope: CoroutineScope,
) {
    @Inject constructor(
        batterySnapshotDao: BatterySnapshotDao,
        dailyDao: DailyBatterySnapshotDao,
        vehicleApi: VehicleApi,
        batteryHealthRepository: BatteryHealthRepository,
    ) : this(batterySnapshotDao, dailyDao, vehicleApi, batteryHealthRepository, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    private data class DayRow(val dayKey: String, val id: Long, val min12v: Double?, val soh: Double?, val odometerKm: Double?)

    // Only the dispatcher is taken: the recorder owns its jobs for the life of the process.
    private val scope = CoroutineScope(SupervisorJob() + (ioScope.coroutineContext[ContinuationInterceptor] ?: Dispatchers.IO))
    private val filter = V12NoiseFilter()
    private val lock = Any()

    // Guarded by [lock].
    private var dayKey: String? = null
    private var observedMin: Double? = null
    private var written: DayRow? = null
    private var job: Job? = null
    private var lastSohAttemptMs = 0L

    /** Called on the poll tick; cheap unless the day's row has to change. */
    fun onSample(data: DiParsData, nowMs: Long = System.currentTimeMillis()) {
        val confirmed = filter.accept(data.voltage12v)
        val key = dayKeyOf(nowMs)
        synchronized(lock) {
            if (key != dayKey) {
                dayKey = key
                observedMin = null
                written = null
            }
            observedMin = DailyBatteryRules.mergeDailyMin12v(observedMin, confirmed)
            if (job?.isActive == true) return
            val row = written
            val readSoh = row?.soh == null && nowMs - lastSohAttemptMs >= SOH_RETRY_MS
            if (row != null && !readSoh && !changes(row, observedMin, data)) return
            if (readSoh) lastSohAttemptMs = nowMs
            val min = observedMin
            job = scope.launch {
                runCatching { sync(key, data, min, readSoh, nowMs) }
                    .onFailure { Log.w(TAG, "daily row failed: ${it.message}") }
            }
        }
    }

    /** A lower confirmed 12 V, or the odometer the row still lacks. */
    private fun changes(row: DayRow, min: Double?, data: DiParsData): Boolean =
        (min != null && (row.min12v == null || min < row.min12v)) ||
            (row.odometerKm == null && data.mileage != null)

    private suspend fun sync(key: String, data: DiParsData, min: Double?, readSoh: Boolean, nowMs: Long) {
        val (start, end) = dayBounds(nowMs)
        val stored = synchronized(lock) { written }?.takeIf { it.dayKey == key }
            ?: dailyDao.getDailyBetween(start, end)?.let {
                DayRow(key, it.id, it.voltage12v, DailyBatteryRules.validBmsSoh(it.sohPercent), it.odometerKm)
            }
        val soh = stored?.soh ?: if (readSoh) readBmsSoh() else null
        val merged = DailyBatteryRules.mergeDailyMin12v(stored?.min12v, min)
        val odometer = stored?.odometerKm ?: data.mileage
        val next = if (stored == null) {
            insertRow(DayRow(key, 0L, merged, soh, odometer), data, nowMs)
        } else {
            val changed = merged != stored.min12v || soh != stored.soh || odometer != stored.odometerKm
            if (changed) {
                dailyDao.updateDaily(stored.id, merged, soh, odometer, data.exteriorTemp)
                Log.i(TAG, "daily row $key: 12v=$merged soh=$soh odo=$odometer")
            }
            DayRow(key, stored.id, merged, soh, odometer)
        }
        // A SoH just read from the BMS is the newest one: the range estimate reads it from the cache.
        if (soh != null && soh != stored?.soh) batteryHealthRepository.updateCachedSoh(soh)
        synchronized(lock) { if (dayKey == key) written = next }
    }

    private suspend fun insertRow(row: DayRow, data: DiParsData, nowMs: Long): DayRow {
        val id = batterySnapshotDao.insert(
            BatterySnapshotEntity(
                timestamp = nowMs,
                odometerKm = row.odometerKm,
                socStart = data.soc ?: 0,
                socEnd = data.soc ?: 0,
                kwhCharged = 0.0,
                sohPercent = row.soh,
                voltage12v = row.min12v,
                extTemp = data.exteriorTemp,
            )
        )
        Log.i(TAG, "daily row ${row.dayKey} created: 12v=${row.min12v} soh=${row.soh} odo=${row.odometerKm}")
        return row.copy(id = id)
    }

    private suspend fun readBmsSoh(): Double? =
        runCatching { vehicleApi.readBatterySnapshot()?.sohPercent?.toDouble() }
            .getOrNull()
            ?.let(DailyBatteryRules::validBmsSoh)

    private fun dayKeyOf(ms: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))

    private fun dayBounds(ms: Long): Pair<Long, Long> {
        val cal = Calendar.getInstance().apply {
            timeInMillis = ms
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        cal.add(Calendar.DAY_OF_MONTH, 1)
        return start to cal.timeInMillis
    }

    private companion object {
        const val TAG = "DailyBattery"
        const val SOH_RETRY_MS = 10 * 60_000L
    }
}
