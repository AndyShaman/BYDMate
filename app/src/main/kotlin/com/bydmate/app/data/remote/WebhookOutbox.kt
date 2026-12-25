package com.bydmate.app.data.remote

/**
 * Catch-up for webhook samples that did not reach the server.
 *
 * The fresh sample is posted first. The buffer follows, oldest first, only after that post is
 * accepted: a failure means the server is still down, and posting the rest would only hammer it.
 * Failed samples stay in [queue]. After a failure the next network attempt waits [COOLDOWN_MS];
 * samples that come due during the wait are held and go out behind the next sample the server
 * accepts, the whole buffer in one go.
 */
internal class WebhookOutbox(
    private val queue: WebhookSendQueue = WebhookSendQueue(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var cooldownUntilMs: Long = 0L

    /**
     * Posts [payload], or holds it while the cooldown after a failure is still running.
     * On acceptance, posts every buffered sample immediately after it and stops at the first one
     * the server rejects. [sendArchive] false keeps the buffer but does not post it: the fresh
     * sample still goes out.
     */
    suspend fun accept(
        payload: String,
        sendArchive: Boolean = true,
        send: suspend (String) -> Result<Unit>,
    ): WebhookDelivery {
        if (now() < cooldownUntilMs) {
            return held(queue.enqueue(payload))
        }
        val fresh = send(payload)
        if (fresh.isFailure) {
            val dropped = queue.enqueue(payload)
            cooldownUntilMs = now() + COOLDOWN_MS
            return WebhookDelivery(
                freshAccepted = false,
                pending = queue.size,
                dropped = dropped,
                flushed = 0,
                held = false,
                cooldownUntilMs = cooldownUntilMs,
                failureMessage = fresh.exceptionOrNull()?.message,
            )
        }
        if (!sendArchive) {
            cooldownUntilMs = 0L
            return WebhookDelivery(
                freshAccepted = true,
                pending = queue.size,
                dropped = 0,
                flushed = 0,
                held = false,
                cooldownUntilMs = 0L,
                failureMessage = null,
            )
        }
        return flushAfter(send)
    }

    private fun held(dropped: Int) = WebhookDelivery(
        freshAccepted = false,
        pending = queue.size,
        dropped = dropped,
        flushed = 0,
        held = true,
        cooldownUntilMs = cooldownUntilMs,
        failureMessage = null,
    )

    private suspend fun flushAfter(send: suspend (String) -> Result<Unit>): WebhookDelivery {
        var flushed = 0
        var failure: String? = null
        for (old in queue.pending()) {
            val again = send(old)
            if (again.isFailure) {
                cooldownUntilMs = now() + COOLDOWN_MS
                failure = again.exceptionOrNull()?.message
                break
            }
            queue.ack(old)
            flushed++
        }
        if (failure == null) cooldownUntilMs = 0L
        return WebhookDelivery(
            freshAccepted = true,
            pending = queue.size,
            dropped = 0,
            flushed = flushed,
            held = false,
            cooldownUntilMs = cooldownUntilMs,
            failureMessage = failure,
            catchUp = true,
        )
    }

    companion object {
        const val COOLDOWN_MS = 60_000L
    }
}

/** What one [WebhookOutbox.accept] did. [pending] is what is still waiting afterwards. */
internal data class WebhookDelivery(
    val freshAccepted: Boolean,
    val pending: Int,
    val dropped: Int,
    val flushed: Int,
    val held: Boolean,
    val cooldownUntilMs: Long,
    val failureMessage: String?,
    /** True when the buffer was offered to the server after a fresh sample was accepted. */
    val catchUp: Boolean = false,
)
