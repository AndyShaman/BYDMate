package com.bydmate.app.data.remote

/** Identifies the delivery destination and privacy boundary for buffered webhook samples. */
internal data class WebhookScope(
    val url: String,
    val sendLocation: Boolean,
)

/**
 * Catch-up for webhook samples that did not reach the server.
 *
 * The fresh sample is posted first. Archived samples follow oldest-first in bounded batches
 * ([DEFAULT_FLUSH_BATCH]) only after a fresh post succeeds and while [archiveCooldownUntilMs]
 * has elapsed. Live and archive cooldowns are tracked separately so a rejected archive point
 * never throttles fresh telemetry. Permanent 4xx rejections on archived samples (except
 * 401/403/408/429) are dropped so one poison payload cannot stall the rest of the queue.
 *
 * The buffer is bound to [WebhookScope]: disabling the webhook, disabling archive catch-up,
 * changing the URL, or turning off coordinates clears buffered points immediately so routes
 * never leak across endpoints or privacy settings.
 */
internal class WebhookOutbox(
    private val queue: WebhookSendQueue = WebhookSendQueue(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val stateLock = Any()
    private var scope: WebhookScope? = null
    private var liveCooldownUntilMs: Long = 0L
    private var archiveCooldownUntilMs: Long = 0L

    val pendingCount: Int get() = queue.size

    /**
     * Synchronises the buffer with the active webhook configuration. Clears buffered points
     * whenever the webhook or archive catch-up is disabled, the destination URL changes, or
     * location sharing is turned off. Returns how many buffered samples were cleared.
     */
    fun syncConfig(
        enabled: Boolean,
        url: String,
        sendLocation: Boolean,
        sendArchive: Boolean,
    ): Int = synchronized(stateLock) {
        if (!enabled) {
            scope = null
            liveCooldownUntilMs = 0L
            archiveCooldownUntilMs = 0L
            return queue.clear()
        }
        val prev = scope
        val urlChanged = prev != null && prev.url != url
        val locationRevoked = prev != null && prev.sendLocation && !sendLocation
        scope = WebhookScope(url = url, sendLocation = sendLocation)
        if (!sendArchive || urlChanged || locationRevoked) {
            if (urlChanged) {
                liveCooldownUntilMs = 0L
                archiveCooldownUntilMs = 0L
            } else if (!sendArchive || locationRevoked) {
                archiveCooldownUntilMs = 0L
            }
            return queue.clear()
        }
        0
    }

    /**
     * Enqueues a due sample while a previous webhook request or catch-up batch is still in flight,
     * so points are not dropped during slow requests or catch-up bursts. Does nothing when
     * [sendArchive] is false.
     */
    fun enqueueInFlight(payload: String, sendArchive: Boolean): Int {
        if (!sendArchive) return 0
        return queue.enqueue(payload)
    }

    /**
     * Posts [payload], or holds it while [liveCooldownUntilMs] is still running.
     * On acceptance, flushes up to [maxFlushPerTick] buffered samples oldest-first unless
     * [archiveCooldownUntilMs] is active or [canContinue] returns false.
     */
    suspend fun accept(
        payload: String,
        sendArchive: Boolean = true,
        maxFlushPerTick: Int = DEFAULT_FLUSH_BATCH,
        canContinue: suspend () -> Boolean = { true },
        send: suspend (String) -> Result<Unit>,
    ): WebhookDelivery {
        val currentNow = now()
        val liveCooldown = synchronized(stateLock) { liveCooldownUntilMs }
        if (currentNow < liveCooldown) {
            val dropped = if (sendArchive) queue.enqueue(payload) else 0
            return held(dropped, liveCooldown)
        }
        val startUrl = synchronized(stateLock) { scope?.url }
        val fresh = send(payload)
        if (fresh.isFailure) {
            val stillAllowed = canContinue()
            val dropped = if (sendArchive && stillAllowed) queue.enqueue(payload) else 0
            val sameDestination = synchronized(stateLock) { startUrl == null || scope?.url == startUrl }
            val nextCooldown = if (sameDestination) now() + COOLDOWN_MS else 0L
            if (sameDestination) {
                synchronized(stateLock) { liveCooldownUntilMs = nextCooldown }
            }
            return WebhookDelivery(
                freshAccepted = false,
                pending = queue.size,
                dropped = dropped,
                flushed = 0,
                held = false,
                cooldownUntilMs = nextCooldown,
                failureMessage = fresh.exceptionOrNull()?.message,
            )
        }
        synchronized(stateLock) { liveCooldownUntilMs = 0L }
        if (!sendArchive) {
            queue.clear()
            return freshOnly()
        }
        val archiveCooldown = synchronized(stateLock) { archiveCooldownUntilMs }
        if (queue.size == 0 || now() < archiveCooldown) {
            return freshOnly()
        }
        return flushAfter(maxFlushPerTick, canContinue, send)
    }

    private fun held(dropped: Int, cooldownUntilMs: Long) = WebhookDelivery(
        freshAccepted = false,
        pending = queue.size,
        dropped = dropped,
        flushed = 0,
        held = true,
        cooldownUntilMs = cooldownUntilMs,
        failureMessage = null,
    )

    private fun freshOnly() = WebhookDelivery(
        freshAccepted = true,
        pending = queue.size,
        dropped = 0,
        flushed = 0,
        held = false,
        cooldownUntilMs = 0L,
        failureMessage = null,
    )

    private sealed interface FlushStep {
        data object Sent : FlushStep
        data object DroppedPermanent : FlushStep
        data class Stopped(val message: String?) : FlushStep
    }

    private suspend fun flushOne(
        old: String,
        send: suspend (String) -> Result<Unit>,
    ): FlushStep {
        val result = send(old)
        if (result.isSuccess) {
            queue.ack(old)
            return FlushStep.Sent
        }
        val err = result.exceptionOrNull()
        if (err is WebhookHttpException && err.isPermanentClientError()) {
            queue.ack(old)
            return FlushStep.DroppedPermanent
        }
        val nextArchiveCooldown = now() + COOLDOWN_MS
        synchronized(stateLock) { archiveCooldownUntilMs = nextArchiveCooldown }
        return FlushStep.Stopped(err?.message)
    }

    private suspend fun flushAfter(
        maxFlushPerTick: Int,
        canContinue: suspend () -> Boolean,
        send: suspend (String) -> Result<Unit>,
    ): WebhookDelivery {
        var flushed = 0
        var droppedPermanent = 0
        var failure: String? = null
        val budget = maxFlushPerTick.coerceAtLeast(1)
        val items = queue.pending()
        var idx = 0
        var stop = false
        while (idx < items.size && flushed + droppedPermanent < budget && !stop) {
            if (!canContinue()) {
                stop = true
            } else {
                when (val step = flushOne(items[idx++], send)) {
                    FlushStep.Sent -> flushed++
                    FlushStep.DroppedPermanent -> droppedPermanent++
                    is FlushStep.Stopped -> {
                        failure = step.message
                        stop = true
                    }
                }
            }
        }
        val archiveCooldown = synchronized(stateLock) {
            if (failure == null && queue.size == 0) archiveCooldownUntilMs = 0L
            archiveCooldownUntilMs
        }
        return WebhookDelivery(
            freshAccepted = true,
            pending = queue.size,
            dropped = droppedPermanent,
            flushed = flushed,
            held = false,
            cooldownUntilMs = archiveCooldown,
            failureMessage = failure,
            catchUp = true,
        )
    }

    companion object {
        const val COOLDOWN_MS = 60_000L
        /** Max archived samples drained per live tick so catch-up never floods or stalls live data. */
        const val DEFAULT_FLUSH_BATCH = 10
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
