package com.bydmate.app.data.repository

import com.bydmate.app.domain.usage.RealRange
import com.bydmate.app.domain.usage.RealRangeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class UsageLiveBridgeRangeTest {
    private fun range(km: Double) = RealRange(RealRangeStatus.LIVE, null, null, km, null, null, null, null, null)

    @Test fun `a closed or superseded run cannot publish range`() {
        val bridge = UsageLiveBridge()
        val old = bridge.newServiceRun(); old.start()
        val current = bridge.newServiceRun(); current.start()
        old.publishRange(range(1.0))
        assertNull(bridge.realRange.value)
        current.publishRange(range(2.0))
        assertEquals(2.0, bridge.realRange.value!!.combinedKm!!, 0.0)
        current.close()
        assertNull(bridge.realRange.value)
        current.publishRange(range(3.0))
        assertNull(bridge.realRange.value)
    }

    @Test fun `invalidate clears range`() {
        val bridge = UsageLiveBridge()
        val run = bridge.newServiceRun(); run.start()
        run.publishRange(range(5.0))
        bridge.invalidate()
        assertNull(bridge.realRange.value)
        run.publishRange(range(6.0))
        assertNull(bridge.realRange.value)
    }

    @Test fun `range changes do not change publications identity`() {
        val bridge = UsageLiveBridge()
        val run = bridge.newServiceRun(); run.start()
        val before = bridge.publications.value
        run.publishRange(range(1.0)); run.publishRange(range(2.0))
        assertSame(before, bridge.publications.value)
    }
}
