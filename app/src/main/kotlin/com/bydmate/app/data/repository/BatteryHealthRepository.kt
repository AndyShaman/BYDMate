package com.bydmate.app.data.repository

import com.bydmate.app.data.charging.AutoserviceChargingDetector
import com.bydmate.app.data.local.dao.BatterySnapshotDao
import com.bydmate.app.data.local.dao.DailyBatterySnapshotDao
import com.bydmate.app.data.local.entity.BatterySnapshotEntity
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BatteryHealthRepository private constructor(
    private val batterySnapshotDao: BatterySnapshotDao,
    private val dailyBatterySnapshotDao: DailyBatterySnapshotDao?,
    @Suppress("UNUSED_PARAMETER") internalInit: Boolean,
) {
    @Inject constructor(
        batterySnapshotDao: BatterySnapshotDao,
        dailyBatterySnapshotDao: DailyBatterySnapshotDao,
    ) : this(
        batterySnapshotDao = batterySnapshotDao,
        dailyBatterySnapshotDao = dailyBatterySnapshotDao,
        internalInit = false,
    )

    constructor(
        batterySnapshotDao: BatterySnapshotDao,
    ) : this(
        batterySnapshotDao = batterySnapshotDao,
        dailyBatterySnapshotDao = null,
        internalInit = false,
    )

    @Volatile private var cachedLastSoh: Double? = null
    @Volatile private var sohLoaded: Boolean = false

    suspend fun insert(snapshot: BatterySnapshotEntity): Long {
        val id = batterySnapshotDao.insert(snapshot)
        snapshot.sohPercent?.let(::updateCachedSoh)
        return id
    }

    /** A valid SoH stored outside [insert] (the daily row): keeps [getLastSoh] current. */
    fun updateCachedSoh(sohPercent: Double) {
        if (sohPercent !in AutoserviceChargingDetector.SOH_SANITY_MIN..100.0) return
        cachedLastSoh = sohPercent
        sohLoaded = true
    }

    suspend fun getLast(): BatterySnapshotEntity? = batterySnapshotDao.getLast()

    /** Cached last recorded valid SoH (%) so 1 Hz range ticks never run a Room query. */
    suspend fun getLastSoh(): Double? {
        if (!sohLoaded) {
            val loaded = if (dailyBatterySnapshotDao != null) {
                dailyBatterySnapshotDao.getLastValidSoh()
            } else {
                batterySnapshotDao.getLastValidSoh()
            }
            if (!sohLoaded) {
                cachedLastSoh = loaded
                sohLoaded = true
            }
        }
        return cachedLastSoh
    }

    /** Returns [liveSohPercent] when in [50.0..100.0], otherwise falls back to [getLastSoh]. */
    suspend fun resolveSohPercent(liveSohPercent: Double?): Double? =
        liveSohPercent?.takeIf { it in AutoserviceChargingDetector.SOH_SANITY_MIN..100.0 }
            ?: getLastSoh()

    /**
     * Calculate usable capacity from a charge session.
     * Formula: kwhCharged / (socEnd - socStart) * 100
     * Only valid when SOC delta >= [AutoserviceChargingDetector.MIN_SOC_DELTA_FOR_SNAPSHOT] (5%) for accuracy.
     */
    fun calculateCapacity(kwhCharged: Double, socStart: Int, socEnd: Int): Double? {
        val socDelta = socEnd - socStart
        // <5% too noisy for accurate capacity estimate
        if (socDelta < AutoserviceChargingDetector.MIN_SOC_DELTA_FOR_SNAPSHOT) return null
        return kwhCharged / socDelta * 100.0
    }
}
