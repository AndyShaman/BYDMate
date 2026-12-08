package com.bydmate.app.diagnostics

import kotlinx.coroutines.CancellationException
import android.content.Context
import android.content.SharedPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** App-scoped capture. One IO writer owns recovery, append, seal and session boundaries. */
@Singleton
class DiagnosticLogCapture @Inject constructor(
    @ApplicationContext context: Context,
    queue: DiagnosticUploadQueue,
    scheduler: DiagnosticUploadScheduler,
) {
    class Session internal constructor(internal val consent: DiagnosticConsent)

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    internal val writer = DiagnosticCaptureWriter(context, queue, scheduler)
    private var ticker: Job? = null
    private var session: Session? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == AUTOMATIC || key == CONSENT_VERSION) applyChoice()
    }

    @Synchronized fun start() {
        if (ticker != null) return
        prefs.registerOnSharedPreferenceChangeListener(listener)
        ticker = writer.start()
        applyChoice()
    }

    @Synchronized private fun applyChoice() {
        if (ticker == null) return
        val consent = prefs.storedConsent().takeIf { prefs.getBoolean(AUTOMATIC, false) }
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
        writer.closeSession()
    }

    @Synchronized internal fun stop() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        ticker?.cancel()
        ticker = null
        closeSession()
    }

    @Synchronized fun boundary() {
        if (currentSession() != null) writer.flush()
    }

    /** Hold the session before dispatch, so a late result cannot enter a later capture session. */
    @Synchronized fun currentSession(): Session? = session?.takeIf(::isCurrent)

    @Synchronized internal fun enqueueExpanded(
        session: Session,
        event: () -> RemoteDiagnosticEvent?,
    ): CompletableDeferred<Boolean>? {
        if (!isCurrent(session) || session.consent != DiagnosticConsent.EXPANDED) return null
        return writer.enqueue { event()?.let(session.consent::admit) }
    }

    /** Best-effort typed facts and summaries. New producers can keep their originating session. */
    @Synchronized fun submit(session: Session, event: RemoteDiagnosticEvent): Boolean {
        if (!isCurrent(session) || event.occurrenceId != null) return false
        val allowed = session.consent.admit(event) ?: return false
        return writer.submit(allowed)
    }

    @Synchronized fun sendNow() = writer.sendNow(prefs.storedConsent())

    private fun isCurrent(candidate: Session): Boolean = session === candidate &&
        prefs.getBoolean(AUTOMATIC, false) && candidate.consent == prefs.storedConsent()

    companion object {
        internal const val PREFS = com.bydmate.app.ui.settings.RemoteDiagnosticsSettings.PREFS
        internal const val AUTOMATIC = com.bydmate.app.ui.settings.RemoteDiagnosticsSettings.AUTOMATIC
        internal const val CONSENT_VERSION = "consent-version"
        internal const val EXPANDED_VERSION = 1
    }
}

private fun SharedPreferences.storedConsent(): DiagnosticConsent =
    if (getInt(DiagnosticLogCapture.CONSENT_VERSION, 0) == DiagnosticLogCapture.EXPANDED_VERSION) {
        DiagnosticConsent.EXPANDED
    } else {
        DiagnosticConsent.LEGACY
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
    val result = runCatching { block() }.getOrElse { error ->
        val terminal = DiagnosticOutcome.from(error)
        submitSummary(session, DiagnosticSummary("hybrid.summary", "tracking", terminal.wire, category))
        if (terminal == DiagnosticOutcome.FAILURE) {
            submitLifecycle(session, "dependency", terminal, "usage_tracking")
        }
        throw error
    }
    submitSummary(session, DiagnosticSummary("hybrid.summary", "tracking", outcome(result).wire, category))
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
    } catch (error: CancellationException) {
        terminal = DiagnosticOutcome.CANCELLED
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
        val legacyTypes = setOf("voice.lifecycle", "voice.failure", "connection.request", "connection.failure",
            "tailscale.request", "vpn.state")
    }
}

/** Public callers use fixed templates; all parsing and capture delivery happens on IO. */
@Suppress("TooManyFunctions") // One fixed template function per event type.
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
    /** Observation only: records whether the app asked Tailscale to start, and why not when it skipped. */
    fun tailscaleRequest(origin: String, outcome: String, skipReason: String? = null) {
        emit {
            JSONObject().put("type", "tailscale.request").put("origin", origin).put("outcome", outcome)
                .apply { if (skipReason != null) put("skipReason", skipReason) }
        }
    }
    fun vpnState(up: Boolean, initial: Boolean, previousStateMs: Long) {
        emit {
            JSONObject().put("type", "vpn.state").put("state", if (up) "up" else "down")
                .put("change", if (initial) "initial" else "changed")
                .put("previousStateMs", if (initial) 0L else bounded(previousStateMs))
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
