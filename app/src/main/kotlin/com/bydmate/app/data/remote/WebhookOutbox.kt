package com.bydmate.app.data.remote

/** Identifies the delivery destination and privacy boundary for buffered webhook samples. */
internal data class WebhookScope(
    val url: String,
    val sendLocation: Boolean,
)

/** Per-call delivery options for [WebhookOutbox.accept]. */
internal data class WebhookAcceptOptions(
    val sendArchive: Boolean = true,
    val maxFlushPerTick: Int = WebhookOutbox.DEFAULT_FLUSH_BATCH,
    val sampleScope: WebhookScope? = null,
    val sampleTimeMs: Long = Long.MAX_VALUE,
    val flushDeadlineMs: Long = Long.MAX_VALUE,
)

/**
 * Catch-up for webhook samples that did not reach the server.
 *
 * The fresh sample is posted first. Archived samples follow oldest-first in bounded batches
 * ([DEFAULT_FLUSH_BATCH]) only after a fresh post succeeds and while [archiveCooldownUntilMs]
 * has elapsed. Live and archive cooldowns are tracked separately so a rejected archive point
 * never throttles fresh telemetry. Permanent 4xx rejections on archived samples (except
 * 401/403/408/429) are dropped so one poison payload cannot stall the rest of the queue; HTTP 429
 * on an archived sample backs off archive catch-up for [ARCHIVE_RATE_LIMIT_COOLDOWN_MS].
 *
 * The buffer is bound to [WebhookScope]: disabling the webhook, disabling archive catch-up,
 * changing the URL, or turning off coordinates clears buffered points immediately under
 * [stateLock], and every enqueue verifies the active scope under the same lock so routes never
 * leak across endpoints or privacy settings.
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
     * verified atomically against [sampleScope] under [stateLock] so a concurrent URL/location
     * switch can never let a stale payload enter the new server's queue.
     */
    fun enqueueInFlight(
        payload: String,
        sampleScope: WebhookScope,
        sendArchive: Boolean,
        sampleTimeMs: Long = Long.MAX_VALUE,
    ): Int = synchronized(stateLock) {
        if (!sendArchive || scope != sampleScope) return 0
        queue.enqueue(payload, sampleTimeMs)
    }

    /**
     * Posts [payload], or holds it while [liveCooldownUntilMs] is still running.
     * On acceptance, flushes up to [WebhookAcceptOptions.maxFlushPerTick] buffered samples
     * oldest-first unless [archiveCooldownUntilMs] is active or [canContinue] returns false.
     */
    suspend fun accept(
        payload: String,
        options: WebhookAcceptOptions = WebhookAcceptOptions(),
        canContinue: suspend () -> Boolean = { true },
        send: suspend (String) -> Result<Unit>,
    ): WebhookDelivery {
        val currentNow = now()
        val heldDelivery = holdIfCoolingDown(payload, options, currentNow)
        if (heldDelivery != null) return heldDelivery

        val fresh = send(payload)
        if (fresh.isFailure) {
            return recordFreshFailure(payload, options, canContinue, fresh.exceptionOrNull()?.message)
        }
        synchronized(stateLock) { liveCooldownUntilMs = 0L }
        if (!options.sendArchive) {
            synchronized(stateLock) { queue.clear() }
            return freshOnly()
        }
        val archiveCooldown = synchronized(stateLock) { archiveCooldownUntilMs }
        if (queue.size == 0 || now() < archiveCooldown) {
            return freshOnly()
        }
        return flushAfter(options.maxFlushPerTick, options.flushDeadlineMs, canContinue, send)
    }

    /** Convenience overload keeping existing tests concise. */
    suspend fun accept(
        payload: String,
        sendArchive: Boolean,
        maxFlushPerTick: Int = DEFAULT_FLUSH_BATCH,
        canContinue: suspend () -> Boolean = { true },
        send: suspend (String) -> Result<Unit>,
    ): WebhookDelivery = accept(
        payload = payload,
        options = WebhookAcceptOptions(sendArchive = sendArchive, maxFlushPerTick = maxFlushPerTick),
        canContinue = canContinue,
        send = send,
    )

    private fun holdIfCoolingDown(
        payload: String,
        options: WebhookAcceptOptions,
        currentNow: Long,
    ): WebhookDelivery? = synchronized(stateLock) {
        if (currentNow >= liveCooldownUntilMs) return null
        val scopeMatches = options.sampleScope == null || scope == options.sampleScope
        val dropped = if (options.sendArchive && scopeMatches) {
            queue.enqueue(payload, options.sampleTimeMs)
        } else 0
        held(dropped, liveCooldownUntilMs)
    }

    private suspend fun recordFreshFailure(
        payload: String,
        options: WebhookAcceptOptions,
        canContinue: suspend () -> Boolean,
        message: String?,
    ): WebhookDelivery {
        val stillAllowed = canContinue()
        val (dropped, nextCooldown, pending) = synchronized(stateLock) {
            val scopeMatches = options.sampleScope == null || scope == options.sampleScope
            val sameDestination = options.sampleScope == null || scope?.url == options.sampleScope.url
            val evicted = if (options.sendArchive && stillAllowed && scopeMatches) {
                queue.enqueue(payload, options.sampleTimeMs)
            } else 0
            val cooldown = if (sameDestination) now() + COOLDOWN_MS else 0L
            if (sameDestination) liveCooldownUntilMs = cooldown
            Triple(evicted, cooldown, queue.size)
        }
        return WebhookDelivery(
            freshAccepted = false,
            pending = pending,
            dropped = dropped,
            flushed = 0,
            held = false,
            cooldownUntilMs = nextCooldown,
            failureMessage = message,
        )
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
        val backoffMs = if (err is WebhookHttpException && err.isRateLimit) {
            ARCHIVE_RATE_LIMIT_COOLDOWN_MS
        } else {
            COOLDOWN_MS
        }
        synchronized(stateLock) { archiveCooldownUntilMs = now() + backoffMs }
        return FlushStep.Stopped(err?.message)
    }

    private suspend fun flushAfter(
        maxFlushPerTick: Int,
        flushDeadlineMs: Long,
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
        while (idx < items.size && !stop) {
            val outOfBudget = flushed + droppedPermanent >= budget || now() >= flushDeadlineMs
            if (outOfBudget || !canContinue()) {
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
        /** Longer archive backoff when the server replies HTTP 429 so catch-up yields to live points. */
        const val ARCHIVE_RATE_LIMIT_COOLDOWN_MS = 300_000L
        /** Max archived samples drained per driving tick so catch-up never floods or stalls live data. */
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
