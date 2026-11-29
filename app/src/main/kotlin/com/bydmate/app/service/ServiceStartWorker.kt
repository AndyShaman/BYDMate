package com.bydmate.app.service

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea

/**
 * WorkManager worker that starts TrackingService.
 *
 * Used by BootReceiver instead of direct startForegroundService().
 * WorkManager guarantees execution even after process death —
 * same approach as BydConnect (ServiceStartWorker).
 */
class ServiceStartWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "ServiceStartWorker"
        const val WORK_NAME = "ServiceStart"

        /**
         * A restart enqueued by onTaskRemoved / onDestroy, and a cold boot, are dropped while the
         * screen is off or the firmware holds its quickboot-off marker (parked reboot / Sentry wake).
         * USER_PRESENT is dropped on that marker too: a Sentry wake lights the screen of a locked car.
         * Every other source starts as before.
         */
        fun shouldStart(
            source: String?,
            interactive: Boolean,
            coldBoot: Boolean = false,
            quickBootOff: Boolean = false,
        ): Boolean =
            !(quickBootOff && source == SOURCE_USER_PRESENT) &&
                ((interactive && !quickBootOff) || !(coldBoot || source == AutostartTrace.SOURCE_TASK_REMOVED ||
                    source == AutostartTrace.SOURCE_SERVICE_DESTROYED))

        /** BootReceiver's worker source for ACTION_USER_PRESENT ([AutostartTrace.actionName]). */
        private const val SOURCE_USER_PRESENT = "USER_PRESENT"
    }

    override suspend fun doWork(): Result {
        Log.i(TAG, "Starting TrackingService via WorkManager")
        ChainLog.append(applicationContext, "Worker doWork started")
        val source = inputData.getString(AutostartTrace.KEY_WORKER_SOURCE)
        val trigger = AutostartTrace.workerTrigger(source)
        val coldBoot = inputData.getBoolean(AutostartTrace.KEY_COLD_BOOT, false)
        val interactive = (applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        val quickBootOff = AutostartTrace.isQuickBootOffNow()
        if (!shouldStart(source, interactive, coldBoot, quickBootOff)) {
            val reason = if (quickBootOff) "quickboot off" else "screen off"
            Log.i(TAG, "Skipped: $reason, source=$source cold_boot=$coldBoot interactive=$interactive quickboot_off=$quickBootOff")
            Trace.event(TraceArea.APP, "start-worker skipped: $reason", "trigger" to trigger,
                "cold_boot" to coldBoot, "quickboot_off" to quickBootOff)
            return Result.success()
        }
        return try {
            val intent = Intent(applicationContext, TrackingService::class.java).apply {
                putExtra(AutostartTrace.EXTRA_TRIGGER, trigger)
                putExtra(AutostartTrace.KEY_COLD_BOOT, coldBoot)
            }
            ContextCompat.startForegroundService(applicationContext, intent)
            ChainLog.append(applicationContext, "startForegroundService OK")
            Log.i(TAG, "startForegroundService OK")
            Trace.event(TraceArea.APP, "start-worker", "trigger" to trigger, "attempt" to runAttemptCount,
                "result" to "ok", "cold_boot" to coldBoot, "quickboot_off" to quickBootOff)
            Result.success()
        } catch (e: Exception) {
            ChainLog.append(applicationContext, "startForegroundService FAILED: ${e.message}")
            Log.e(TAG, "Failed to start TrackingService: ${e.message}", e)
            Trace.event(TraceArea.APP, "start-worker", "trigger" to trigger, "attempt" to runAttemptCount,
                "result" to "retry", "error" to e.javaClass.simpleName)
            Result.retry()
        }
    }
}
