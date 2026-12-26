package com.bydmate.app.service

import android.util.Log
import com.bydmate.app.data.autoservice.LogThrottle
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.nativestack.TieredFidBatch
import com.bydmate.app.data.push.FidPushApplier
import com.bydmate.app.data.push.FidPushChannel
import com.bydmate.app.data.push.FidPushLogPolicy
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.diagnostics.PerfMetrics
import com.bydmate.app.helper.push.FidPushEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * Folds daemon push bursts into the live [DiParsData] flow, throttles per-field diagnostic logs,
 * and dispatches automation evaluations in strict arrival order via a single consumer coroutine
 * (preventing cross-burst reordering while keeping the binder callback thread non-blocking).
 */
internal class PushBatchDispatcher(
    private val fidPushChannel: FidPushChannel,
    private val automationEngine: AutomationEngine,
    private val beltProbeLog: BeltProbeLog,
    private val lastData: MutableStateFlow<DiParsData?>,
    private val sessionStartedAt: MutableStateFlow<Long?>,
    scope: CoroutineScope,
) {
    private data class EvalWork(
        val steps: List<Pair<String, DiParsData>>,
        val sessionId: Long?,
    )

    private val pushLogThrottle = LogThrottle(FidPushLogPolicy.DISCRETE_WINDOW_MS)
    private val analogPushLogThrottle = LogThrottle(FidPushLogPolicy.ANALOG_WINDOW_MS)
    // Unbounded FIFO channel: daemon flushes at most 5 bursts/s, so transient evaluateMutex stalls
    // never silently drop discrete transitions (door/gear/lock events).
    private val evalQueue = Channel<EvalWork>(capacity = Channel.UNLIMITED)

    init {
        scope.launch {
            for (work in evalQueue) {
                // Hold evaluateMutex across the whole burst's steps so a concurrent poll tick or
                // next burst can never interleave between ordered transitions within one burst.
                automationEngine.evaluateMutex.withLock {
                    for ((field, data) in work.steps) {
                        if (logThrottleFor(field).shouldLog("eval:$field")) {
                            Log.i("FidPush", "push $field -> evaluate")
                        }
                        runCatching {
                            automationEngine.evaluate(data, work.sessionId)
                        }.onFailure { e ->
                            if (e is CancellationException) throw e
                            Log.e("TrackingService", "Automation evaluate threw on push $field: ${e.message}", e)
                        }
                    }
                }
            }
        }
    }

    private fun logThrottleFor(field: String) =
        if (FidPushLogPolicy.isAnalog(field)) analogPushLogThrottle else pushLogThrottle

    fun onBatch(events: List<FidPushEvent>) {
        // Notify TieredFidBatch for EVERY incoming slow field before FidPushApplier filters them:
        // derived fields like maxBatTemp/minBatTemp are intentionally skipped by FidPushApplier
        // (avgBatTemp is computed on poll), yet a push must still force the next poll to run full.
        for (event in events) {
            fidPushChannel.fieldFor(event.fid)?.let(TieredFidBatch::notifySlowFieldPushed)
        }
        val result = FidPushApplier.patchBatch(
            flow = lastData,
            events = events,
            fieldFor = fidPushChannel::fieldFor,
            evaluateFields = TrackingService.PUSH_EVALUATE_FIELDS,
            coalesceFields = TrackingService.PUSH_COALESCE_FIELDS,
        )
        if (result.appliedFields.isEmpty()) return
        for ((field, event) in result.appliedFields) {
            PerfMetrics.recordPushApplied()
            if (logThrottleFor(field).shouldLog(field)) {
                Log.i("FidPush", "push fid=${event.fid} $field=${event.intValue}/${event.doubleValue} applied")
            }
        }
        lastData.value?.let(beltProbeLog::onSnapshot)
        if (result.evaluateSteps.isEmpty()) return
        evalQueue.trySend(EvalWork(result.evaluateSteps, sessionStartedAt.value))
    }
}
