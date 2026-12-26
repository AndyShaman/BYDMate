package com.bydmate.app.data.charging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChargingPowerPeakTest {

    @Test
    fun `regen while driving is not charging power`() {
        // Negative motor power while driving is regenerative braking, not charging: with the
        // gun out the sample must not raise the peak the AC/DC classifier reads at the edge.
        val peak = ChargingPowerPeak()
        peak.onSample(powerKw = -42.0, chargeGunState = 1)
        peak.onSample(powerKw = -42.0, chargeGunState = null)
        peak.onSample(powerKw = -42.0, chargeGunState = 0)
        assertNull(peak.takePeakKw())
    }

    @Test
    fun `a regen sample before an AC session does not turn it into DC`() {
        // The reported sequence: >15 kW regen on the drive, then a 7 kW AC session whose live
        // gun read at the disconnect edge is unknown. Only the AC session's own power may count.
        val peak = ChargingPowerPeak()
        peak.onSample(powerKw = -42.0, chargeGunState = 1)
        peak.onSample(powerKw = -7.0, chargeGunState = 2)
        val observed = peak.takePeakKw()!!

        assertEquals(7.0, observed, 1e-9)
        assertEquals("AC", ChargingTypeClassifier().fromObservedPowerKw(observed))
    }

    @Test
    fun `every plugged-in gun state counts`() {
        for (gun in listOf(2, 3, 4, 5)) {
            val peak = ChargingPowerPeak()
            peak.onSample(powerKw = -7.0, chargeGunState = gun)
            assertEquals("gun=$gun", 7.0, peak.takePeakKw()!!, 1e-9)
        }
    }

    @Test
    fun `peak is kept across the session and cleared by take`() {
        val peak = ChargingPowerPeak()
        peak.onSample(powerKw = -7.0, chargeGunState = 2)
        peak.onSample(powerKw = -11.0, chargeGunState = 2)
        peak.onSample(powerKw = -4.0, chargeGunState = 2)

        assertEquals(11.0, peak.takePeakKw()!!, 1e-9)
        assertNull("the peak belongs to one session only", peak.takePeakKw())
    }

    @Test
    fun `positive and zero power never raise the peak`() {
        val peak = ChargingPowerPeak()
        peak.onSample(powerKw = 5.0, chargeGunState = 2)
        peak.onSample(powerKw = 0.0, chargeGunState = 2)
        peak.onSample(powerKw = null, chargeGunState = 2)
        assertNull(peak.takePeakKw())
    }
}
