package com.bydmate.app.diagnostics

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal fun DiagnosticLogCapture.beginAppAction(
    action: AppDiagnosticAction,
    target: String,
    session: DiagnosticLogCapture.Session? = currentSession(),
): AppActionOccurrence? = session?.takeIf { it.consent == DiagnosticConsent.EXPANDED }?.let {
    AppActionOccurrence(this, it, action, ExpandedDiagnosticEvents.appActionTarget(action.wire, target))
}

internal fun DiagnosticLogCapture.expandedSession(): DiagnosticLogCapture.Session? =
    currentSession()?.takeIf { it.consent == DiagnosticConsent.EXPANDED }

internal fun DiagnosticLogCapture.submitHybridCount(
    session: DiagnosticLogCapture.Session,
    summary: DiagnosticSummary,
    count: Long,
    atMs: Long,
): Long {
    var accepted = 0L
    while (accepted < count) {
        val chunk = (count - accepted).coerceAtMost(65_535).toInt()
        if (!submitSummary(session, summary, chunk, atMs)) break
        accepted += chunk
    }
    return accepted
}

internal fun DiagnosticLogCapture.submitLifecycle(session: DiagnosticLogCapture.Session?, stage: String, outcome: DiagnosticOutcome, category: String) {
    submitSummary(session, DiagnosticSummary("app.lifecycle", stage, outcome.wire, category))
}

/** Give the IO writer a bounded chance to sync a record before Android handles the crash. */
private fun DiagnosticLogCapture.recordFatalLifecycle(session: DiagnosticLogCapture.Session?, stage: String, error: Throwable, category: String) {
    if (session?.consent != DiagnosticConsent.EXPANDED) return
    runCatching {
        val saved = enqueueExpanded(session) {
            DiagnosticSummary("app.lifecycle", stage, DiagnosticOutcome.from(error).wire, category).event()
        }
        if (saved != null) runBlocking { withTimeoutOrNull(FATAL_APPEND_TIMEOUT_MS) { saved.await() } }
    }.onFailure { DiagnosticEmitters.recordDrop() }
}

internal fun DiagnosticLogCapture.submitSummary(
    session: DiagnosticLogCapture.Session?,
    summary: DiagnosticSummary,
    count: Int? = null,
    atMs: Long = System.currentTimeMillis(),
): Boolean {
    if (session?.consent != DiagnosticConsent.EXPANDED) return false
    val event = summary.event(count, atMs) ?: return false
    return submit(session, event)
}

internal data class DiagnosticSummary(
    val type: String,
    val stage: String,
    val outcome: String,
    val category: String,
) {
    fun event(count: Int? = null, atMs: Long = System.currentTimeMillis()): RemoteDiagnosticEvent? =
        RemoteDiagnosticEventParser.parse(JSONObject()
            .put("type", type).put("atMs", bounded(atMs)).put("stage", stage).put("outcome", outcome)
            .put("category", category).put("count", count).toString())
}

/** The accepted utterance owns this handle until it publishes its one terminal result. */
internal fun DiagnosticLogCapture.beginVoiceRequest(): VoiceRequest? = currentSession()
    ?.takeIf { it.consent == DiagnosticConsent.EXPANDED }
    ?.let { VoiceRequest(this, it) }

/** True when the outcome or intent is synced. The caller owns action execution on false. */
internal suspend fun DiagnosticLogCapture.appendOccurrence(session: DiagnosticLogCapture.Session, event: () -> RemoteDiagnosticEvent?): Boolean =
    enqueueExpanded(session) { event()?.takeIf { it.occurrenceId != null } }?.await() ?: false

internal fun DiagnosticLogCapture.submitOccurrence(session: DiagnosticLogCapture.Session, event: () -> RemoteDiagnosticEvent?) {
    enqueueExpanded(session) { event()?.takeIf { it.occurrenceId != null } }
}

// Android owns process and service startup failures, including Errors. Observe and rethrow the original.
@Suppress("TooGenericExceptionCaught")
internal fun DiagnosticLogCapture.recordLifecycle(
    session: DiagnosticLogCapture.Session?,
    stage: String,
    category: String,
    block: () -> DiagnosticOutcome,
) {
    val outcome = try {
        block()
    } catch (error: Throwable) {
        recordFatalLifecycle(session, stage, error, category)
        throw error
    }
    submitLifecycle(session, stage, outcome, category)
}

private const val FATAL_APPEND_TIMEOUT_MS = 1_000L
