package com.bydmate.app.diagnostics

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.bydmate.app.BuildConfig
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

/** One IO writer owns recovery, append, seal and session boundaries. */
internal class DiagnosticCaptureWriter(
    context: Context,
    queue: DiagnosticUploadQueue,
    private val scheduler: DiagnosticUploadScheduler,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writes = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val eventSlots = Semaphore(256)
    private val spool by lazy {
        DiagnosticActiveSpool(File(context.noBackupFilesDir, DiagnosticActiveSpool.DIRECTORY), queue,
            metadata = { diagnosticMetadata(context) }, captureDropped = DiagnosticEmitters::captureDropped,
            onCommitted = { runCatching { scheduler.enqueue() } })
    }
    private var lastManualJournalId = 0L

    init {
        scope.launch {
            for (write in writes) runCatching { write() }.onFailure { queue.capacity.recordStorageFailure() }
        }
    }

    fun start(): Job {
        post {
            try { spool.recover() } finally { scheduler.recover() }
        }
        return scope.launch {
            while (true) {
                delay(1000)
                val done = CompletableDeferred<Unit>()
                post { try { spool.tick() } finally { done.complete(Unit) } }
                done.await()
            }
        }
    }

    fun closeSession() = post { spool.closeSession() }

    fun flush() = post { spool.flush() }

    fun sendNow(consent: DiagnosticConsent) {
        post {
            try {
                // An explicit send can snapshot the existing safe closed facts even while automatic capture is off.
                for ((id, event) in closedDiagnosticJournal(Trace.lines(), System.currentTimeMillis())) {
                    val allowed = if (id > lastManualJournalId) consent.admit(event) else null
                    if (allowed != null) {
                        if (!store(allowed, journal = true)) break
                        lastManualJournalId = id
                    }
                }
                spool.flush()
            } finally {
                scheduler.recover()
            }
        }
    }

    suspend fun awaitIdle() {
        val done = CompletableDeferred<Unit>()
        post { done.complete(Unit) }
        done.await()
    }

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

    fun enqueue(event: () -> RemoteDiagnosticEvent?): CompletableDeferred<Boolean>? {
        val result = CompletableDeferred<Boolean>()
        if (!offer {
                try {
                    result.complete(store(event()))
                } finally {
                    result.complete(false)
                }
            }) {
            DiagnosticEmitters.recordDrop()
            return null
        }
        return result
    }

    fun submit(event: RemoteDiagnosticEvent): Boolean = offer {
        if (store(event) && event.json().getString("type").endsWith("failure")) spool.flush()
        else spool.tick()
    }
}

internal fun DiagnosticLogCapture.scheduleSummary(delayMs: Long, block: () -> Unit): Job = writer.scope.launch {
    delay(delayMs)
    block()
}

internal suspend fun DiagnosticLogCapture.awaitIdle() = writer.awaitIdle()

private fun diagnosticMetadata(context: Context): Pair<JSONObject, JSONObject> {
    val install = File(context.noBackupFilesDir, "diagnostic-install-id")
    if (!install.exists()) atomicWrite(install, UUID.randomUUID().toString().toByteArray())
    val app = JSONObject().put("version", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
        .put("buildType", BuildConfig.BUILD_TYPE).put("installIdHash", diagnosticDigest(install.readBytes()).removePrefix("sha256="))
    val manufacturer = when (Build.MANUFACTURER.lowercase()) { "byd" -> "byd"; "google" -> "google"; else -> "other" }
    val model = when { manufacturer == "byd" -> "head_unit"; Build.FINGERPRINT.startsWith("generic") -> "emulator"; else -> "other" }
    val caps = JSONObject().put("microphone", context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        .put("overlay", Settings.canDrawOverlays(context)).put("notificationListener", notificationAccess(context))
    return app to JSONObject().put("apiLevel", Build.VERSION.SDK_INT.coerceIn(29, 100)).put("manufacturer", manufacturer)
        .put("model", model).put("capabilities", caps)
}
private fun notificationAccess(context: Context): Boolean = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
    ?.split(':')?.any { it.substringBefore('/') == context.packageName } == true
