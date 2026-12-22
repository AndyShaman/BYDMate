package com.bydmate.app.data.repository

import android.os.SystemClock
import android.util.Log
import com.bydmate.app.data.local.dao.CellSnapshotDao
import com.bydmate.app.data.local.entity.CellSnapshotEntity
import com.bydmate.app.data.nativestack.ParsReader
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
import kotlin.coroutines.ContinuationInterceptor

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
 * the listener is always switched off again. Before a capture is stored the conditions are read
 * once more, fresh: the poll tick may be older than the capture. A daemon that is down or a
 * firmware without the stream ends the attempts for the session.
 */
@Singleton
@Suppress("TooManyFunctions") // the stream's one owner: the window, the captures and their shared listen
class CellSnapshotCoordinator @Suppress("LongParameterList") internal constructor( // clocks and timings for tests
    private val helperClient: HelperClient,
    private val cellSnapshotDao: CellSnapshotDao,
    private val freshConditionReader: suspend () -> DiParsData?,
    private val clock: () -> Long,
    private val wallClock: () -> Long,
    ioScope: CoroutineScope,
    private val roundDelayMs: Long,
    private val livePollMs: Long,
    private val noFramesGiveUpMs: Long,
) {
    @Inject constructor(
        helperClient: HelperClient,
        cellSnapshotDao: CellSnapshotDao,
        parsReader: ParsReader,
    ) : this(
        helperClient = helperClient,
        cellSnapshotDao = cellSnapshotDao,
        freshConditionReader = parsReader::fetch,
        clock = SystemClock::elapsedRealtime,
        wallClock = System::currentTimeMillis,
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        roundDelayMs = CAPTURE_ROUND_MS,
        livePollMs = LIVE_POLL_MS,
        noFramesGiveUpMs = NO_FRAMES_GIVE_UP_MS,
    )

    // Only the dispatcher is taken: the coordinator owns its jobs for the life of the process.
    private val scope = CoroutineScope(SupervisorJob() + (ioScope.coroutineContext[ContinuationInterceptor] ?: Dispatchers.IO))
    private val streamMutex = Mutex()
    private val scheduler = CellAutoSnapshotScheduler()

    private val _live = MutableStateFlow<CellLiveState>(CellLiveState.Idle)
    val live: StateFlow<CellLiveState> = _live.asStateFlow()

    @Volatile private var lastSample: DiParsData? = null
    @Volatile private var unsupported = false
    @Volatile private var windowOpen = false
    @Volatile private var declaredCellCount: Int? = null
    @Volatile private var declaredTempCount: Int? = null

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

    /** Poll tick: keeps the rest timer honest, and with the window closed maybe starts a capture. */
    fun onLiveSample(data: DiParsData) {
        lastSample = data
        val elapsed = clock()
        val day = dayKeyOf(wallClock())
        val sample = sampleOf(data, elapsed, day)
        // Every tick, the window open or a capture running included: a drive in between must
        // restart the WARM rest hold.
        synchronized(scheduler) { scheduler.observeRestContinuity(sample) }
        if (unsupported || windowOpen) return
        synchronized(scheduler) {
            if (captureJob?.isActive == true || seedJob?.isActive == true) return
            if (seededDay != day) {
                seedJob = scope.launch { seedDay(day) }
                return
            }
            if (elapsed < retryAfterElapsedMs) return
            val slot = scheduler.checkAutoTrigger(sample) ?: return
            captureJob = scope.launch {
                runCatching { capture(slot, day) }.onFailure { Log.w(TAG, "capture $slot failed: ${it.message}") }
            }
        }
    }

    private suspend fun runLive() {
        streamMutex.withLock {
            if (!listening { pollLive() }) _live.value = CellLiveState.Unavailable
        }
    }

    /**
     * Switches the daemon's listener on, runs [block], and switches it off on every way out, a
     * listen cancelled mid-call included; only a daemon that refused to register has nothing to
     * switch off. False when the listener did not start.
     */
    private suspend fun listening(block: suspend () -> Unit): Boolean {
        var needUnlisten = true
        try {
            val started = helperClient.cellStreamListen(true)
            if (started?.status != CellListenResult.STATUS_OK) {
                // Unsupported is a verdict for the session; a daemon that is down may be back later.
                if (started?.status == CellListenResult.STATUS_UNSUPPORTED) {
                    unsupported = true
                    needUnlisten = false
                }
                Log.i(TAG, "listen refused: ${started?.status}")
                return false
            }
            block()
            return true
        } finally {
            if (needUnlisten) withContext(NonCancellable) { helperClient.cellStreamListen(false) }
        }
    }

    /** Polls until cancelled or until the stream stops moving for [noFramesGiveUpMs]. */
    private suspend fun pollLive() {
        val (cells, temps) = declared()
        var lastVoltageFrames = 0
        var lastVoltageUpdatedAt = 0L
        var lastProgressAt = clock()
        var provenSize = -1
        while (currentCoroutineContext().isActive && _live.value != CellLiveState.Unavailable) {
            val snap = helperClient.cellStreamSnapshot(cells, temps)
            // Only voltage frames count as progress: temperatures alone would keep frozen cells live.
            if (snap != null &&
                (snap.voltageFrames > lastVoltageFrames || snap.voltageUpdatedAtElapsedMs > lastVoltageUpdatedAt)
            ) {
                lastVoltageFrames = snap.voltageFrames
                lastVoltageUpdatedAt = snap.voltageUpdatedAtElapsedMs
                lastProgressAt = clock()
            }
            val stalled = clock() - lastProgressAt > noFramesGiveUpMs
            _live.value = when {
                snap == null || stalled -> {
                    Log.i(TAG, "window: stream gone or stalled, frames=${snap?.framesReceived} voltageFrames=${snap?.voltageFrames}")
                    CellLiveState.Unavailable
                }
                // Once a pack size has proven itself, later polls of it stay live.
                isComplete(snap.cellsMv) &&
                    (snap.cellsMv.size == provenSize || isWholePack(snap.cellsMv, lastSample?.hvVoltage, cells)) -> {
                    provenSize = snap.cellsMv.size
                    CellLiveState.Live(snap)
                }
                else -> CellLiveState.Collecting(snap)
            }
            delay(livePollMs)
        }
    }

    private suspend fun capture(slot: AutoSnapshotSlot, day: String) {
        if (!streamMutex.tryLock()) return
        try {
            var taken: Pair<List<IntArray>, IntArray>? = null
            if (!listening { taken = collectRounds(slot, day) }) {
                backOff("capture $slot: no stream")
                return
            }
            taken?.let { (rounds, tempsC) -> store(slot, day, rounds, tempsC) }
        } finally {
            streamMutex.unlock()
        }
    }

    /**
     * The capture's readings with their last temperatures; null when the conditions changed midway.
     *
     * The first reading waits until the stream has gone through the whole pack. The same number of
     * polls then separates the readings, so each one carries a new pass: 1.2 s where the frames are
     * quick, about 6 s on DiLink 3/4.
     */
    private suspend fun collectRounds(slot: AutoSnapshotSlot, day: String): Pair<List<IntArray>, IntArray>? {
        val (cells, temps) = declared()
        val rounds = mutableListOf<IntArray>()
        var tempsC = IntArray(0)
        var prevVoltageFrames = 0
        var prevVoltageUpdatedAt = 0L
        var passPolls = 0
        var sinceReading = 0
        var left = MAX_PASS_POLLS
        while (rounds.size < CAPTURE_ROUNDS && left > 0) {
            delay(roundDelayMs)
            if (conditionsChanged(lastSample, day)) {
                Log.i(TAG, "capture $slot aborted: conditions changed")
                return null
            }
            left--
            sinceReading++
            // Polled even between the readings: the daemon drops a listener nobody asks about.
            val snap = helperClient.cellStreamSnapshot(cells, temps)
            if (snap == null || sinceReading < passPolls) continue
            // A round counts only when new voltage frames came in: a frozen stream is one reading,
            // not three, however many temperature frames arrive meanwhile.
            val fresh = snap.voltageFrames > prevVoltageFrames && snap.voltageUpdatedAtElapsedMs > prevVoltageUpdatedAt
            prevVoltageFrames = maxOf(prevVoltageFrames, snap.voltageFrames)
            prevVoltageUpdatedAt = maxOf(prevVoltageUpdatedAt, snap.voltageUpdatedAtElapsedMs)
            if (fresh && isComplete(snap.cellsMv) && isWholePack(snap.cellsMv, lastSample?.hvVoltage, cells)) {
                rounds += snap.cellsMv
                tempsC = snap.tempsC
                if (passPolls == 0) {
                    passPolls = sinceReading
                    left = passPolls * CAPTURE_ROUNDS
                }
                sinceReading = 0
            }
        }
        return rounds to tempsC
    }

    private fun conditionsChanged(data: DiParsData?, day: String): Boolean =
        windowOpen || data == null || synchronized(scheduler) {
            scheduler.shouldAbortCapture(sampleOf(data, clock(), day))
        }

    private suspend fun store(slot: AutoSnapshotSlot, day: String, rounds: List<IntArray>, tempsC: IntArray) {
        if (rounds.size < MIN_ROUNDS) {
            backOff("capture $slot invalid: rounds=${rounds.size}")
            return
        }
        // The poll tick can be seconds old: the stored conditions are read now.
        val data = freshConditionReader()
        if (data == null) {
            backOff("capture $slot: no fresh conditions")
            return
        }
        if (conditionsChanged(data, day)) {
            Log.i(TAG, "capture $slot dropped: fresh conditions not parked")
            return
        }
        val cells = CellAnalyzer.aggregateCellRounds(rounds)
        val hv = data.hvVoltage?.toDouble()
        if (!CellPackValidator.isPackSumValid(cells, hv, declaredCellCount ?: 0)) {
            backOff("capture $slot invalid: cells=${cells.size} hv=$hv")
            return
        }
        val entity = cellSnapshotEntity(slot, day, cells, tempsC, data, wallClock()) ?: return
        cellSnapshotDao.insert(entity)
        synchronized(scheduler) {
            scheduler.markCaptured(slot, day, data.avgBatTemp, clock())
        }
        Log.i(TAG, "capture $slot stored: cells=${cells.size} delta=${entity.deltaMv} mV honest=${entity.honest}")
    }

    private suspend fun saveManual(snap: CellStreamSnapshot) {
        // The last poll tick can predate a drive-off or a plug-in: the conditions are read now.
        val data = freshConditionReader() ?: return
        val now = wallClock()
        val day = dayKeyOf(now)
        val elapsed = clock()
        val aborted = synchronized(scheduler) { scheduler.shouldAbortCapture(sampleOf(data, elapsed, day)) }
        if (aborted) {
            Log.i(TAG, "manual snapshot dropped: fresh conditions not parked")
            return
        }
        if (!CellPackValidator.isPackSumValid(snap.cellsMv, data.hvVoltage?.toDouble(), declaredCellCount ?: 0)) return
        val entity = cellSnapshotEntity(AutoSnapshotSlot.MANUAL, day, snap.cellsMv, snap.tempsC, data, now) ?: return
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
            clock() - (wallClock() - it.timestamp).coerceAtLeast(0L)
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
        // Each count is cached on its own: a firmware that never answers one must not hide the other.
        if (declaredCellCount == null) {
            val cells = helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_CELL_COUNT, 5)?.toInt()
            declaredCellCount = cells?.takeIf { it in 1..CellStreamProtocol.COUNT_SATURATED }
            Log.i(TAG, "declared cells=$cells")
        }
        if (declaredTempCount == null) {
            val temps = helperClient.read(CellStreamProtocol.GB_DEVICE, CellStreamProtocol.FID_TEMP_COUNT, 5)?.toInt()
            declaredTempCount = temps?.takeIf { it in 1..CellStreamProtocol.COUNT_SATURATED }
            Log.i(TAG, "declared temps=$temps")
        }
        return (declaredCellCount ?: 0) to (declaredTempCount ?: 0)
    }

    private fun backOff(reason: String) {
        Log.i(TAG, "$reason; next try in ${RETRY_MS / 60_000} min")
        synchronized(scheduler) { retryAfterElapsedMs = clock() + RETRY_MS }
    }

    companion object {
        private const val TAG = "CellSnapshots"
        private const val LIVE_POLL_MS = 750L
        private const val NO_FRAMES_GIVE_UP_MS = 8_000L
        private const val CAPTURE_ROUNDS = 3
        private const val CAPTURE_ROUND_MS = 1_200L
        /** How many polls the first whole pass may take: 14 s, twice what a DiLink 3 Han needs. */
        private const val MAX_PASS_POLLS = 12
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

/**
 * Whether complete cells are the whole pack. A declared count below 255 sized the array already.
 * A saturated or absent count does not: a saturated count needs at least 255 cells, and the sum
 * has to match the pack voltage when it is known.
 */
private fun isWholePack(cellsMv: IntArray, hvVoltageV: Int?, declaredCells: Int): Boolean = when {
    declaredCells in 1 until CellStreamProtocol.COUNT_SATURATED -> true
    declaredCells >= CellStreamProtocol.COUNT_SATURATED && cellsMv.size < CellStreamProtocol.COUNT_SATURATED -> false
    hvVoltageV != null && hvVoltageV > 0 -> CellPackValidator.isPackSumValid(cellsMv, hvVoltageV.toDouble(), declaredCells)
    else -> true
}

@Suppress("LongParameterList") // what one stored row is made of, each one written
private fun cellSnapshotEntity(
    slot: AutoSnapshotSlot,
    day: String,
    cells: IntArray,
    tempsC: IntArray,
    data: DiParsData,
    timestamp: Long,
): CellSnapshotEntity? {
    if (cells.isEmpty()) return null
    val eval = CellAnalyzer.evaluate(
        cellsMv = cells,
        soc = data.soc,
        speedKmh = data.speed?.toDouble(),
        currentA = data.hvCurrent,
        isCharging = CellSnapshotCoordinator.isCharging(data),
        batTempMinC = data.minBatTemp,
    )
    return CellSnapshotEntity(
        timestamp = timestamp,
        dayKey = day,
        slot = slot.name,
        soc = data.soc,
        batTempAvg = data.avgBatTemp,
        batTempMin = data.minBatTemp,
        batTempMax = data.maxBatTemp,
        currentA = data.hvCurrent,
        hvVoltageV = data.hvVoltage?.toDouble(),
        cellCount = cells.size,
        cellsMvBlob = CellBlobCodec.encodeCellsMv(cells),
        tempsCBlob = CellBlobCodec.encodeTempsC(tempsC),
        minMv = eval.minMv,
        maxMv = eval.maxMv,
        medianMv = eval.medianMv,
        deltaMv = eval.deltaMv,
        minCellIdx = eval.minCellIndex1Based,
        maxCellIdx = eval.maxCellIndex1Based,
        honest = eval.honestConditions,
    )
}
