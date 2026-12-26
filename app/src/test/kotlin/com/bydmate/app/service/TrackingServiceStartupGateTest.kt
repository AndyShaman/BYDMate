package com.bydmate.app.service

import com.bydmate.app.data.loop.TimedSnapshot
import com.bydmate.app.data.remote.diParsData
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TrackingServiceStartupGateTest {

    @Test
    fun `replayed sample older than serviceStartedElapsedMs never opens firstFreshTickReady`() {
        val service = TrackingService()
        service.serviceStartedElapsedMs = 10_000L

        service.onSampleReceivedForStartup(TimedSnapshot(diParsData(), measuredAtElapsedMs = 9_500L))
        assertFalse(
            "stale SharedAdaptiveLoop replay=1 sample from prior service instance must not complete startup gate",
            service.isFirstFreshTickReady,
        )

        service.onSampleReceivedForStartup(TimedSnapshot(diParsData(), measuredAtElapsedMs = 10_000L))
        assertTrue(
            "fresh sample measured at or after service start must complete startup gate",
            service.isFirstFreshTickReady,
        )
    }
}
