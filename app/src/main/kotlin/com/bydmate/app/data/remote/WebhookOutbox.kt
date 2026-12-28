package com.bydmate.app.data.remote

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Identifies the delivery destination and privacy boundary for buffered webhook samples. */
internal data class WebhookScope(
    val url: String,
    val sendLocation: Boolean,
    val resetEpoch: Long = 0L,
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
 * has elapsed. After each accepted fresh sample, at least one archived sample is attempted even on
 * a slow link before [WebhookAcceptOptions.flushDeadlineMs] stops the rest of the batch. Samples
 * arriving while a request is in flight are staged and committed to the outage queue if that
 * fresh or archive post fails; if a fresh sample arrives during a healthy archive batch, the batch
 * stops after the in-progress archived sample and immediately sends the latest live sample.
 *
 * Live and archive cooldowns are tracked separately so a rejected archive point never throttles
 * fresh telemetry. Permanent 4xx rejections on archived samples (except 401/403/408/429) are
 * dropped so one poison payload cannot stall the queue; HTTP 429 on any sample backs off archive
 * catch-up for [ARCHIVE_RATE_LIMIT_COOLDOWN_MS] and caps batch size to [RATE_LIMITED_FLUSH_BATCH].
 *
 * The buffer is bound to [WebhookScope]: disabling the webhook, disabling archive catch-up,
 * changing the URL, or turning off coordinates clears buffered and staged points immediately under
 * [stateLock], and every enqueue verifies the active scope under the same lock so routes never
 * leak across endpoints or privacy settings.
 */
internal class WebhookOutbox(
    private val queue: WebhookSendQueue = WebhookSendQueue(),
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class StagedSample(val payload: String, val tsMs: Long)

    private val stateLock = Any()
    private var scope: WebhookScope? = null
    private var liveCooldownUntilMs: Long = 0L
    private var archiveCooldownUntilMs: Long = 0L
    private var rateLimitedFlushCap: Int? = null
    private val inFlightStaging = mutableListOf<StagedSample>()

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
        resetEpoch: Long = 0L,
    ): Int = synchronized(stateLock) {
        if (!enabled) {
            scope = null
            liveCooldownUntilMs = 0L
            archiveCooldownUntilMs = 0L
            rateLimitedFlushCap = null
            inFlightStaging.clear()
            return queue.clear()
        }
        val prev = scope
        val urlChanged = prev != null && prev.url != url
        val locationRevoked = prev != null && prev.sendLocation && !sendLocation
        val epochChanged = prev != null && prev.resetEpoch != resetEpoch
        scope = WebhookScope(url = url, sendLocation = sendLocation, resetEpoch = resetEpoch)
        val scopeInvalidated = urlChanged || locationRevoked || epochChanged
        if (!sendArchive || scopeInvalidated) {
            if (urlChanged || epochChanged) {
                liveCooldownUntilMs = 0L
                archiveCooldownUntilMs = 0L
                rateLimitedFlushCap = null
            } else {
                archiveCooldownUntilMs = 0L
                if (!sendArchive) rateLimitedFlushCap = null
            }
            inFlightStaging.clear()
            return queue.clear()
        }
        0
    }

    /**
     * Stages a due sample while a previous webhook request is in flight, verified atomically
     * against [sampleScope] under [stateLock]. Staged samples are committed to the outage queue
     * if the in-flight fresh or archive post fails; during a healthy archive flush, the latest
     * staged live sample is delivered right after the yielded batch.
     */
    fun enqueueInFlight(
        payload: String,
        sampleScope: WebhookScope,
        sendArchive: Boolean,
        sampleTimeMs: Long = Long.MAX_VALUE,
    ): Int = synchronized(stateLock) {
        if (!sendArchive || scope != sampleScope) return 0
        var dropped = 0
        while (inFlightStaging.size >= MAX_IN_FLIGHT_STAGING) {
            inFlightStaging.removeAt(0)
            dropped++
        }
        inFlightStaging += StagedSample(payload, sampleTimeMs)
        dropped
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

        synchronized(stateLock) { inFlightStaging.clear() }
        val fresh = send(payload)
        if (fresh.isFailure) {
            return recordFreshFailure(payload, options, canContinue, fresh.exceptionOrNull())
        }
        synchronized(stateLock) {
            liveCooldownUntilMs = 0L
            inFlightStaging.clear()
        }
        if (!options.sendArchive) {
            synchronized(stateLock) { queue.clear() }
            return freshOnlyDelivery(queue.size)
        }
        val archiveCooldown = synchronized(stateLock) { archiveCooldownUntilMs }
        if (queue.size == 0 || now() < archiveCooldown) {
            return freshOnlyDelivery(queue.size)
        }
        return try {
            flushAfter(options, canContinue, send)
        } finally {
            synchronized(stateLock) { inFlightStaging.clear() }
        }
    }

    private fun commitStagingLocked(options: WebhookAcceptOptions, primary: StagedSample? = null): Int {
        val scopeMatches = options.sampleScope == null || scope == options.sampleScope
        var evicted = 0
        if (options.sendArchive && scopeMatches) {
            if (primary != null) evicted += queue.enqueue(primary.payload, primary.tsMs)
            for (staged in inFlightStaging) {
                evicted += queue.enqueue(staged.payload, staged.tsMs)
            }
        }
        inFlightStaging.clear()
        return evicted
    }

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
        heldDelivery(queue.size, dropped, liveCooldownUntilMs)
    }

    private suspend fun recordFreshFailure(
        payload: String,
        options: WebhookAcceptOptions,
        canContinue: suspend () -> Boolean,
        error: Throwable?,
    ): WebhookDelivery {
        val stillAllowed = canContinue()
        val isRateLimit = error is WebhookHttpException && error.isRateLimit
        val (dropped, nextCooldown, pending) = synchronized(stateLock) {
            val sameDestination = options.sampleScope == null || scope?.url == options.sampleScope.url
            val evicted = if (stillAllowed) {
                commitStagingLocked(options, StagedSample(payload, options.sampleTimeMs))
            } else {
                inFlightStaging.clear()
                0
            }
            val cooldown = if (sameDestination) now() + COOLDOWN_MS else 0L
            if (sameDestination) {
                liveCooldownUntilMs = cooldown
                if (isRateLimit) {
                    archiveCooldownUntilMs = now() + ARCHIVE_RATE_LIMIT_COOLDOWN_MS
                    rateLimitedFlushCap = RATE_LIMITED_FLUSH_BATCH
                }
            }
            Triple(evicted, cooldown, queue.size)
        }
        return WebhookDelivery(
            freshAccepted = false,
            pending = pending,
            dropped = dropped,
            flushed = 0,
            held = false,
            cooldownUntilMs = nextCooldown,
            failureMessage = error?.message,
        )
    }

    private suspend fun flushWindow(
        window: List<String>,
        options: WebhookAcceptOptions,
        send: suspend (String) -> Result<Unit>,
    ): WindowOutcome {
        val results = if (window.size == 1) {
            listOf(window[0] to send(window[0]))
        } else {
            coroutineScope {
                window.map { payload -> async { payload to send(payload) } }.awaitAll()
            }
        }
        val outcome = ackWindowResults(queue, results)
        if (outcome.failed) {
            val backoffMs = if (outcome.sawRateLimit) ARCHIVE_RATE_LIMIT_COOLDOWN_MS else COOLDOWN_MS
            synchronized(stateLock) {
                val scopeMatches = options.sampleScope == null || scope == options.sampleScope
                if (scopeMatches) {
                    archiveCooldownUntilMs = now() + backoffMs
                    if (outcome.sawRateLimit) rateLimitedFlushCap = RATE_LIMITED_FLUSH_BATCH
                }
            }
        }
        return outcome
    }

    private suspend fun flushAfter(
        options: WebhookAcceptOptions,
        canContinue: suspend () -> Boolean,
        send: suspend (String) -> Result<Unit>,
    ): WebhookDelivery {
        var flushed = 0
        var dropped = 0
        var failed = false
        var failureMessage: String? = null
        val cap = synchronized(stateLock) { rateLimitedFlushCap }
        val budget = minOf(options.maxFlushPerTick, cap ?: options.maxFlushPerTick).coerceAtLeast(1)
        val items = queue.peek(budget)
        val allowConcurrent = cap == null && budget >= 2 &&
            items.size >= CONCURRENT_WINDOW && now() < options.flushDeadlineMs
        var idx = 0
        var stop = false
        while (idx < items.size && !stop) {
            val done = flushed + dropped
            val scopeValid = options.sampleScope == null || synchronized(stateLock) { scope == options.sampleScope }
            if (!scopeValid || shouldStopFlush(done, budget, options.flushDeadlineMs) || !canContinue()) {
                stop = true
            } else {
                val windowSize = if (allowConcurrent) minOf(CONCURRENT_WINDOW, budget - done, items.size - idx) else 1
                val step = flushWindow(items.subList(idx, idx + windowSize), options, send)
                idx += windowSize
                flushed += step.flushed
                dropped += step.dropped
                if (step.failed) {
                    failed = true
                    failureMessage = step.failureMessage
                    stop = true
                }
            }
        }
        return finishFlush(options, flushed, dropped, failed, failureMessage, canContinue, send)
    }

    private fun shouldStopFlush(done: Int, budget: Int, flushDeadlineMs: Long): Boolean {
        if (done >= budget) return true
        // Always attempt at least one archived sample after an accepted fresh sample; stop once
        // the tick deadline passes or a fresh live sample arrives (e.g. parked -> driving).
        if (done == 0) return false
        val liveWaiting = synchronized(stateLock) { inFlightStaging.isNotEmpty() }
        return now() >= flushDeadlineMs || liveWaiting
    }

    @Suppress("LongParameterList")
    private suspend fun finishFlush(
        options: WebhookAcceptOptions,
        flushed: Int,
        initialDropped: Int,
        failed: Boolean,
        failureMessage: String?,
        canContinue: suspend () -> Boolean,
        send: suspend (String) -> Result<Unit>,
    ): WebhookDelivery {
        if (failed) {
            // Connection dropped again during archive catch-up: preserve samples staged while the
            // failing archive request was timing out (even when the exception message is null).
            val stillAllowed = canContinue()
            var dropped = initialDropped
            val archiveCooldown = synchronized(stateLock) {
                if (stillAllowed) dropped += commitStagingLocked(options) else inFlightStaging.clear()
                archiveCooldownUntilMs
            }
            return catchUpDelivery(queue.size, dropped, flushed, archiveCooldown, failureMessage)
        }
        val (latestLive, archiveCooldown) = synchronized(stateLock) {
            val live = inFlightStaging.lastOrNull()
            inFlightStaging.clear()
            if (queue.size == 0) {
                archiveCooldownUntilMs = 0L
                rateLimitedFlushCap = null
            }
            live to archiveCooldownUntilMs
        }
        if (latestLive != null && canContinue()) {
            val liveResult = send(latestLive.payload)
            if (liveResult.isFailure) {
                val liveFailure = recordFreshFailure(
                    latestLive.payload,
                    options.copy(sampleTimeMs = latestLive.tsMs),
                    canContinue,
                    liveResult.exceptionOrNull(),
                )
                return liveFailure.copy(
                    flushed = flushed,
                    dropped = initialDropped + liveFailure.dropped,
                    catchUp = true,
                )
            }
            synchronized(stateLock) { inFlightStaging.clear() }
        }
        return catchUpDelivery(queue.size, initialDropped, flushed, archiveCooldown, failureMessage = null)
    }

    companion object {
        const val COOLDOWN_MS = 60_000L
        /** Longer archive backoff when the server replies HTTP 429 so catch-up yields to live points. */
        const val ARCHIVE_RATE_LIMIT_COOLDOWN_MS = 300_000L
        /** Max archived samples drained per driving tick so catch-up never floods or stalls live data. */
        const val DEFAULT_FLUSH_BATCH = 10
        /** Gentle archive batch size used after HTTP 429 until the backlog finishes draining. */
        const val RATE_LIMITED_FLUSH_BATCH = 2
        /** Concurrent archive catch-up window size when healthy and not rate-limited. */
        internal const val CONCURRENT_WINDOW = 4
        private const val MAX_IN_FLIGHT_STAGING = 128
    }
}

private data class WindowOutcome(
    val flushed: Int,
    val dropped: Int,
    val failed: Boolean,
    val sawRateLimit: Boolean,
    val failureMessage: String?,
)

private fun ackWindowResults(
    queue: WebhookSendQueue,
    results: List<Pair<String, Result<Unit>>>,
): WindowOutcome {
    var flushed = 0
    var dropped = 0
    var failed = false
    var sawRateLimit = false
    var failureMessage: String? = null
    for ((payload, result) in results) {
        val err = result.exceptionOrNull()
        when {
            result.isSuccess -> {
                queue.ack(payload)
                flushed++
            }
            err is WebhookHttpException && err.isPermanentClientError() -> {
                queue.ack(payload)
                dropped++
            }
            else -> {
                failed = true
                if (failureMessage == null) failureMessage = err?.message
                if (err is WebhookHttpException && err.isRateLimit) sawRateLimit = true
            }
        }
    }
    return WindowOutcome(flushed, dropped, failed, sawRateLimit, failureMessage)
}

private fun catchUpDelivery(
    pending: Int,
    dropped: Int,
    flushed: Int,
    cooldownUntilMs: Long,
    failureMessage: String?,
) = WebhookDelivery(
    freshAccepted = true,
    pending = pending,
    dropped = dropped,
    flushed = flushed,
    held = false,
    cooldownUntilMs = cooldownUntilMs,
    failureMessage = failureMessage,
    catchUp = true,
)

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

private fun heldDelivery(pending: Int, dropped: Int, cooldownUntilMs: Long) = WebhookDelivery(
    freshAccepted = false,
    pending = pending,
    dropped = dropped,
    flushed = 0,
    held = true,
    cooldownUntilMs = cooldownUntilMs,
    failureMessage = null,
)

private fun freshOnlyDelivery(pending: Int) = WebhookDelivery(
    freshAccepted = true,
    pending = pending,
    dropped = 0,
    flushed = 0,
    held = false,
    cooldownUntilMs = 0L,
    failureMessage = null,
)
