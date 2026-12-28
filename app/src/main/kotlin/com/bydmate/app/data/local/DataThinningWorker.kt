package com.bydmate.app.data.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.bydmate.app.data.local.dao.ChargePointDao
import com.bydmate.app.data.local.dao.TripPointDao
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

/**
 * Daily worker that thins old data points to save disk space.
 *
 * Thinning tiers:
 * - trip points: full resolution for 30 days, then ~1 point per 5 sec (the trip window
 *   cursor needs dense points; energy stays exact through the cumulative counter)
 * - charge points: full resolution for 7 days, ~1 per 15 sec up to 30 days, then ~1 per 60 sec
 *
 * Device-local watermarks bound each run to the newly eligible window aligned to the tier's
 * bucket boundary so daily runs avoid rescanning already-thinned history.
 */
@HiltWorker
class DataThinningWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val tripPointDao: TripPointDao,
    private val chargePointDao: ChargePointDao
) : CoroutineWorker(context, params) {

    internal data class ThinResult(
        val tripsDeleted: Int,
        val chargesDeleted: Int,
    )

    companion object {
        private const val TAG = "DataThinning"
        const val WORK_NAME = "data_thinning"
        /** Device-local only: intentionally excluded from BackupManager.PREFS_FILES. */
        internal const val PREFS_NAME = "data_thinning_watermarks"
        internal const val KEY_TRIP_30D = "trip_30d"
        internal const val KEY_CHARGE_7D = "charge_7d"
        internal const val KEY_CHARGE_30D = "charge_30d"
        private const val DAYS_7_MS = 7L * 24 * 60 * 60 * 1000
        private const val DAYS_30_MS = 30L * 24 * 60 * 60 * 1000
        private const val INTERVAL_15S = 15_000L
        private const val INTERVAL_60S = 60_000L
        private const val INTERVAL_5S = 5_000L

        /** Clears device-local thinning watermarks (called on DB restore so restored history thins). */
        internal fun resetWatermarks(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()

        internal suspend fun thin(
            tripPointDao: TripPointDao,
            chargePointDao: ChargePointDao,
            now: Long,
            prefs: SharedPreferences? = null,
        ): ThinResult {
            val cutoff30 = now - DAYS_30_MS
            val cutoff7 = now - DAYS_7_MS
            val tripsDeleted = thinTier(prefs, KEY_TRIP_30D, cutoff30, INTERVAL_5S) { fromTs, cutoffTs, intervalMs ->
                tripPointDao.thinOldPointsInRange(fromTs, cutoffTs, intervalMs)
            }
            val charges7Deleted = thinTier(prefs, KEY_CHARGE_7D, cutoff7, INTERVAL_15S) { fromTs, cutoffTs, intervalMs ->
                chargePointDao.thinOldPointsInRange(fromTs, cutoffTs, intervalMs)
            }
            val charges30Deleted = thinTier(prefs, KEY_CHARGE_30D, cutoff30, INTERVAL_60S) { fromTs, cutoffTs, intervalMs ->
                chargePointDao.thinOldPointsInRange(fromTs, cutoffTs, intervalMs)
            }
            return ThinResult(
                tripsDeleted = tripsDeleted,
                chargesDeleted = charges7Deleted + charges30Deleted,
            )
        }

        private suspend fun thinTier(
            prefs: SharedPreferences?,
            key: String,
            cutoffTs: Long,
            intervalMs: Long,
            thinRange: suspend (fromTs: Long, cutoffTs: Long, intervalMs: Long) -> Int,
        ): Int {
            if (cutoffTs <= 0L) return 0
            val lastWatermark = prefs?.getLong(key, 0L) ?: 0L
            if (lastWatermark > 0L && cutoffTs <= lastWatermark) return 0
            val fromTs = if (lastWatermark > 0L) (lastWatermark / intervalMs) * intervalMs else 0L
            val deleted = thinRange(fromTs, cutoffTs, intervalMs)
            prefs?.edit()?.putLong(key, cutoffTs)?.apply()
            return deleted
        }
    }

    override suspend fun doWork(): Result {
        return try {
            val now = System.currentTimeMillis()
            val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val result = thin(tripPointDao, chargePointDao, now, prefs)

            if (result.tripsDeleted > 0 || result.chargesDeleted > 0) {
                Log.i(
                    TAG,
                    "Thinned: trip_points -${result.tripsDeleted}, charge_points -${result.chargesDeleted}"
                )
            }

            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Data thinning failed: ${e.message}", e)
            Result.retry()
        }
    }
}
