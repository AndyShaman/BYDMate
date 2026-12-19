package com.bydmate.app.camera

import android.util.Log
import android.view.Surface
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Error backoff for the blind-spot camera pipeline.
 *
 * A fresh turn-signal request (an edge from another side, or from none) cancels the backoff
 * once: the driver is asking for the view now. A held blinker is a level, not an edge, and
 * must keep waiting. The requested side is remembered here and only here — a teardown does
 * not touch it. Song DiLink 4.0, 2026-09-18: teardown reset the remembered side, so a held
 * blinker read as a new edge on the next tick, the 3 s backoff never held, and the windows
 * flashed on and off every ~350 ms (569 open attempts in one dump).
 *
 * A [tripped] breaker holds for the rest of the session and no blinker edge lifts it: once the
 * camera daemon died, or the open failed several times in a row, every further open only feeds
 * its crash loop (Leopard 8, #552: bmmcameraserver aborts and the driver monitor faults).
 */
internal class BlindSpotBackoff {
    private var retryAt = 0L
    private var lastRequestedSide = BlindSpotSide.NONE
    private var consecutiveOpenFailures = 0

    var tripped: Boolean = false
        private set

    /** The side the decision asks for on this tick; NONE when the blinker is off. */
    fun request(side: BlindSpotSide) {
        if (side == lastRequestedSide) return
        if (side != BlindSpotSide.NONE && !tripped) retryAt = 0L
        lastRequestedSide = side
    }

    fun fail(now: Long, delayMs: Long) {
        retryAt = now + delayMs
    }

    /** A failed open: [fatal] (the daemon died) or [maxConsecutive] in a row trips the breaker. */
    fun failOpen(
        now: Long,
        delayMs: Long,
        fatal: Boolean,
        maxConsecutive: Int = DEFAULT_MAX_CONSECUTIVE_OPEN_FAILURES,
    ): Boolean {
        consecutiveOpenFailures++
        retryAt = now + delayMs
        if (fatal || consecutiveOpenFailures >= maxConsecutive) tripped = true
        return tripped
    }

    /** Trips the breaker for [reason]; logged once, on the trip itself. */
    fun trip(reason: String) {
        if (tripped) return
        tripped = true
        logTrip(reason)
    }

    /** A camera that delivered a frame: the failures before it were not a run. */
    fun resetOpenFailures() {
        consecutiveOpenFailures = 0
    }

    /** One camera failure by kind: an open ([openFailure]), the daemon's death ([fatal]) or any other. */
    fun onFailure(reason: String, now: Long, delayMs: Long, fatal: Boolean, openFailure: Boolean) {
        when {
            openFailure -> {
                val wasTripped = tripped
                if (failOpen(now, delayMs, fatal) && !wasTripped) logTrip(reason)
            }
            fatal -> trip(reason)
            else -> fail(now, delayMs)
        }
    }

    /**
     * Opens [probe] on [surfaces] on [context]. A loop cancelled meanwhile makes withContext throw
     * instead of returning the result, so it is acted on here then: a failed open is recorded, or
     * the breaker would miss it (#552), and a camera that did open is closed on [context] before
     * the caller can release its surfaces, or nobody would ever close it. The caller records the
     * failure it gets back as usual.
     */
    suspend fun open(now: Long, delayMs: Long, context: CoroutineContext, probe: AvmCameraProbe, surfaces: Map<Int, Surface>): Boolean {
        var opened: Boolean? = null
        try {
            return withContext(context) { probe.openWarm(surfaces).also { opened = it } }
        } catch (e: CancellationException) {
            when (opened) {
                false -> onFailure("open failed", now, delayMs, probe.daemonDied, openFailure = true)
                true -> withContext(NonCancellable + context) { probe.close("open cancelled") }
                null -> Unit
            }
            throw e
        }
    }

    fun blocked(now: Long): Boolean = tripped || now < retryAt

    private fun logTrip(reason: String) {
        Log.w(BLIND_SPOT_TAG, "camera circuit breaker tripped: $reason")
        Trace.event(TraceArea.CAMERA, "circuit-break", "reason" to reason)
    }

    companion object {
        const val DEFAULT_MAX_CONSECUTIVE_OPEN_FAILURES = 3
    }
}
