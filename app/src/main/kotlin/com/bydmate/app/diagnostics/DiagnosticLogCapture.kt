package com.bydmate.app.diagnostics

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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.json.JSONObject
import java.io.File
import java.util.UUID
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

    /** True when the outcome or intent is synced. The caller owns action execution on false. */
    suspend fun appendOccurrence(session: Session, event: () -> RemoteDiagnosticEvent?): Boolean {
        val result = CompletableDeferred<Boolean>()
        synchronized(this) {
            if (!isCurrent(session) || session.consent != DiagnosticConsent.EXPANDED) return false
            if (!offer {
                    try {
                        val value = event()?.takeIf { it.occurrenceId != null }?.let(session.consent::admit)
                        result.complete(store(value))
                    } finally {
                        result.complete(false)
                    }
                }) {
                DiagnosticEmitters.recordDrop()
                return false
            }
        }
        return result.await()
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
