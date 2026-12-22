package com.bydmate.app.data.charging

/**
 * Peak charging power seen while a charge gun is connected — the AC/DC classifier's signal for
 * a short session, handed to [AutoserviceChargingDetector.runCatchUp] at the gun-disconnect edge.
 *
 * Power is negative while energy flows into the battery, but so is regenerative braking while
 * driving. A negative sample therefore counts only while the gun is plugged in (gunConnectState
 * ≥ 2): otherwise a >15 kW regen on the way home turned the next 7 kW AC session into DC when
 * the live gun state read at its disconnect edge was unknown and the classifier fell back to
 * the observed power.
 *
 * Thread-safe: the polling loop adds samples while the edge coroutine takes and clears the peak.
 */
class ChargingPowerPeak {
    private var peakKw = 0.0

    /** Adds one poll sample; a sample outside a plugged-in session is ignored. */
    @Synchronized
    fun onSample(powerKw: Double?, chargeGunState: Int?) {
        if (powerKw == null || chargeGunState == null || chargeGunState < GUN_STATE_PLUGGED) return
        if (powerKw < 0.0) peakKw = maxOf(peakKw, -powerKw)
    }

    /** The peak |power| in kW since the last call, or null when no charging sample was seen; clears it. */
    @Synchronized
    fun takePeakKw(): Double? {
        val peak = peakKw.takeIf { it > 0.0 }
        peakKw = 0.0
        return peak
    }

    private companion object {
        /** gunConnectState 2 = AC, 3 = DC, 4 = AC_DC, 5 = VTOL; below 2 is no gun or unknown. */
        const val GUN_STATE_PLUGGED = 2
    }
}
