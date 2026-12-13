package com.bydmate.app.data.trips

/**
 * Stable wire values for [TripEntity.source]. Magic strings replaced here.
 */
object TripSource {
    const val LIVE = "live"
    const val ENERGYDATA = "energydata"
    const val NATIVE_POLLING = "native_polling"
}

/**
 * Stable wire values for [com.bydmate.app.data.local.entity.TripEntity.energySource]:
 * distinguishes measured BMS energy from SOC-delta fallback so capacity calibration
 * never learns from its own estimates (#535).
 */
object TripEnergySource {
    const val ENERGYDATA = "energydata"
    const val BMS_COUNTER = "bms_counter"
    const val SOC_ESTIMATE = "soc_estimate"
}
