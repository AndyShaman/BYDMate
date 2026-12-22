package com.bydmate.app.data.automation

import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal enum class WaitOutcome { MET, TIMED_OUT_STOP, TIMED_OUT_CONTINUE }

/** The wait of a [WaitConditionAction], shared by the engine and the test run. */
internal object WaitConditionRunner {

    /**
     * Waits until [evaluate] answers [ConstraintEval.PASS]: a state that already holds passes at
     * once, a missing reading is waited out like a failed one. [onTick] gets the seconds left before
     * every pause; completing [skipSignal] ends the wait as if the condition held.
     */
    @Suppress("LongParameterList") // the wait plus the clock, the banner and the skip button of its two callers
    suspend fun await(
        spec: WaitConditionSpec,
        pollMs: Long = 500L,
        elapsedMs: () -> Long = SystemClock::elapsedRealtime,
        onTick: ((Int) -> Unit)? = null,
        skipSignal: CompletableDeferred<Unit>? = null,
        evaluate: suspend () -> ConstraintEval,
    ): WaitOutcome {
        if (evaluate() == ConstraintEval.PASS) return WaitOutcome.MET
        val start = elapsedMs()
        val timeoutMs = spec.timeoutSeconds * 1000L
        var remainingMs = timeoutMs
        while (remainingMs > 0L) {
            onTick?.invoke(((remainingMs + 999L) / 1000L).toInt())
            val skipped = pause(minOf(pollMs, remainingMs), skipSignal)
            if (skipped) return WaitOutcome.MET
            // The pause can last past the deadline (the head unit slept), and so can the look itself:
            // a state met since then is too late.
            remainingMs = timeoutMs - (elapsedMs() - start)
            if (remainingMs <= 0L) break
            val verdict = evaluate()
            if (skipSignal?.isCompleted == true) return WaitOutcome.MET
            remainingMs = timeoutMs - (elapsedMs() - start)
            if (verdict == ConstraintEval.PASS && remainingMs > 0L) return WaitOutcome.MET
        }
        return if (spec.onTimeout == WaitConditionAction.ON_TIMEOUT_CONTINUE) {
            WaitOutcome.TIMED_OUT_CONTINUE
        } else {
            WaitOutcome.TIMED_OUT_STOP
        }
    }

    /** Sleeps [ms]; true, and right away, once [skipSignal] completes. */
    private suspend fun pause(ms: Long, skipSignal: CompletableDeferred<Unit>?): Boolean {
        if (skipSignal == null) {
            delay(ms)
            return false
        }
        withTimeoutOrNull(ms) { skipSignal.await() }
        return skipSignal.isCompleted
    }
}
