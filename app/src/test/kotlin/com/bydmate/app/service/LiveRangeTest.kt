package com.bydmate.app.service

import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveRangeTest {

    @Test fun `a hybrid takes the car's own range and never runs the estimate`() = runTest {
        var estimated = 0
        val data = diParsData(soc = 60).copy(evRangeKm = 46)
        assertEquals(46.0, liveRangeKm(VehicleKind.HYBRID, data) { estimated++; 300.0 }!!, 0.0)
        assertNull(liveRangeKm(VehicleKind.HYBRID, data.copy(evRangeKm = null)) { estimated++; 300.0 })
        assertEquals(0, estimated)
    }

    @Test fun `an EV or an unconfirmed car keeps the estimate`() = runTest {
        val data = diParsData(soc = 60).copy(evRangeKm = 46)
        assertEquals(300.0, liveRangeKm(VehicleKind.EV, data) { 300.0 }!!, 0.0)
        assertEquals(300.0, liveRangeKm(VehicleKind.UNKNOWN, data) { 300.0 }!!, 0.0)
        assertNull(liveRangeKm(VehicleKind.EV, data) { null })
    }

    private fun real(km: Double?) = RealRange(
        status = RealRangeStatus.LIVE, electric = null, petrol = null, combinedKm = km,
        combinedLowKm = null, combinedHighKm = null, band = null, temperatureEffectPercent = null, lastKnownAtWallMs = null,
    )

    @Test fun `a hybrid notification shows the rounded real range and never the car's`() {
        assertEquals(660.0, notificationRangeKm(VehicleKind.HYBRID, real(663.4), 934.0)!!, 0.0)
        assertNull(notificationRangeKm(VehicleKind.HYBRID, null, 934.0))
        assertNull(notificationRangeKm(VehicleKind.HYBRID, real(null), 934.0))
    }

    @Test fun `an EV notification keeps the estimate`() {
        assertEquals(300.0, notificationRangeKm(VehicleKind.EV, real(663.0), 300.0)!!, 0.0)
        assertNull(notificationRangeKm(VehicleKind.UNKNOWN, real(663.0), null))
    }
}
