package com.bydmate.app.data.repository

import android.os.SystemClock
import android.util.Log
import com.bydmate.app.data.local.dao.CellSnapshotDao
import com.bydmate.app.data.local.entity.CellSnapshotEntity
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.domain.battery.AutoSnapshotSample
import com.bydmate.app.domain.battery.AutoSnapshotSlot
import com.bydmate.app.domain.battery.CellAnalyzer
import com.bydmate.app.domain.battery.CellAutoSnapshotScheduler
import com.bydmate.app.domain.battery.CellBlobCodec
import com.bydmate.app.helper.cells.CellListenResult
import com.bydmate.app.helper.cells.CellPackValidator
import com.bydmate.app.helper.cells.CellStreamProtocol
import com.bydmate.app.helper.cells.CellStreamSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** What the cells window shows: waiting for the first frames, live cells, or nothing to show. */
sealed interface CellLiveState {
    data object Idle : CellLiveState
    data class Collecting(val snapshot: CellStreamSnapshot?) : CellLiveState
    data class Live(val snapshot: CellStreamSnapshot) : CellLiveState
    data object Unavailable : CellLiveState
}

/**
 * The one owner of the daemon's per-cell stream in the app. The cells window and the automatic
 * captures both need it, and the daemon has a single listener, so they take turns under
 * [streamMutex]: opening the window cancels a running capture, and no capture starts while the
 * window is open.
 *
 * Automatic captures ([CellAutoSnapshotScheduler]): at most two a day, each one a bounded ~4 s
 * listen with three polls, aborted as soon as the car moves, plugs in or draws real current, and
 * the listener is always switched off again. A daemon that is down or a firmware without the
 * stream ends the attempts for the session.
 */
@Singleton
class CellSnapshotCoordinator @Inject constructor(
    private val helperClient: HelperClient,
    private val cellSnapshotDao: CellSnapshotDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val streamMutex = Mutex()
    private val scheduler = CellAutoSnapshotScheduler()

    private val _live = MutableStateFlow<CellLiveState>(CellLiveState.Idle)
    val live: StateFlow<CellLiveState> = _live.asStateFlow()

    @Volatile private var lastSample: DiParsData? = null
    @Volatile private var unsupported = false
    @Volatile private var windowOpen = false
    @Volatile private var declaredCounts: Pair<Int, Int>? = null

    // Touched on the tick and by the jobs below; guarded by [scheduler].
    private var liveJob: Job? = null
    private var captureJob: Job? = null
    private var seedJob: Job? = null
    private var seededDay: String? = null
    private var retryAfterElapsedMs = 0L

    /** The cells window opened: poll the stream live until [closeWindow]. */
    fun openWindow() {
        windowOpen = true
        _live.value = CellLiveState.Collecting(null)
        val previous = synchronized(scheduler) { liveJob }
        val job = scope.launch {
            previous?.cancelAndJoin()
            synchronized(scheduler) { captureJob }?.cancelAndJoin()
            runCatching { runLive() }.onFailure {
                Log.w(TAG, "window stream failed: ${it.message}")
                _live.value = CellLiveState.Unavailable
            }
        }
        synchronized(scheduler) { liveJob = job }
    }

    /** The window closed: stop the stream now, and keep a manual snapshot if the moment was honest. */
    fun closeWindow() {
        windowOpen = false
        val last = (_live.value as? CellLiveState.Live)?.snapshot
        val job = synchronized(scheduler) { liveJob.also { liveJob = null } }
        scope.launch {
            job?.cancelAndJoin()
            _live.value = CellLiveState.Idle
            if (last != null) saveManual(last)
        }
    }

    /** Poll tick while the window is closed: maybe start an automatic capture. */
    fun onLiveSample(data: DiParsData) {
        lastSample = data
        if (unsupported || windowOpen) return
        val elapsed = SystemClock.elapsedRealtime()
        val day = dayKeyOf(System.currentTimeMillis())
        synchronized(scheduler) {
            if (captureJob?.isActive == true || seedJob?.isActive == true) return
            if (seededDay != day) {
                seedJob = scope.launch { seedDay(day) }
                return
            }
            if (elapsed < retryAfterElapsedMs) return
            val slot = scheduler.checkAutoTrigger(sampleOf(data, elapsed, day)) ?: return
            captureJob = scope.launch {
                runCatching { capture(slot, day) }.onFailure { Log.w(TAG, "capture $slot failed: ${it.message}") }
            }
        }
    }

    private suspend fun runLive() {
        streamMutex.withLock {
            val started = helperClient.cellStreamListen(true)
            if (started?.status != CellListenResult.STATUS_OK) {
                if (started?.status == CellListenResult.STATUS_UNSUPPORTED) unsupported = true
                _live.value = CellLiveState.Unavailable
                return
            }
            try {
                val (cells, temps) = declared()
                val startedAt = SystemClock.elapsedRealtime()
                while (currentCoroutineContext().isActive && _live.value != CellLiveState.Unavailable) {
                    val snap = helperClient.cellStreamSnapshot(cells, temps)
                    val silent = snap?.framesReceived == 0 &&
                        SystemClock.elapsedRealtime() - startedAt > NO_FRAMES_GIVE_UP_MS
                    _live.value = when {
                        snap == null || silent -> {
                            Log.i(TAG, "window: stream gone or silent, frames=${snap?.framesReceived}")
                            CellLiveState.Unavailable
                        }
                        isComplete(snap.cellsMv) -> CellLiveState.Live(snap)
                        else -> CellLiveState.Collecting(snap)
                    }
                    delay(LIVE_POLL_MS)
                }
            } finally {
                withContext(NonCancellable) { helperClient.cellStreamListen(false) }
            }
        }
    }

    private suspend fun capture(slot: AutoSnapshotSlot, day: String) {
        if (!streamMutex.tryLock()) return
        try {
            val started = helperClient.cellStreamListen(true)
            if (started?.status != CellListenResult.STATUS_OK) {
                // Unsupported is a verdict for the session; a daemon that is down may be back later.
                if (started?.status == CellListenResult.STATUS_UNSUPPORTED) unsupported = true
                backOff("listen ${started?.status}")
                return
            }
            val rounds = mutableListOf<IntArray>()
            var tempsC = IntArray(0)
            try {
                val (cells, temps) = declared()
                repeat(CAPTURE_ROUNDS) {
                    delay(CAPTURE_ROUND_MS)
                    val data = lastSample
                    val abort = windowOpen || data == null || synchronized(scheduler) {
                        scheduler.shouldAbortCapture(sampleOf(data, SystemClock.elapsedRealtime(), day))
                    }
                    if (abort) {
                        Log.i(TAG, "capture $slot aborted: conditions changed")
                        return
                    }
                    val snap = helperClient.cellStreamSnapshot(cells, temps) ?: return@repeat
                    if (isComplete(snap.cellsMv)) {
                        rounds += snap.cellsMv
                        tempsC = snap.tempsC
                    }
                }
            } finally {
                withContext(NonCancellable) { helperClient.cellStreamListen(false) }
            }
            store(slot, day, rounds, tempsC)
        } finally {
            streamMutex.unlock()
        }
    }

    private suspend fun store(slot: AutoSnapshotSlot, day: String, rounds: List<IntArray>, tempsC: IntArray) {
        val data = lastSample
        val cells = CellAnalyzer.aggregateCellRounds(rounds)
        val hv = data?.hvVoltage?.toDouble()
        if (rounds.size < MIN_ROUNDS || !CellPackValidator.isPackSumValid(cells, hv, declaredCounts?.first ?: 0)) {
            backOff("capture $slot invalid: rounds=${rounds.size} cells=${cells.size} hv=$hv")
            return
        }
        val entity = cellSnapshotEntity(slot, day, cells, tempsC, data) ?: return
        cellSnapshotDao.insert(entity)
        synchronized(scheduler) {
            scheduler.markCaptured(slot, day, data?.avgBatTemp, SystemClock.elapsedRealtime())
        }
        Log.i(TAG, "capture $slot stored: cells=${cells.size} delta=${entity.deltaMv} mV honest=${entity.honest}")
    }

    private suspend fun saveManual(snap: CellStreamSnapshot) {
        val data = lastSample ?: return
        val day = dayKeyOf(System.currentTimeMillis())
        val elapsed = SystemClock.elapsedRealtime()
        if (!CellPackValidator.isPackSumValid(snap.cellsMv, data.hvVoltage?.toDouble(), declaredCounts?.first ?: 0)) return
        val entity = cellSnapshotEntity(AutoSnapshotSlot.MANUAL, day, snap.cellsMv, snap.tempsC, data) ?: return
        if (!entity.honest) return
        val allowed = synchronized(scheduler) { scheduler.canSaveManualSnapshot(elapsed, day) }
        if (!allowed) return
        runCatching { cellSnapshotDao.insert(entity) }
            .onSuccess {
                synchronized(scheduler) { scheduler.markCaptured(AutoSnapshotSlot.MANUAL, day, data.avgBatTemp, elapsed) }
                Log.i(TAG, "manual snapshot stored: cells=${snap.cellsMv.size} delta=${entity.deltaMv} mV")
            }
            .onFailure { Log.w(TAG, "manual snapshot failed: ${it.message}") }
    }

    /** Today's stored snapshots into the scheduler, so a restart never repeats REST or WARM. */
    private suspend fun seedDay(day: String) {
        val rows = runCatching { cellSnapshotDao.getForDay(day) }.getOrElse {
            Log.w(TAG, "seed $day failed: ${it.message}")
            return
        }
        val rest = rows.firstOrNull { it.slot == AutoSnapshotSlot.REST.name }
        val manual = rows.lastOrNull { it.slot == AutoSnapshotSlot.MANUAL.name }
        // Stored times are wall clock; the scheduler counts in elapsed time.
        val manualElapsed = manual?.let {
            SystemClock.elapsedRealtime() - (System.currentTimeMillis() - it.timestamp).coerceAtLeast(0L)
        }
        synchronized(scheduler) {
            scheduler.seedDayState(
                dayKey = day,
                hasRest = rest != null,
                restBatTempC = rest?.batTempAvg,
                hasWarm = rows.any { it.slot == AutoSnapshotSlot.WARM.name },
                lastManualElapsedMs = manualElapsed,
            )
            seededDay = day
        }
        Log.i(TAG, "seeded $day: rows=${rows.size}")
    }

    /** Cell and sensor counts the car declares, read once per session; 0 lets the daemon infer them. */
    private suspend fun declared(): Pair<Int, Int> {
        declaredCounts?.let { return it }
        val cells = helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5)?.toInt()
        val temps = helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5)?.toInt()
        val counts = (cells?.takeIf { it in 1..CellStreamProtocol.COUNT_SATURATED } ?: 0) to
            (temps?.takeIf { it in 1..CellStreamProtocol.COUNT_SATURATED } ?: 0)
        if (cells != null && temps != null) declaredCounts = counts
        Log.i(TAG, "declared cells=$cells temps=$temps")
        return counts
    }

    private fun backOff(reason: String) {
        Log.i(TAG, "$reason; next try in ${RETRY_MS / 60_000} min")
        synchronized(scheduler) { retryAfterElapsedMs = SystemClock.elapsedRealtime() + RETRY_MS }
    }

    companion object {
        private const val TAG = "CellSnapshots"
        private const val LIVE_POLL_MS = 750L
        private const val NO_FRAMES_GIVE_UP_MS = 8_000L
        private const val CAPTURE_ROUNDS = 3
        private const val CAPTURE_ROUND_MS = 1_200L
        private const val MIN_ROUNDS = 2
        private const val RETRY_MS = 10 * 60_000L

        /** A plugged-in gun, the physical signal (see IternioTelemetryClient.isCharging). */
        fun isCharging(data: DiParsData): Boolean = data.chargeGunState?.let { it in 2..5 } == true

        private fun dayKeyOf(ms: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))

        private fun sampleOf(data: DiParsData, elapsedMs: Long, dayKey: String) = AutoSnapshotSample(
            elapsedMs = elapsedMs,
            dayKey = dayKey,
            gearIsPark = data.gear == 1,
            speedKmh = data.speed?.toDouble() ?: 0.0,
            currentA = data.hvCurrent ?: 0.0,
            isCharging = isCharging(data),
            soc = data.soc,
            batTempAvgC = data.avgBatTemp,
        )
    }
}

private fun isComplete(cellsMv: IntArray): Boolean = cellsMv.isNotEmpty() && cellsMv.all { it > 0 }

private fun cellSnapshotEntity(
    slot: AutoSnapshotSlot,
    day: String,
    cells: IntArray,
    tempsC: IntArray,
    data: DiParsData?,
): CellSnapshotEntity? {
    if (cells.isEmpty()) return null
    val eval = CellAnalyzer.evaluate(
        cellsMv = cells,
        soc = data?.soc,
        speedKmh = data?.speed?.toDouble(),
        currentA = data?.hvCurrent,
        isCharging = data?.let { CellSnapshotCoordinator.isCharging(it) } ?: false,
        batTempMinC = data?.minBatTemp,
    )
    return CellSnapshotEntity(
        timestamp = System.currentTimeMillis(),
        dayKey = day,
        slot = slot.name,
        soc = data?.soc,
        batTempAvg = data?.avgBatTemp,
        batTempMin = data?.minBatTemp,
        batTempMax = data?.maxBatTemp,
        currentA = data?.hvCurrent,
        hvVoltageV = data?.hvVoltage?.toDouble(),
        cellCount = cells.size,
        cellsMvBlob = CellBlobCodec.encodeCellsMv(cells),
        tempsCBlob = CellBlobCodec.encodeTempsC(tempsC),
        minMv = eval.minMv,
        maxMv = eval.maxMv,
        medianMv = eval.medianMv,
        deltaMv = eval.deltaMv,
        minCellIdx = eval.minCellIndex1Based,
        maxCellIdx = eval.maxCellIndex1Based,
        honest = eval.honestConditions && data != null,
    )
}
