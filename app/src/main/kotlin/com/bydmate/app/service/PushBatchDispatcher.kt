package com.bydmate.app.service

import android.util.Log
import com.bydmate.app.data.autoservice.LogThrottle
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.push.FidPushApplier
import com.bydmate.app.data.push.FidPushChannel
import com.bydmate.app.data.push.FidPushLogPolicy
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.diagnostics.PerfMetrics
import com.bydmate.app.helper.push.FidPushEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * Folds daemon push bursts into the live [DiParsData] flow, throttles per-field diagnostic logs,
 * and dispatches automation evaluations while coalescing moving-window percentages.
 * Extracted from [TrackingService] to keep push orchestration modular and testable.
 */
internal class PushBatchDispatcher(
    private val fidPushChannel: FidPushChannel,
    private val automationEngine: AutomationEngine,
    private val beltProbeLog: BeltProbeLog,
    private val lastData: MutableStateFlow<DiParsData?>,
    private val sessionStartedAt: MutableStateFlow<Long?>,
    private val scope: CoroutineScope,
) {
    private val pushLogThrottle = LogThrottle(FidPushLogPolicy.DISCRETE_WINDOW_MS)
    private val analogPushLogThrottle = LogThrottle(FidPushLogPolicy.ANALOG_WINDOW_MS)

    private fun logThrottleFor(field: String) =
        if (FidPushLogPolicy.isAnalog(field)) analogPushLogThrottle else pushLogThrottle

    fun onBatch(events: List<FidPushEvent>) {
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
        val sessionId = sessionStartedAt.value
        val steps = result.evaluateSteps
        scope.launch {
            for ((field, data) in steps) {
                if (logThrottleFor(field).shouldLog("eval:$field")) Log.i("FidPush", "push $field -> evaluate")
                runCatching {
                    automationEngine.evaluateMutex.withLock { automationEngine.evaluate(data, sessionId) }
                }.onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Log.e("TrackingService", "Automation evaluate threw on push $field: ${e.message}", e)
                }
            }
        }
    }
}
