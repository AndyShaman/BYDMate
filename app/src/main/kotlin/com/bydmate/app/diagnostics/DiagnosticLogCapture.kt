package com.bydmate.app.diagnostics

import kotlinx.coroutines.CancellationException
import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.bydmate.app.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** App-scoped capture. One IO writer owns recovery, append, seal and session boundaries. */
@Singleton
class DiagnosticLogCapture @Inject constructor(
    @ApplicationContext private val context: Context,
    private val queue: DiagnosticUploadQueue,
    private val scheduler: DiagnosticUploadScheduler,
) {
    class Session internal constructor(internal val consent: DiagnosticConsent)

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val eventSlots = Semaphore(256)
    private val spool by lazy {
        DiagnosticActiveSpool(File(context.noBackupFilesDir, DiagnosticActiveSpool.DIRECTORY), queue,
            metadata = ::metadata, captureDropped = DiagnosticEmitters::captureDropped,
            onCommitted = { runCatching { scheduler.enqueue() } })
    }
    private var ticker: Job? = null
    private var session: Session? = null
    private var lastManualJournalId = 0L
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == AUTOMATIC || key == CONSENT_VERSION) applyChoice()
    }

    init {
        scope.launch {
            for (write in writes) runCatching { write() }.onFailure { queue.recordStorageFailure() }
        }
    }

    @Synchronized fun start() {
        if (ticker != null) return
        prefs.registerOnSharedPreferenceChangeListener(listener)
        post {
            try { spool.recover() } finally { scheduler.recover() }
        }
        ticker = scope.launch {
            while (true) {
                delay(1000)
                val done = CompletableDeferred<Unit>()
                post { try { spool.tick() } finally { done.complete(Unit) } }
                done.await()
            }
        }
        applyChoice()
    }

    @Synchronized private fun applyChoice() {
        if (ticker == null) return
        val consent = storedConsent().takeIf { prefs.getBoolean(AUTOMATIC, false) }
        if (session?.consent == consent) return
        closeSession()
        if (consent != null) {
            val started = Session(consent)
            session = started
            DiagnosticEmitters.install { event -> submit(started, event) }
        }
    }

    private fun closeSession() {
        if (session == null) return
        session = null
        DiagnosticEmitters.install(null)
        post { spool.closeSession() }
    }

    @Synchronized internal fun stop() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        ticker?.cancel()
        ticker = null
        closeSession()
    }

    @Synchronized fun boundary() {
        if (currentSession() != null) post { spool.flush() }
    }

    /** Hold the session before dispatch, so a late result cannot enter a later capture session. */
    @Synchronized fun currentSession(): Session? = session?.takeIf(::isCurrent)

    internal fun beginAppAction(
        action: AppDiagnosticAction,
        target: String,
        session: Session? = currentSession(),
    ): AppActionOccurrence? = session?.takeIf { it.consent == DiagnosticConsent.EXPANDED }?.let {
        AppActionOccurrence(this, it, action, ExpandedDiagnosticEvents.appActionTarget(action.wire, target))
    }

    internal fun expandedSession(): Session? =
        currentSession()?.takeIf { it.consent == DiagnosticConsent.EXPANDED }

    internal fun scheduleSummary(delayMs: Long, block: () -> Unit): Job = scope.launch {
        delay(delayMs)
        block()
    }

    internal fun submitHybridCount(
        session: Session,
        stage: String,
        outcome: String,
        category: String,
        count: Long,
        atMs: Long,
    ): Long {
        var accepted = 0L
        while (accepted < count) {
            val chunk = (count - accepted).coerceAtMost(65_535).toInt()
            if (!submitSummary(session, "hybrid.summary", stage, outcome, category, chunk, atMs)) break
            accepted += chunk
        }
        return accepted
    }

    internal fun submitLifecycle(session: Session?, stage: String, outcome: DiagnosticOutcome, category: String) {
        submitSummary(session, "app.lifecycle", stage, outcome.wire, category)
    }

    /** Give the IO writer a bounded chance to sync a record before Android handles the crash. */
    internal fun recordFatalLifecycle(session: Session?, stage: String, error: Throwable, category: String) {
        if (session?.consent != DiagnosticConsent.EXPANDED) return
        runCatching {
            val saved = enqueueExpanded(session) {
                summaryEvent("app.lifecycle", stage, DiagnosticOutcome.from(error).wire, category)
            }
            if (saved != null) runBlocking { withTimeoutOrNull(FATAL_APPEND_TIMEOUT_MS) { saved.await() } }
        }.onFailure { DiagnosticEmitters.recordDrop() }
    }

    internal fun submitSummary(
        session: Session?,
        type: String,
        stage: String,
        outcome: String,
        category: String,
        count: Int? = null,
        atMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (session?.consent != DiagnosticConsent.EXPANDED) return false
        val event = summaryEvent(type, stage, outcome, category, count, atMs) ?: return false
        return submit(session, event)
    }

    private fun summaryEvent(
        type: String,
        stage: String,
        outcome: String,
        category: String,
        count: Int? = null,
        atMs: Long = System.currentTimeMillis(),
    ): RemoteDiagnosticEvent? = RemoteDiagnosticEventParser.parse(JSONObject()
        .put("type", type).put("atMs", bounded(atMs)).put("stage", stage).put("outcome", outcome)
        .put("category", category).put("count", count).toString())

    /** The accepted utterance owns this handle until it publishes its one terminal result. */
    internal fun beginVoiceRequest(): VoiceRequest? = currentSession()
        ?.takeIf { it.consent == DiagnosticConsent.EXPANDED }
        ?.let { VoiceRequest(this, it) }

    /** True when the outcome or intent is synced. The caller owns action execution on false. */
    suspend fun appendOccurrence(session: Session, event: () -> RemoteDiagnosticEvent?): Boolean =
        enqueueExpanded(session) { event()?.takeIf { it.occurrenceId != null } }?.await() ?: false

    internal fun submitOccurrence(session: Session, event: () -> RemoteDiagnosticEvent?) {
        enqueueExpanded(session) { event()?.takeIf { it.occurrenceId != null } }
    }

    @Synchronized private fun enqueueExpanded(
        session: Session,
        event: () -> RemoteDiagnosticEvent?,
    ): CompletableDeferred<Boolean>? {
        if (!isCurrent(session) || session.consent != DiagnosticConsent.EXPANDED) return null
        val result = CompletableDeferred<Boolean>()
        if (!offer {
                try {
                    result.complete(store(event()?.let(session.consent::admit)))
                } finally {
                    result.complete(false)
                }
            }) {
            DiagnosticEmitters.recordDrop()
            return null
        }
        return result
    }

    /** Best-effort typed facts and summaries. New producers can keep their originating session. */
    @Synchronized fun submit(session: Session, event: RemoteDiagnosticEvent): Boolean {
        if (!isCurrent(session) || event.occurrenceId != null) return false
        val allowed = session.consent.admit(event) ?: return false
        return offer {
            if (store(allowed) && allowed.json().getString("type").endsWith("failure")) spool.flush()
            else spool.tick()
        }
    }

    @Synchronized fun sendNow() {
        val consent = storedConsent()
        post {
            try {
                // An explicit send can snapshot the existing safe closed facts even while automatic capture is off.
                for ((id, event) in closedDiagnosticJournal(Trace.lines(), System.currentTimeMillis())) {
                    if (id <= lastManualJournalId) continue
                    val allowed = consent.admit(event) ?: continue
                    if (!store(allowed, journal = true)) break
                    lastManualJournalId = id
                }
                spool.flush()
            } finally {
                scheduler.recover()
            }
        }
    }

    internal suspend fun awaitIdle() {
        val done = CompletableDeferred<Unit>()
        post { done.complete(Unit) }
        done.await()
    }

    private fun storedConsent(): DiagnosticConsent = if (prefs.getInt(CONSENT_VERSION, 0) == EXPANDED_VERSION) {
        DiagnosticConsent.EXPANDED
    } else {
        DiagnosticConsent.LEGACY
    }

    private fun isCurrent(candidate: Session): Boolean = session === candidate &&
        prefs.getBoolean(AUTOMATIC, false) && candidate.consent == storedConsent()

    private fun store(event: RemoteDiagnosticEvent?, journal: Boolean = false): Boolean {
        var stored = false
        try {
            stored = event != null && spool.append(event, journal)
            return stored
        } finally {
            if (!stored) DiagnosticEmitters.recordDrop()
        }
    }

    private fun offer(write: suspend () -> Unit): Boolean {
        if (!eventSlots.tryAcquire()) return false
        post { try { write() } finally { eventSlots.release() } }
        return true
    }

    private fun post(write: suspend () -> Unit) { check(writes.trySend(write).isSuccess) }

    companion object {
        internal const val PREFS = com.bydmate.app.ui.settings.RemoteDiagnosticsSettings.PREFS
        internal const val AUTOMATIC = com.bydmate.app.ui.settings.RemoteDiagnosticsSettings.AUTOMATIC
        internal const val CONSENT_VERSION = "consent-version"
        internal const val EXPANDED_VERSION = 1
        private const val FATAL_APPEND_TIMEOUT_MS = 1_000L
    }

    private fun metadata(): Pair<JSONObject, JSONObject> {
        val install = File(context.noBackupFilesDir, "diagnostic-install-id")
        if (!install.exists()) atomicWrite(install, UUID.randomUUID().toString().toByteArray())
        val app = JSONObject().put("version", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
            .put("buildType", BuildConfig.BUILD_TYPE).put("installIdHash", diagnosticDigest(install.readBytes()).removePrefix("sha256="))
        val manufacturer = when (Build.MANUFACTURER.lowercase()) { "byd" -> "byd"; "google" -> "google"; else -> "other" }
        val model = when { manufacturer == "byd" -> "head_unit"; Build.FINGERPRINT.startsWith("generic") -> "emulator"; else -> "other" }
        val caps = JSONObject().put("microphone", context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            .put("overlay", Settings.canDrawOverlays(context)).put("notificationListener", notificationAccess())
        return app to JSONObject().put("apiLevel", Build.VERSION.SDK_INT.coerceIn(29, 100)).put("manufacturer", manufacturer)
            .put("model", model).put("capabilities", caps)
    }
    private fun notificationAccess(): Boolean = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
        ?.split(':')?.any { it.substringBefore('/') == context.packageName } == true
}

internal enum class VoiceAction {
    HEATING, CLIMATE, VEHICLE_CONTROL, VEHICLE_QUERY, VOLUME, MEDIA, NAVIGATION, CALL, AUTOMATION, ALIAS, COMPOUND, OTHER
}

internal enum class VoiceOutcome { SUCCESS, FAILURE, CANCELLED, NO_MATCH, HANDED_OFF }

internal suspend inline fun <T> DiagnosticLogCapture?.recordUsageTracking(
    category: String,
    session: DiagnosticLogCapture.Session? = this?.expandedSession(),
    outcome: (T) -> DiagnosticOutcome = { DiagnosticOutcome.SUCCESS },
    block: () -> T,
): T {
    if (this == null || session == null) return block()
    val result = try {
        block()
    } catch (error: Throwable) {
        val terminal = DiagnosticOutcome.from(error)
        submitSummary(session, "hybrid.summary", "tracking", terminal.wire, category)
        if (terminal == DiagnosticOutcome.FAILURE) {
            submitLifecycle(session, "dependency", terminal, "usage_tracking")
        }
        throw error
    }
    submitSummary(session, "hybrid.summary", "tracking", outcome(result).wire, category)
    return result
}

internal enum class AppDiagnosticAction(val wire: String) {
    NAVIGATE("navigate"), SETTINGS_CHANGE("settings_change"), DISPATCH("dispatch"),
    TRACKING_START("tracking_start"), TRACKING_STOP("tracking_stop"),
    RESET_MANUAL("trip_reset_manual"), RESET_AUTOMATIC("trip_reset_automatic"),
    BACKUP("backup"), RESTORE("restore"),
}

internal enum class DiagnosticOutcome(val wire: String) {
    STARTED("started"), SUCCESS("success"), FAILURE("failure"), CANCELLED("cancelled"),
    SKIPPED("skipped"), REFUSED("refused"), UNAVAILABLE("unavailable");

    companion object {
        fun from(error: Throwable): DiagnosticOutcome = if (error is CancellationException) CANCELLED else FAILURE
    }
}

internal class AppActionOccurrence(
    private val capture: DiagnosticLogCapture,
    private val session: DiagnosticLogCapture.Session,
    private val action: AppDiagnosticAction,
    private val target: String,
) {
    private val id = UUID.randomUUID().toString()

    suspend fun append(outcome: DiagnosticOutcome) {
        val atMs = bounded(System.currentTimeMillis())
        capture.appendOccurrence(session) { event(atMs, outcome) }
    }

    fun submit(outcome: DiagnosticOutcome) {
        val atMs = bounded(System.currentTimeMillis())
        capture.submitOccurrence(session) { event(atMs, outcome) }
    }

    private fun event(atMs: Long, outcome: DiagnosticOutcome): RemoteDiagnosticEvent? =
        RemoteDiagnosticEventParser.parse(JSONObject().put("type", "app.action").put("atMs", atMs)
            .put("occurrenceId", id).put("action", action.wire).put("target", target)
            .put("outcome", outcome.wire).toString())
}

internal suspend inline fun <T> AppActionOccurrence?.record(
    started: Boolean = false,
    outcome: (T) -> DiagnosticOutcome = { DiagnosticOutcome.SUCCESS },
    block: () -> T,
): T {
    if (this == null) return block()
    var terminal = DiagnosticOutcome.FAILURE
    try {
        if (started) append(DiagnosticOutcome.STARTED)
        val result = block()
        terminal = outcome(result)
        return result
    } catch (error: Throwable) {
        terminal = DiagnosticOutcome.from(error)
        throw error
    } finally {
        withContext(NonCancellable) { append(terminal) }
    }
}

internal class VoiceRequest(
    private val capture: DiagnosticLogCapture,
    private val session: DiagnosticLogCapture.Session,
) {
    private val occurrenceId = UUID.randomUUID().toString()
    private val requestId = UUID.randomUUID().toString()
    private val startNanos = System.nanoTime()
    private val finished = AtomicBoolean()
    private var action: VoiceAction? = null
    private var assistant = false

    fun processing() = submit("voice.lifecycle") {
        put("state", "processing").put("durationMs", durationMs())
    }

    fun local(action: VoiceAction) { this.action = action }

    fun waitingAssistant() {
        assistant = true
        submit("voice.lifecycle") { put("state", "waiting_assistant").put("durationMs", durationMs()) }
    }

    suspend fun finish(outcome: VoiceOutcome, error: Throwable? = null) {
        val category = action
        val route = when {
            outcome == VoiceOutcome.NO_MATCH -> "unrecognized"
            category != null -> "local"
            assistant -> "assistant"
            else -> "unrecognized"
        }
        if (terminal(route, outcome.name.lowercase()) {
                if (route == "local") put("action", checkNotNull(category).name.lowercase())
            } && error != null) {
            submit("voice.failure") {
                put("stage", "failed").put("reason", "unknown")
                    .put("exceptionClass", DiagnosticEmitters.exceptionClass(error))
                    .put("durationMs", durationMs())
            }
        }
    }

    suspend fun refuse(code: String) {
        val reason = code.removePrefix("gate:").takeIf { it in refusals } ?: "other"
        terminal("refused", "refused") { put("refusalReason", reason) }
    }

    private suspend fun terminal(route: String, outcome: String, fields: JSONObject.() -> Unit): Boolean {
        if (!finished.compareAndSet(false, true)) return false
        val duration = durationMs()
        val atMs = bounded(System.currentTimeMillis())
        // Cancellation is itself a terminal result. Wait here for the existing IO writer,
        // including when the request's job has already been cancelled.
        return withContext(NonCancellable) {
            capture.appendOccurrence(session) {
                RemoteDiagnosticEventParser.parse(
                    JSONObject().put("type", "voice.command").put("atMs", atMs)
                        .put("occurrenceId", occurrenceId).put("requestId", requestId)
                        .put("route", route).put("outcome", outcome).put("durationMs", duration)
                        .apply(fields).toString(),
                )
            }
        }
    }

    private fun submit(type: String, fields: JSONObject.() -> Unit) {
        val event = RemoteDiagnosticEventParser.parse(
            JSONObject().put("type", type).put("atMs", bounded(System.currentTimeMillis()))
                .put("requestId", requestId).apply(fields).toString(),
        ) ?: return
        capture.submit(session, event)
    }

    private fun durationMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos).coerceIn(0, 300_000)

    private companion object {
        val refusals = setOf(
            "command_negated", "command_quoted", "command_ambiguous", "command_partial", "command_unsupported",
            "command_nav_incomplete", "command_call_incomplete", "speed_unknown", "park_required", "ac_temp_unknown",
            "value_unknown", "alias_blocked", "confirm_declined", "confirm_timed_out", "confirm_unavailable",
            "contacts_permission", "contacts_unreadable", "contact_not_found", "ai_disabled", "echo", "rule_not_found",
        )
    }
}

internal enum class DiagnosticConsent {
    LEGACY, EXPANDED;

    fun admit(event: RemoteDiagnosticEvent): RemoteDiagnosticEvent? {
        if (this == EXPANDED) return event
        val value = event.json()
        if (value.getString("type") !in legacyTypes) return null
        if (value.remove("requestId") == null) return event
        return RemoteDiagnosticEventParser.parse(value.toString())
    }

    private companion object {
        val legacyTypes = setOf("voice.lifecycle", "voice.failure", "connection.request", "connection.failure")
    }
}

/** Public callers use fixed templates; all parsing and capture delivery happens on IO. */
object DiagnosticEmitters {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private class Emission(val value: JSONObject, val destination: (RemoteDiagnosticEvent) -> Boolean)
    private val pending = Channel<Emission>(256)
    private val dropped = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var sink: ((RemoteDiagnosticEvent) -> Boolean)? = null
    init { scope.launch {
        for (emission in pending) {
            val event = RemoteDiagnosticEventParser.parse(emission.value.toString())
            if (event == null || !emission.destination(event)) recordDrop()
        }
    } }
    internal fun install(value: ((RemoteDiagnosticEvent) -> Boolean)?) { sink = value }
    fun lifecycle(state: String, durationMs: Long = 0) {
        emit { JSONObject().put("type", "voice.lifecycle").put("state", state).put("durationMs", durationMs.coerceIn(0, 300_000)) }
    }
    fun voiceFailure(stage: String, error: Throwable? = null, reason: String = "unknown") {
        emit { JSONObject().put("type", "voice.failure").put("stage", stage).put("reason", reason).put("exceptionClass", exceptionClass(error)) }
    }
    fun request(backend: String, operation: String, durationMs: Long = 0, outcome: String = "success", httpStatus: Int? = null) {
        emit {
            JSONObject().put("type", "connection.request").put("backend", backend).put("operation", operation)
                .put("durationMs", durationMs.coerceIn(0, 120_000)).put("outcome", outcome)
                .apply { if (httpStatus != null) put("httpStatus", httpStatus) }
        }
    }
    fun failure(backend: String, error: Throwable? = null, reason: String = "transport", httpStatus: Int? = null) {
        emit {
            JSONObject().put("type", "connection.failure").put("backend", backend).put("phase", "request")
                .put("reason", reason).put("exceptionClass", exceptionClass(error)).put("retryable", true)
                .apply { if (httpStatus != null) put("httpStatus", httpStatus) }
        }
    }
    private inline fun emit(value: () -> JSONObject) {
        val destination = sink ?: return
        if (pending.trySend(Emission(value().put("atMs", bounded(System.currentTimeMillis())), destination)).isFailure) recordDrop()
    }
    internal fun recordDrop() { dropped.updateAndGet { bounded(it + 1) } }
    internal fun captureDropped(): Long = dropped.get()
    internal fun exceptionClass(error: Throwable?): String = when (error?.javaClass) {
        null -> "none"
        java.net.SocketTimeoutException::class.java -> "SocketTimeoutException"
        javax.net.ssl.SSLException::class.java -> "SSLException"
        java.io.IOException::class.java -> "IOException"
        IllegalStateException::class.java -> "IllegalStateException"
        java.util.concurrent.CancellationException::class.java -> "CancellationException"
        else -> "Other"
    }
}
