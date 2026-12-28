package com.bydmate.app.data.telegram

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.bydmate.app.R
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.backup.TelegramSinkException
import com.bydmate.app.data.backup.TgBackupConfig
import com.bydmate.app.data.local.dao.TripCounterStats
import com.bydmate.app.data.local.dao.TripDao
import com.bydmate.app.data.local.entity.TripEntity
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.repository.LastSessionRepository
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.trips.TripCounterMath
import com.bydmate.app.data.trips.TripCounterResets
import com.bydmate.app.data.trips.TripCounterUi
import com.bydmate.app.data.trips.TripResetState
import com.bydmate.app.domain.cost.CostCalculator
import com.bydmate.app.service.TrackingService
import com.bydmate.app.util.AppStrings
import com.bydmate.app.util.appLanguageTag
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A report entry waiting for the network; [chatId] is the chat it was built for. [lateMark] = add
 * «(записано в HH:MM)» when it goes out late. The power-off report never comes here: the helper
 * daemon delivers it, pending ones included.
 */
data class OutboxEntry(
    val id: String,
    val chatId: Long,
    val createdMs: Long,
    val text: String,
    val lateMark: Boolean = true,
)

/**
 * The ready power-off report phase B hands to the helper daemon: bot, chat and the text with
 * [TelegramReportBuilder.TIME_PLACEHOLDER] in its header, plus [lateMark], the «(записано в {{time}})»
 * line the daemon adds when it delivers the report later. toString never shows the secrets.
 */
data class PowerOffReport(
    val id: String,
    val token: String,
    val chatId: Long,
    val text: String,
    val lateMark: String = "",
) {
    override fun toString(): String = "PowerOffReport(id=$id, len=${text.length})"
}

/**
 * Telegram reports (3.19): builds them from the live state, sends them through the backup bot and
 * keeps the ones that met no network in a small outbox on disk ([SettingsRepository.KEY_TG_REPORT_OUTBOX]).
 * The log gets ids, field names, lengths and error keys only: never the token, the chat, the text
 * or the coordinates, since users post their logs in public issues.
 */
@Singleton
// Send, outbox on disk and the dump, kept in one place; Hilt-injected dependencies.
@Suppress("TooManyFunctions", "LongParameterList")
class TelegramReporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sink: TelegramBackupSink,
    private val settings: SettingsRepository,
    private val tripDao: TripDao,
    private val tripCounterResets: TripCounterResets,
    private val appStrings: AppStrings,
    private val offState: PowerOffArmState,
    private val costCalculator: CostCalculator,
    private val vehicleKindMonitor: VehicleKindMonitor? = null,
    private val lastSessionRepository: LastSessionRepository? = null,
) {
    companion object {
        private const val TAG = "TgReport"
        const val OUTBOX_MAX = 10
        /** A report sent later than this after it was built gets «(записано в HH:MM)». */
        const val LATE_MARK_AFTER_MS = 2 * 60_000L
        private const val PARSE_MODE = "HTML"
        private const val RECENT_TRIPS = 5
        private const val FUEL_CACHE_TTL_MS = 60_000L
        /** Baseline DB cache TTL while parked (no active driving session). */
        private const val IDLE_BASELINE_TTL_MS = 60_000L
        /** Baseline DB cache TTL during an active session (historical rows are static; live km/kWh combine in memory). */
        private const val SESSION_BASELINE_TTL_MS = 5 * 60_000L
        private val ALL_FIELDS: Set<ReportField> = ReportField.entries.toSet()
        private val TRIP_FIELDS: Set<ReportField> = setOf(
            ReportField.TRIP, ReportField.TRIP_TIME, ReportField.TRIP_KWH, ReportField.TRIP_COST,
        )

        /**
         * The longest the outbox waits for the daemon's power-off reports in one episode (#413):
         * longer than the daemon's longest pending backoff plus one armer tick, so a daemon that
         * meets the network inside the episode still delivers first.
         */
        const val POWER_OFF_FIRST_CAP_MS = 5 * 60_000L

        /** The internet came back ([drainOutbox] reason): a new hold episode starts. */
        private const val REASON_NETWORK = "network"
        /** The armer's tick ([PowerOffArmer]): it only ends a hold, never retries a dead network. */
        const val REASON_TICK = "armer_tick"
    }

    sealed interface SendResult {
        data object Sent : SendResult
        /** No network or Telegram busy: the report waits in the outbox. */
        data object Queued : SendResult
        data object NotConnected : SendResult
        /** A failure that will not heal by retrying: [key] as in [TelegramSinkException.key]. */
        data class Failed(val key: String) : SendResult
    }

    private val defaultInputs: suspend () -> ReportInputs = { liveInputs(ALL_FIELDS) }

    /** Test seams: the live state, the clock and the interface language. */
    internal var inputs: suspend () -> ReportInputs = defaultInputs
    internal var clock: () -> Long = System::currentTimeMillis
    internal var language: () -> String = { context.appLanguageTag() }

    @Suppress("SpreadOperator") // at most three format arguments per string
    private val strings = ReportStrings { id, args -> appStrings.get(id, *args) }
    private val outboxMutex = Mutex()

    /**
     * [counterFuel] per counter, keyed by (reset ts, trip count) and kept [FUEL_CACHE_TTL_MS]: the
     * power-off report is rebuilt every ~10 s, and litres can land on a trip already counted.
     */
    private data class FuelKey(val resetTs: Long, val tripCount: Int)
    private data class FuelEntry(val key: FuelKey, val readAtMs: Long, val totals: FuelTotals?)
    private val fuelCache = ConcurrentHashMap<Int, FuelEntry>()

    /**
     * Slow-changing DB baseline (`lastTrip`, `tripTariff`, `trip1`/`trip2` historical stats)
     * keyed by session start, reset anchors and pricing version. Populated incrementally per
     * requested field so disabled fields pay zero SQL queries and live in-memory telemetry always
     * combines freshly on every 10 s tick.
     */
    private data class BaselineKey(
        val sessionStartedAt: Long?,
        val reset1Ts: Long?,
        val reset2Ts: Long?,
        val pricingVersion: Long,
    )

    private data class BaselineEntry(
        val key: BaselineKey,
        val readAtMs: Long,
        val hasLastTrip: Boolean = false,
        val lastTrip: TripEntity? = null,
        val hasTariff: Boolean = false,
        val tariff: Double = 0.0,
        val hasStats1: Boolean = false,
        val stats1: TripCounterStats? = null,
        val hasStats2: Boolean = false,
        val stats2: TripCounterStats? = null,
    )

    @Volatile private var baselineCache: BaselineEntry? = null

    /**
     * Bumped by [drainOutbox] each time it reads the outbox. [deliver] takes it before it decides to
     * send: if it moved by the time the report is in the outbox, a drain read the queue without it,
     * so [deliver] runs [drainOutbox] once more instead of leaving the report stuck until the next
     * trigger.
     */
    private val drainGeneration = AtomicInteger(0)

    /**
     * The hold (#413): while the daemon still has power-off reports to deliver, the outbox sends
     * nothing and fresh reports queue, so the power-off reports arrive first. An episode starts with
     * the first drain of the process and at every [REASON_NETWORK] drain, and holds at most
     * [POWER_OFF_FIRST_CAP_MS]. Episode fields are touched under [outboxMutex].
     */
    private var episodeStartMs = 0L
    private var episodeOver = false
    /** Why the outbox is held now (`bootstrap_pending`, `pending=N`), null when it is not. */
    @Volatile private var holdReason: String? = null
    /** Why the last hold ended (`delivered`, `cap`, `daemon_silent`, `off`), for the dump. */
    @Volatile private var lastRelease: String? = null

    /**
     * The last send met no network or a busy Telegram: the armer's tick leaves the outbox to the
     * usual triggers (network back, the next send) instead of retrying it every tick.
     */
    @Volatile private var networkWait = false

    /** The `telegram_report` automation action: header «BYDMate: <rule name>». */
    suspend fun sendRuleReport(ruleName: String?, fields: Set<ReportField>, customText: String): SendResult {
        val config = settings.getTgBackupConfig()
        val id = newId()
        val chatId = config.chatId
        if (!config.configured || chatId == null) {
            Log.w(TAG, "rule report id=$id skipped: bot not connected")
            return SendResult.NotConnected
        }
        val built = build(id, "rule", TelegramReportBuilder.ruleHeader(ruleName), customText, fields)
        return deliver(id, config, chatId, built.report.text, built.builtAtMs)
    }

    /**
     * Phase B seam: the power-off report to arm the daemon with, or null when the report is off in
     * the settings or no bot is connected (then the daemon is disarmed). Rebuilt every ~10 s while
     * the car is on: when bot, chat and text are those of [previous], [previous] itself comes back
     * (same id, no build line in the log), so the caller re-arms only on a real change.
     */
    suspend fun powerOffReport(previous: PowerOffReport? = null): PowerOffReport? {
        if (!settings.isTgReportOffEnabled()) return null
        val config = settings.getTgBackupConfig()
        val chatId = config.chatId
        if (!config.configured || chatId == null) return null
        val now = clock()
        val header = TelegramReportBuilder.powerOffHeader(strings, now)
        val fields = settings.getTgReportOffFields()
        val report = TelegramReportBuilder.build(
            header, "", fields, inputsFor(fields), language(), strings, now,
            tripEndLabel = TelegramReportBuilder.TIME_PLACEHOLDER,
        )
        previous?.takeIf { it.token == config.token && it.chatId == chatId && it.text == report.text }
            ?.let { return it }
        val id = newId()
        logBuild(id, "power_off", fields, "", report)
        return PowerOffReport(id, config.token, chatId, report.text, lateMarkTemplate())
    }

    /**
     * Sends what the outbox holds, oldest first: at service start, when the internet comes back,
     * after every report that went through and on the armer's tick ([REASON_TICK], which ends a
     * hold). Sends nothing while held for the daemon's power-off reports. Stops at the first
     * temporary failure; a report whose bot was disconnected or whose chat changed is dropped, so it
     * never lands in someone else's chat.
     */
    suspend fun drainOutbox(reason: String) {
        outboxMutex.withLock {
            drainGeneration.incrementAndGet()
            var queue = drainable(reason) ?: return
            Log.i(TAG, "outbox drain reason=$reason size=${queue.size}")
            val config = settings.getTgBackupConfig()
            while (queue.isNotEmpty()) {
                val entry = queue.first()
                if (!config.configured || config.chatId != entry.chatId) {
                    val why = if (config.configured) "chat_changed" else "not_connected"
                    Log.w(TAG, "outbox drop id=${entry.id} reason=$why")
                    queue = queue.drop(1)
                    saveOutbox(queue)
                    continue
                }
                val now = clock()
                val late = entry.lateMark && now - entry.createdMs > LATE_MARK_AFTER_MS
                val text = if (late) TelegramReportBuilder.withLateMark(entry.text, lateMark(entry.createdMs, now)) else entry.text
                val result = sink.sendMessage(config.token, entry.chatId, text, PARSE_MODE, linkPreview = false)
                val failure = result.exceptionOrNull()
                val ageS = (now - entry.createdMs) / 1000
                when {
                    failure == null -> {
                        Log.i(TAG, "outbox sent id=${entry.id} age_s=$ageS late_mark=$late")
                        networkWait = false
                        queue = queue.drop(1)
                    }
                    isTransient(failure) -> {
                        Log.w(TAG, "outbox keep id=${entry.id} rc=${errorKey(failure)} age_s=$ageS left=${queue.size}")
                        networkWait = true
                        return
                    }
                    else -> {
                        Log.w(TAG, "outbox drop id=${entry.id} reason=${errorKey(failure)}")
                        queue = queue.drop(1)
                    }
                }
                saveOutbox(queue)
                // Only once the report is off the disk: a point cut short never sends it again.
                if (failure == null) sendPoint(entry.id, config.token, entry.chatId, text)
            }
        }
    }

    /**
     * Puts a report in the outbox; past [OUTBOX_MAX] the oldest ones go. An id already queued is
     * ignored. [createdMs] is when the report describes the car.
     */
    suspend fun enqueue(entry: OutboxEntry) {
        outboxMutex.withLock {
            val current = loadOutbox()
            if (current.any { it.id == entry.id }) {
                Log.i(TAG, "outbox add id=${entry.id} skipped: already queued")
                return
            }
            val queue = (current + entry).sortedBy { it.createdMs }
            val kept = queue.takeLast(OUTBOX_MAX)
            saveOutbox(kept)
            Log.i(TAG, "outbox add id=${entry.id} size=${kept.size} evicted=${queue.size - kept.size}")
        }
    }

    suspend fun outboxSize(): Int = loadOutbox().size

    /**
     * The dump header lines. `armed` is the age of the report the daemon holds, `daemon` whether it
     * took the last arm (ok), is too old for it (outdated) or was not reached (-); `pending` (reports
     * waiting on the daemon's disk), `last_off` (its last delivery outcome) and `listener` are asked
     * from the daemon now, `-` when it does not answer.
     */
    suspend fun diagnosticsLines(): List<String> {
        val armedAt = offState.armedAtMs
        val armedAge = if (armedAt > 0L) "${(clock() - armedAt) / 1000}s" else "-"
        val status = offState.daemonStatus()
        return listOf(
            "telegram report: off=${if (settings.isTgReportOffEnabled()) "on" else "off"} " +
                "fields=[${ReportField.toCsv(settings.getTgReportOffFields())}] armed=$armedAge " +
                "daemon=${offState.daemon} pending=${status?.pending ?: "-"} outbox=${outboxSize()}",
            "telegram report last_off: ${PowerOffArmState.lastOffLine(status?.last)}",
            "telegram report listener: ${PowerOffArmState.listenerLine(status?.fids.orEmpty())}",
            "telegram report hold: ${holdReason ?: "-"} last_release=${lastRelease ?: "-"}",
        )
    }

    /**
     * Older reports first: the outbox is drained before the fresh report goes out, and a report that
     * still has older ones waiting, or meets a hold for the daemon's power-off reports, goes behind
     * them instead of overtaking them (#413).
     */
    private suspend fun deliver(id: String, config: TgBackupConfig, chatId: Long, text: String, builtAtMs: Long): SendResult {
        drainOutbox("before_send")
        val generation = drainGeneration.get()
        val waiting = outboxSize()
        if (waiting > 0 || outboxMutex.withLock { held(0) }) {
            Log.i(TAG, "send id=$id behind=$waiting hold=${holdReason ?: "-"} -> outbox")
            return queue(OutboxEntry(id, chatId, builtAtMs, text), generation)
        }
        val failure = sink.sendMessage(config.token, chatId, text, PARSE_MODE, linkPreview = false).exceptionOrNull()
        networkWait = failure != null && isTransient(failure)
        return when {
            failure == null -> {
                Log.i(TAG, "send id=$id rc=ok")
                sendPoint(id, config.token, chatId, text)
                drainOutbox("after_send")
                SendResult.Sent
            }
            isTransient(failure) -> {
                Log.w(TAG, "send id=$id rc=${errorKey(failure)} -> outbox")
                queue(OutboxEntry(id, chatId, builtAtMs, text), generation)
            }
            else -> {
                Log.w(TAG, "send id=$id rc=${errorKey(failure)} permanent")
                SendResult.Failed(errorKey(failure))
            }
        }
    }

    /** The outbox this drain sends, or null when it sends nothing now: empty, held or not wanted. */
    private suspend fun drainable(reason: String): List<OutboxEntry>? {
        if (!drainWanted(reason)) return null
        return loadOutbox().takeUnless { it.isEmpty() || held(it.size) }
    }

    /**
     * The first drain of the process starts the hold episode, and every network drain a new one.
     * False for a tick while the last send met no network: the usual triggers take it from there.
     */
    private fun drainWanted(reason: String): Boolean {
        if (episodeStartMs == 0L || reason == REASON_NETWORK) {
            episodeStartMs = clock()
            episodeOver = false
        }
        if (reason == REASON_NETWORK) networkWait = false
        return reason != REASON_TICK || !networkWait
    }

    /** Whether the outbox waits for the daemon now; logs the start and the end of a hold. Under [outboxMutex]. */
    private suspend fun held(outbox: Int): Boolean {
        val verdict = holdVerdict()
        val was = holdReason
        holdReason = verdict.reason
        if (verdict.reason != null && was == null) {
            Log.i(TAG, "outbox hold reason=${verdict.reason} outbox=$outbox")
        } else if (verdict.reason == null && was != null) {
            lastRelease = verdict.release
            Log.i(TAG, "outbox hold end released=${verdict.release} outbox=$outbox")
        }
        return verdict.reason != null
    }

    /** [reason] why the outbox is held, or null with the [release] that ended (or skipped) the hold. */
    private data class HoldVerdict(val reason: String?, val release: String = "")

    /**
     * Held only with the power-off report on, a bot connected and the episode under its cap, while
     * the helper bootstrap has not run yet or the daemon reports pending power-off reports. A daemon
     * that does not answer after the bootstrap holds nothing.
     */
    private suspend fun holdVerdict(): HoldVerdict {
        if (episodeOver) return HoldVerdict(null, "cap")
        if (!settings.isTgReportOffEnabled() || !settings.getTgBackupConfig().configured) return HoldVerdict(null, "off")
        // A wall clock that jumped back ends the episode too, rather than holding without a bound.
        if (clock() - episodeStartMs !in 0 until POWER_OFF_FIRST_CAP_MS) {
            episodeOver = true
            return HoldVerdict(null, "cap")
        }
        if (!offState.bootstrapAttempted) return HoldVerdict("bootstrap_pending")
        val pending = offState.daemonStatus()?.pending ?: return HoldVerdict(null, "daemon_silent")
        return if (pending > 0) HoldVerdict("pending=$pending") else HoldVerdict(null, "delivered")
    }

    /**
     * Puts [entry] in the outbox; when a drain read the outbox after [generation] was taken, it missed
     * [entry] (see [drainGeneration]), so drain once more rather than leave it to the next trigger.
     */
    private suspend fun queue(entry: OutboxEntry, generation: Int): SendResult {
        enqueue(entry)
        if (drainGeneration.get() != generation) drainOutbox("late_edge")
        return SendResult.Queued
    }

    /**
     * The native location under a report Telegram took, from the report's own map link: one attempt,
     * never queued. Its failure is one log line; the report itself stays delivered.
     */
    private suspend fun sendPoint(id: String, token: String, chatId: Long, text: String) {
        val point = TelegramReportBuilder.mapPoint(text) ?: return
        val failure = sink.sendLocation(token, chatId, point.latitude, point.longitude).exceptionOrNull()
        if (failure == null) Log.i(TAG, "location id=$id rc=ok")
        else Log.w(TAG, "location id=$id rc=${errorKey(failure)}")
    }

    /** [BuiltReport] plus the moment it describes the car: what [deliver] stamps an outbox entry with. */
    private data class Built(val report: BuiltReport, val builtAtMs: Long)

    private suspend fun build(
        id: String,
        source: String,
        header: String,
        customText: String,
        fields: Set<ReportField>,
    ): Built {
        val builtAtMs = clock()
        val report = TelegramReportBuilder.build(header, customText, fields, inputsFor(fields), language(), strings, builtAtMs)
        logBuild(id, source, fields, customText, report)
        return Built(report, builtAtMs)
    }

    private fun logBuild(id: String, source: String, fields: Set<ReportField>, customText: String, report: BuiltReport) {
        Log.i(
            TAG,
            "build id=$id src=$source fields=[${ReportField.toCsv(fields)}] " +
                "taken=[${report.taken.joinToString(",") { it.id }}] " +
                "skipped=[${report.skipped.joinToString(",") { it.id }}] " +
                "custom=${customText.isNotBlank()} len=${report.text.length}",
        )
    }

    /** The late line with [TelegramReportBuilder.TIME_PLACEHOLDER] for the stamp, filled in by the daemon. */
    private fun lateMarkTemplate(): String = "<i>${TelegramReportBuilder.escape(
        appStrings.get(R.string.tg_report_recorded_at, TelegramReportBuilder.TIME_PLACEHOLDER),
    )}</i>"

    /** «(записано в 18:42)», with the date when the report is from another day. */
    private fun lateMark(createdMs: Long, nowMs: Long): String {
        val stamp = if (sameDay(createdMs, nowMs)) TelegramReportBuilder.formatTime(createdMs)
        else TelegramReportBuilder.formatDateTime(createdMs)
        return "<i>${TelegramReportBuilder.escape(appStrings.get(R.string.tg_report_recorded_at, stamp))}</i>"
    }

    private fun sameDay(a: Long, b: Long): Boolean {
        val ca = Calendar.getInstance().apply { timeInMillis = a }
        val cb = Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) && ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
    }

    private fun isTransient(e: Throwable): Boolean = (e as? TelegramSinkException)?.transient ?: true

    private fun errorKey(e: Throwable): String = (e as? TelegramSinkException)?.key ?: e.javaClass.simpleName

    private suspend fun loadOutbox(): List<OutboxEntry> {
        val raw = settings.getTgReportOutbox()
        if (raw.isBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).map { i ->
                val o = array.getJSONObject(i)
                OutboxEntry(
                    o.getString("id"), o.getLong("chat"), o.getLong("created"), o.getString("text"),
                    o.optBoolean("late", true),
                )
            }
        } catch (e: JSONException) {
            Log.w(TAG, "outbox unreadable, cleared: ${e.javaClass.simpleName}")
            settings.setTgReportOutbox("")
            emptyList()
        }
    }

    private suspend fun saveOutbox(queue: List<OutboxEntry>) {
        val array = JSONArray()
        queue.forEach { e ->
            array.put(
                JSONObject().put("id", e.id).put("chat", e.chatId).put("created", e.createdMs)
                    .put("text", e.text).put("late", e.lateMark)
            )
        }
        settings.setTgReportOutbox(if (queue.isEmpty()) "" else array.toString())
    }

    private fun newId(): String = UUID.randomUUID().toString().take(8)

    /** Live session fields captured together at the start of [liveInputs] so suspend calls never mix two sessions. */
    private data class LiveSessionSnapshot(
        val startedAt: Long?,
        val km: Double?,
        val kwh: Double?,
        val wholeSession: Boolean,
        val avgTempC: Double?,
    )

    private suspend fun inputsFor(fields: Set<ReportField>): ReportInputs =
        if (inputs === defaultInputs) liveInputs(fields) else inputs()

    private fun currentPricingVersion(): Long =
        runCatching { costCalculator.pricingVersion.value }.getOrDefault(0L)

    private data class FieldDemand(
        val trip: Boolean,
        val trip1: Boolean,
        val trip2: Boolean,
        val cost: Boolean,
        val sentry: Boolean,
    ) {
        val anyTripOrCounter: Boolean get() = trip || trip1 || trip2
    }

    private fun demandOf(fields: Set<ReportField>): FieldDemand = FieldDemand(
        trip = fields.any { it in TRIP_FIELDS },
        trip1 = ReportField.TRIP1 in fields,
        trip2 = ReportField.TRIP2 in fields,
        cost = ReportField.TRIP_COST in fields,
        sentry = ReportField.SENTRY in fields,
    )

    private fun captureSession(demand: FieldDemand, data: com.bydmate.app.data.remote.DiParsData?): LiveSessionSnapshot {
        val startedAt = TrackingService.sessionStartedAt.value
        val openTemps = if (startedAt != null && demand.anyTripOrCounter) {
            lastSessionRepository?.openSessionTemps(startedAt)
        } else null
        return LiveSessionSnapshot(
            startedAt = startedAt,
            km = TrackingService.tripDistanceKm.value,
            kwh = TrackingService.tripKwhConsumed.value,
            wholeSession = TrackingService.liveWholeSession.value,
            avgTempC = startedAt?.let {
                TripCounterMath.tripExteriorAvg(openTemps?.first, data?.exteriorTemp ?: openTemps?.second)
            },
        )
    }

    private fun liveTripOf(demand: FieldDemand, session: LiveSessionSnapshot): LiveTrip? {
        if (!demand.trip || !session.wholeSession) return null
        val startedAt = session.startedAt ?: return null
        val km = session.km ?: return null
        return LiveTrip(km, session.kwh, startedAt, session.avgTempC)
    }

    private fun computeCounter(
        reset: TripResetState?,
        stats: TripCounterStats?,
        session: LiveSessionSnapshot,
        nowMs: Long,
        tariff: Double,
    ): TripCounterUi? {
        if (reset == null || stats == null) return null
        return TripCounterMath.compute(
            stats, reset, session.km, session.kwh,
            session.startedAt, session.wholeSession, nowMs, tariff, session.avgTempC,
        )
    }

    private fun resetIfNeeded(n: Int, needed: Boolean): TripResetState? =
        if (needed) tripCounterResets.state(n).value else null

    private suspend fun fuelIfNeeded(hybrid: Boolean, needed: Boolean, n: Int, counter: TripCounterUi?): FuelTotals? =
        if (hybrid && needed) counterFuel(n, counter) else null

    /** The trip under way only when its counters cover the whole session, else the last recorded trip. */
    internal suspend fun liveInputs(fields: Set<ReportField> = ALL_FIELDS): ReportInputs {
        val data = TrackingService.lastData.value
        val location = TrackingService.lastLocation.value
        val nowMs = clock()
        val demand = demandOf(fields)
        val session = captureSession(demand, data)
        if (demand.trip1 || demand.trip2) tripCounterResets.load()
        val reset1 = resetIfNeeded(1, demand.trip1)
        val reset2 = resetIfNeeded(2, demand.trip2)

        val baseline = loadBaseline(demand, reset1?.resetTs, reset2?.resetTs, session.startedAt, nowMs)
        val tariff = if (demand.cost) baseline.tariff else null
        val hybrid = vehicleKindMonitor?.kind?.value == VehicleKind.HYBRID
        val trip1 = computeCounter(reset1, baseline.stats1, session, nowMs, tariff ?: 0.0)
        val trip2 = computeCounter(reset2, baseline.stats2, session, nowMs, tariff ?: 0.0)

        return ReportInputs(
            data = data,
            rangeKm = TrackingService.lastRangeKm.value,
            latitude = location?.latitude,
            longitude = location?.longitude,
            liveTrip = liveTripOf(demand, session),
            lastTrip = if (demand.trip) baseline.lastTrip else null,
            trip1 = trip1,
            trip2 = trip2,
            hybrid = hybrid,
            trip1Fuel = fuelIfNeeded(hybrid, demand.trip1, 1, trip1),
            trip2Fuel = fuelIfNeeded(hybrid, demand.trip2, 2, trip2),
            tripTariff = tariff,
            currencySymbol = if (demand.cost) settings.getCurrencySymbol() else "",
            sentryEnabled = if (demand.sentry) readSentryEnabled() else null,
        )
    }

    private suspend fun loadBaseline(
        demand: FieldDemand,
        reset1Ts: Long?,
        reset2Ts: Long?,
        sessionStartedAt: Long?,
        nowMs: Long,
    ): BaselineEntry {
        val key = BaselineKey(
            sessionStartedAt = sessionStartedAt,
            reset1Ts = reset1Ts ?: tripCounterResets.state(1).value?.resetTs,
            reset2Ts = reset2Ts ?: tripCounterResets.state(2).value?.resetTs,
            pricingVersion = currentPricingVersion(),
        )
        val ttlMs = if (sessionStartedAt != null) SESSION_BASELINE_TTL_MS else IDLE_BASELINE_TTL_MS
        var entry = baselineCache
            ?.takeIf { it.key == key && nowMs - it.readAtMs in 0L until ttlMs }
            ?: BaselineEntry(key = key, readAtMs = nowMs)

        entry = fillLastTrip(entry, demand.trip)
        entry = fillTariff(entry, demand.cost, sessionStartedAt ?: nowMs)
        entry = fillStats1(entry, reset1Ts, sessionStartedAt)
        entry = fillStats2(entry, reset2Ts, sessionStartedAt)
        baselineCache = entry
        return entry
    }

    private suspend fun fillLastTrip(entry: BaselineEntry, needed: Boolean): BaselineEntry {
        if (!needed || entry.hasLastTrip) return entry
        val last = tripDao.getRecent(RECENT_TRIPS).first().firstOrNull { (it.distanceKm ?: 0.0) > 0.0 }
        return entry.copy(hasLastTrip = true, lastTrip = last)
    }

    private suspend fun fillTariff(entry: BaselineEntry, needed: Boolean, atMs: Long): BaselineEntry {
        if (!needed || entry.hasTariff) return entry
        return entry.copy(hasTariff = true, tariff = costCalculator.tripRateAt(atMs))
    }

    private suspend fun fillStats1(entry: BaselineEntry, resetTs: Long?, sessionStartedAt: Long?): BaselineEntry {
        if (resetTs == null || entry.hasStats1) return entry
        val stats = tripDao.observeCounterStats(resetTs, sessionStartedAt ?: Long.MAX_VALUE).first()
        return entry.copy(hasStats1 = true, stats1 = stats)
    }

    private suspend fun fillStats2(entry: BaselineEntry, resetTs: Long?, sessionStartedAt: Long?): BaselineEntry {
        if (resetTs == null || entry.hasStats2) return entry
        val stats = tripDao.observeCounterStats(resetTs, sessionStartedAt ?: Long.MAX_VALUE).first()
        return entry.copy(hasStats2 = true, stats2 = stats)
    }

    /** Reads BYD's sentry master switch directly from Settings.Global; null when absent or unexpected. */
    private fun readSentryEnabled(): Boolean? = runCatching {
        when (Settings.Global.getInt(context.contentResolver, ActionDispatcher.SENTRY_SETTING_KEY)) {
            1 -> true
            0 -> false
            else -> null
        }
    }.getOrNull()

    /**
     * Litres of the trips started since TRIP [n]'s reset that know their litres, over the km of those
     * same trips; null when none does. Read again when the counter's reset or trip count moves, or
     * after [FUEL_CACHE_TTL_MS].
     */
    private suspend fun counterFuel(n: Int, counter: TripCounterUi?): FuelTotals? {
        val c = counter ?: return null
        val key = FuelKey(c.resetTs, c.tripCount)
        val nowMs = clock()
        fuelCache[n]?.takeIf { it.key == key && nowMs - it.readAtMs < FUEL_CACHE_TTL_MS }?.let { return it.totals }
        val known = tripDao.getByDateRange(c.resetTs, nowMs).first().filter { it.fuelLiters != null }
        val totals = if (known.isEmpty()) null
        else FuelTotals(known.sumOf { it.fuelLiters ?: 0.0 }, known.sumOf { it.distanceKm ?: 0.0 })
        fuelCache[n] = FuelEntry(key, nowMs, totals)
        return totals
    }
}
