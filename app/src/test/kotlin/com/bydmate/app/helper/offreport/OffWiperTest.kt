package com.bydmate.app.helper.offreport

import com.bydmate.app.data.vehicle.WriteAllowlist
import com.bydmate.app.helper.push.FID_PUSH_OK
import com.bydmate.app.helper.push.FidPushSink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * «Дворники при выключении» in the daemon: armed by the app, it raises the front wipers at the
 * power-off the report's listener sees, only on a car that has the function, in P at 0 km/h, and
 * only when they are not raised already. No firmware: the reads and the write are fakes, the
 * worker's tasks run when the test says so.
 */
class OffWiperTest {

    private val level = 315621418
    private val gearDev = 1011
    private val gearFid = 555745336
    private val speedDev = 1013
    private val speedFid = -1807745016

    private var sink: FidPushSink? = null
    private val registered = mutableListOf<Int>()
    private val tasks = mutableListOf<Pair<Long, Runnable>>()
    private val writes = mutableListOf<Triple<Int, Int, Int>>()

    /** Value words by fid; a missing fid reads as no answer. */
    private val reads = mutableMapOf<Int, Int?>()

    private val realRegistrar = OffReport.registrar
    private val realSchedule = OffReport.schedule
    private val realReader = OffReport.reader
    private val realSleep = OffReport.sleep

    @Before fun setUp() {
        OffReport.resetForTest()
        OffWiper.resetForTest()
        OffReport.registrar = { _, fid, s -> sink = s; registered += fid; FID_PUSH_OK }
        OffReport.schedule = { delayMs, task -> tasks += delayMs to task }
        OffReport.reader = { _, _ -> 2 }
        OffReport.sleep = {}
        OffWiper.reader = { _, _, fid -> reads[fid] }
        OffWiper.writer = { dev, fid, value ->
            writes += Triple(dev, fid, value)
            reads[WriteAllowlist.WIPER_SERVICE_STATE_FID] = value
            1
        }
        reads[WriteAllowlist.WIPER_SERVICE_HAS_FID] = 2
        reads[gearFid] = 1
        reads[speedFid] = 0f.toRawBits()
        reads[WriteAllowlist.WIPER_SERVICE_STATE_FID] = 2
    }

    @After fun tearDown() {
        OffReport.registrar = realRegistrar
        OffReport.schedule = realSchedule
        OffReport.reader = realReader
        OffReport.sleep = realSleep
        OffReport.resetForTest()
        OffWiper.resetForTest()
    }

    private fun runTasks() {
        while (tasks.isNotEmpty()) tasks.removeAt(0).second.run()
    }

    private fun arm() {
        OffWiper.arm(gearDev, gearFid, speedDev, speedFid)
        runTasks()
    }

    private fun powerOff() {
        sink!!.onEvent(level, 2, 0.0, 1L)
        sink!!.onEvent(level, 0, 0.0, 2L)
        runTasks()
    }

    private val raise = Triple(WriteAllowlist.WIPER_DEV, WriteAllowlist.WIPER_SERVICE_SET_FID, 1)

    @Test fun `an arm listens for the power-off without a Telegram report armed`() {
        arm()

        assertEquals(listOf(level), registered)
    }

    @Test fun `armed, the power-off raises the wipers once`() {
        arm()
        powerOff()

        assertEquals(listOf(raise), writes)
    }

    @Test fun `the raise waits a moment after the power-off, as checked on the car`() {
        arm()
        sink!!.onEvent(level, 2, 0.0, 1L)
        sink!!.onEvent(level, 0, 0.0, 2L)

        assertTrue(tasks.any { (delay, _) -> delay == OffWiper.DELAY_MS })
        assertTrue(writes.isEmpty())
    }

    @Test fun `not armed, the power-off writes nothing`() {
        OffReport.listen()
        runTasks()
        powerOff()

        assertTrue(writes.isEmpty())
    }

    @Test fun `disarmed after the arm, the power-off writes nothing`() {
        arm()
        OffWiper.disarm()
        powerOff()

        assertTrue(writes.isEmpty())
    }

    @Test fun `a car without the function gets nothing`() {
        reads[WriteAllowlist.WIPER_SERVICE_HAS_FID] = 65535
        arm()
        powerOff()

        assertTrue(writes.isEmpty())
    }

    @Test fun `not in P, nothing is written`() {
        reads[gearFid] = 4
        arm()
        powerOff()

        assertTrue(writes.isEmpty())
    }

    @Test fun `moving or speed unknown, nothing is written`() {
        for (speed in listOf(3.2f.toRawBits(), null)) {
            reads[speedFid] = speed
            writes.clear()
            arm()
            powerOff()
            assertTrue("speed=$speed", writes.isEmpty())
        }
    }

    @Test fun `a shift out of P while the other values are read writes nothing`() {
        // P is read last, right before the write, as the manual raise does.
        OffWiper.reader = { _, _, fid ->
            if (fid == speedFid) reads[gearFid] = 4
            reads[fid]
        }
        arm()
        powerOff()

        assertTrue(writes.isEmpty())
    }

    @Test fun `one arm covers one power-off, a stale arm cannot raise the wipers again and again`() {
        arm()
        powerOff()
        reads[WriteAllowlist.WIPER_SERVICE_STATE_FID] = 2
        powerOff()

        assertEquals(listOf(raise), writes)
    }

    @Test fun `wipers already raised are left alone`() {
        reads[WriteAllowlist.WIPER_SERVICE_STATE_FID] = 1
        arm()
        powerOff()

        assertTrue(writes.isEmpty())
    }
}
