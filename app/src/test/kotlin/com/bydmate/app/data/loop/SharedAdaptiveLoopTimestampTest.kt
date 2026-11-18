package com.bydmate.app.data.loop

import com.bydmate.app.data.local.EnergyDataReader
import com.bydmate.app.data.local.dao.LastStateDao
import com.bydmate.app.data.nativestack.ParsReader
import com.bydmate.app.data.remote.diParsData
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SharedAdaptiveLoopTimestampTest {
    @Test fun `producer timestamps precede fetch and survive replay`() = runTest {
        var elapsed = 100L
        var wall = 1000L
        val data = diParsData(soc = 80, mileage = 100.0, voltage12v = 12.5, powerState = 0)
        val reader = mockk<ParsReader>()
        coEvery { reader.fetch() } answers { elapsed = 200; wall = 2000; data }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val loop = SharedAdaptiveLoop(reader, mockk<LastStateDao>(relaxed = true), mockk<EnergyDataReader>(relaxed = true), dispatcher, elapsedNow = { elapsed }, wallNow = { wall })
        val job = loop.start(this)
        try {
            runCurrent()
            val first = loop.samples.first()
            assertEquals(100L, first.measuredAtElapsedMs)
            assertEquals(1000L, first.measuredAtWallMs)
            assertEquals(first, loop.samples.first())
            assertNull(TimedSnapshot(data, 1).measuredAtWallMs)
        } finally { job.cancel() }
    }
}
