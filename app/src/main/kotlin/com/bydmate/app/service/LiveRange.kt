package com.bydmate.app.service

import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.DiParsData
import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeCalculator

/**
 * Range of one poll tick. A DM-i reports its own electric range (null when it reports none) and
 * never gets [estimate]: SOC x capacity is not a range on a car whose engine refills the pack.
 */
internal suspend fun liveRangeKm(kind: VehicleKind, data: DiParsData, estimate: suspend () -> Double?): Double? =
    if (kind == VehicleKind.HYBRID) data.evRangeKm?.toDouble() else estimate()

/**
 * Range shown in the service notification. A DM-i shows the learned real range, rounded like Home,
 * and nothing while it is unknown: never the car's optimistic number. Other cars keep [lastRangeKm].
 */
internal fun notificationRangeKm(kind: VehicleKind, realRange: RealRange?, lastRangeKm: Double?): Double? =
    if (kind == VehicleKind.HYBRID) {
        realRange?.combinedKm?.let { RealRangeCalculator.roundCombined(it).toDouble() }
    } else {
        lastRangeKm
    }
