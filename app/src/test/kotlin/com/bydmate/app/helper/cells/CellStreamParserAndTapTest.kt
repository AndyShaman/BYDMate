package com.bydmate.app.helper.cells

import android.hardware.IBYDAutoListener
import android.hardware.bydauto.BYDAutoEventValue
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CellStreamParserAndTapTest {

    private val realDeviceFactory = CellStreamTap.deviceFactory
    private val realListenerFactory = CellStreamTap.listenerFactory
    private val realClock = CellStreamTap.clock
    private val realAutoWatchdog = CellStreamTap.autoWatchdog

    private var now = 1_000L

    @Before
    fun setUp() {
        CellStreamTap.resetForTest()
        CellStreamTap.autoWatchdog = false
        CellStreamTap.clock = { now }
    }

    @After
    fun tearDown() {
        CellStreamTap.resetForTest()
        CellStreamTap.deviceFactory = realDeviceFactory
        CellStreamTap.listenerFactory = realListenerFactory
        CellStreamTap.clock = realClock
        CellStreamTap.autoWatchdog = realAutoWatchdog
    }

    @Test
    fun `protocol constants match BYD GB cell stream contract`() {
        assertEquals(1039, CellStreamProtocol.GB_DEVICE)
        assertEquals(0x9900001F.toInt(), CellStreamProtocol.GB_STREAM_FID)
        assertEquals(1134559240, CellStreamProtocol.FID_CELL_COUNT)
        assertEquals(1134559248, CellStreamProtocol.FID_TEMP_COUNT)
        assertEquals(18, CellStreamProtocol.FRAME_LEN)
        assertEquals(14, CellStreamProtocol.SHORT_FRAME_LEN)
        assertEquals(0x3D, CellStreamProtocol.TYPE_VOLTAGES)
        assertEquals(0x3C, CellStreamProtocol.TYPE_TEMPS)
        assertEquals(0xFD, CellStreamProtocol.INDEX_SUMMARY_SKIP)
        assertEquals(Int.MIN_VALUE, CellStreamProtocol.TEMP_MISSING)
    }

    @Test
    fun `assembler parses voltage and temperature frames and skips 0xFD and sentinels`() {
        var ts = 5_000L
        val assembler = CellStreamAssembler { ts }

        // Frame idx=0: 3312 mV, 3315 mV, 0xFFFF (ignored)
        assertTrue(assembler.onFrame(voltageFrame(idx = 0, c0 = 3312, c1 = 3315, c2 = 0xFFFF)))
        // Frame idx=1: 0 (ignored), 3299 mV, 3301 mV
        ts = 5_100L
        assertTrue(assembler.onFrame(voltageFrame(idx = 1, c0 = 0, c1 = 3299, c2 = 3301)))
        // Summary frame idx=0xFD must be skipped
        assertFalse(assembler.onFrame(voltageFrame(idx = CellStreamProtocol.INDEX_SUMMARY_SKIP, c0 = 3300, c1 = 3300, c2 = 3300)))
        // Temperature frame idx=0: -5 C (35), 22 C (62), 0xFF (missing), 0 C (40), 0xFF, 0xFF
        ts = 5_200L
        assertTrue(assembler.onFrame(tempFrame(idx = 0, raw = intArrayOf(35, 62, 0xFF, 40, 0xFF, 0xFF))))

        val snap = assembler.snapshot(declaredCellCount = 6, declaredTempCount = 4)
        assertEquals(3, snap.framesReceived)
        assertEquals(5_200L, snap.updatedAtElapsedMs)
        assertArrayEquals(intArrayOf(3312, 3315, 0, 0, 3299, 3301), snap.cellsMv)
        assertArrayEquals(intArrayOf(-5, 22, CellStreamProtocol.TEMP_MISSING, 0), snap.tempsC)
    }

    @Test
    fun `assembler tracks voltageFrames and voltageUpdatedAtElapsedMs separately from temperature frames`() {
        var ts = 1_000L
        val assembler = CellStreamAssembler { ts }

        assertTrue(assembler.onFrame(voltageFrame(idx = 0, c0 = 3310, c1 = 3312, c2 = 3314)))
        ts = 2_000L
        assertTrue(assembler.onFrame(tempFrame(idx = 0, raw = intArrayOf(58, 59, 0xFF, 0xFF, 0xFF, 0xFF))))
        ts = 3_000L
        assertTrue(assembler.onFrame(tempFrame(idx = 1, raw = intArrayOf(60, 61, 0xFF, 0xFF, 0xFF, 0xFF))))

        val snap = assembler.snapshot(declaredCellCount = 3, declaredTempCount = 8)
        assertEquals(3, snap.framesReceived)
        assertEquals(3_000L, snap.updatedAtElapsedMs)
        assertEquals(1, snap.voltageFrames)
        assertEquals(1_000L, snap.voltageUpdatedAtElapsedMs)
    }

    @Test
    fun `assembler does not advance voltageFrames on voltage frames containing only 0 or 0xFFFF sentinels`() {
        var ts = 1_000L
        val assembler = CellStreamAssembler { ts }

        assertTrue(assembler.onFrame(voltageFrame(idx = 0, c0 = 3310, c1 = 3312, c2 = 3314)))
        ts = 2_000L
        assembler.onFrame(voltageFrame(idx = 0, c0 = 0, c1 = 0xFFFF, c2 = 0xFFFF))
        ts = 3_000L
        assembler.onFrame(voltageFrame(idx = 1, c0 = 0xFFFF, c1 = 0, c2 = 0))

        val snap = assembler.snapshot(declaredCellCount = 3, declaredTempCount = 0)
        assertEquals(1, snap.voltageFrames)
        assertEquals(1_000L, snap.voltageUpdatedAtElapsedMs)
        assertArrayEquals(intArrayOf(3310, 3312, 3314), snap.cellsMv)
    }

    @Test
    fun `assembler rejects malformed and header-mismatched frames`() {
        val assembler = CellStreamAssembler()
        assertFalse(assembler.onFrame(ByteArray(17)))
        assertFalse(assembler.onFrame(ByteArray(19)))

        val badHeader = voltageFrame(0, 3300, 3300, 3300).apply { this[2] = 0x05 }
        assertFalse(assembler.onFrame(badHeader))

        val badSubheader = voltageFrame(0, 3300, 3300, 3300).apply { this[5] = 0x03 }
        assertFalse(assembler.onFrame(badSubheader))

        val unknownType = voltageFrame(0, 3300, 3300, 3300).apply { this[3] = 0x3E }
        assertFalse(assembler.onFrame(unknownType))

        val snap = assembler.snapshot()
        assertEquals(0, snap.framesReceived)
        assertEquals(0, snap.cellsMv.size)
        assertEquals(0, snap.tempsC.size)
    }

    @Test
    fun `assembler reads the 14-byte frames of DiLink 3 and 4`() {
        val assembler = CellStreamAssembler { 7_000L }
        val v90 = hex("0000043D00001EFF0CFF0CFF0CC0") // cells 90..92 = 3327, 3327, 3327
        val v96 = hex("0000043D000020000DFF0CFF0CBC") // cells 96..98 = 3328, 3327, 3327
        val t6 = hex("0000043C000001383838383838AE") // temps 6..11 = 16 C

        assertTrue(assembler.onFrame(v90))
        assertTrue(assembler.onFrame(v96))
        assertTrue(assembler.onFrame(t6))

        val snap = assembler.snapshot(declaredCellCount = 99, declaredTempCount = 12)
        assertEquals(3, snap.framesReceived)
        assertEquals(2, snap.voltageFrames)
        assertEquals(3327, snap.cellsMv[90])
        assertEquals(3327, snap.cellsMv[91])
        assertEquals(3327, snap.cellsMv[92])
        assertEquals(3328, snap.cellsMv[96])
        assertEquals(3327, snap.cellsMv[97])
        assertEquals(3327, snap.cellsMv[98])
        assertArrayEquals(IntArray(6) { 16 }, snap.tempsC.copyOfRange(6, 12))

        // 14-byte 0x43D on channel 0x02 is accepted; non-cell and wrong-channel frames are rejected.
        assertTrue(assembler.onFrame(v90.copyOf().apply { this[5] = 0x02 }))
        assertFalse(assembler.onFrame(hex("0000043A0002B20CEB0C570000F3")))
        assertFalse(assembler.onFrame(hex("0000043B000003390138FF6464C3")))
        assertFalse(assembler.onFrame(hex("0000031600010000000000000000")))
        assertFalse(assembler.onFrame(v90.copyOf().apply { this[5] = 0x01 }))
        assertFalse(assembler.onFrame(v90.copyOf().apply { this[6] = CellStreamProtocol.INDEX_SUMMARY_SKIP.toByte() }))
        assertFalse(assembler.onFrame(voltageFrame(0, 3300, 3300, 3300).apply { this[5] = 0x00 }))

        val afterRejects = assembler.snapshot(declaredCellCount = 99, declaredTempCount = 12)
        assertEquals(4, afterRejects.framesReceived)
        assertEquals(3, afterRejects.voltageFrames)
    }

    @Test
    fun `tap logs first frame header once per length up to four and resets between sessions`() {
        val device = FakeGbDevice(setOf(CellStreamProtocol.GB_STREAM_FID))
        CellStreamTap.deviceFactory = { device }
        ShadowLog.clear()

        assertEquals(CellListenResult.STATUS_OK, CellStreamTap.listen(true).status)
        device.fireStreamFrame(hex("0000043D00001EFF0CFF0CFF0CC0"))
        device.fireStreamFrame(hex("0000043D000020000DFF0CFF0CBC"))
        device.fireStreamFrame(hex("0000011F00010000000000"))
        device.fireStreamFrame(voltageFrame(idx = 0, c0 = 3305, c1 = 3308, c2 = 3311))
        device.fireStreamFrame(ByteArray(12))
        device.fireStreamFrame(ByteArray(15))

        val logs = ShadowLog.getLogsForTag("CellStream").map { it.msg }
        val first14 = logs.filter { it.contains("first frame of 14 bytes, head=0000043D0000") }
        assertEquals(1, first14.size)
        assertFalse(first14.single().contains("1EFF0C", ignoreCase = true))
        assertTrue(logs.any { it.contains("first frame of 11 bytes, head=0000011F0001") })
        val firstFrameLogs = logs.filter { it.contains("first frame of ") }
        assertTrue("expected at most 4 first-frame logs: $firstFrameLogs", firstFrameLogs.size <= 4)
        assertFalse(firstFrameLogs.any { it.contains("first frame of 15 bytes") })

        val snap = CellStreamTap.snapshot(declaredCellCount = 99, declaredTempCount = 0)
        assertEquals(3327, snap.cellsMv[90])
        assertEquals(3328, snap.cellsMv[96])

        assertEquals(CellListenResult.STATUS_OK, CellStreamTap.listen(false).status)
        assertEquals(CellListenResult.STATUS_OK, CellStreamTap.listen(true).status)
        ShadowLog.clear()
        device.fireStreamFrame(hex("0000043D00001EFF0CFF0CFF0CC0"))
        val restartedLogs = ShadowLog.getLogsForTag("CellStream").map { it.msg }
        assertTrue(restartedLogs.any { it.contains("first frame of 14 bytes") })
    }

    @Test
    fun `assembler infers pack size when declared count is 255 saturated or zero`() {
        val assembler = CellStreamAssembler()
        // BYD Han 264 cells: idx=87 holds cells 261, 262, 263 -> inferred size 264
        assertTrue(assembler.onFrame(voltageFrame(idx = 87, c0 = 3310, c1 = 3312, c2 = 3314)))
        assertTrue(assembler.onFrame(tempFrame(idx = 2, raw = intArrayOf(60, 61, 0xFF, 0xFF, 0xFF, 0xFF))))

        val saturated = assembler.snapshot(declaredCellCount = 255, declaredTempCount = 255)
        assertEquals(264, saturated.cellsMv.size)
        assertEquals(3314, saturated.cellsMv[263])
        assertEquals(14, saturated.tempsC.size)
        assertEquals(21, saturated.tempsC[13])

        val inferred = assembler.snapshot(declaredCellCount = 0, declaredTempCount = 0)
        assertEquals(264, inferred.cellsMv.size)
        assertEquals(14, inferred.tempsC.size)

        assembler.reset()
        val afterReset = assembler.snapshot()
        assertEquals(0, afterReset.framesReceived)
        assertEquals(0, afterReset.cellsMv.size)
        assertEquals(0, afterReset.tempsC.size)
    }

    @Test
    fun `pack validator validates sum against hv voltage and incomplete cells`() {
        assertFalse(CellPackValidator.isPackSumValid(intArrayOf(), hvVoltageV = 400.0, declaredCellCount = 120))
        assertFalse(CellPackValidator.isPackSumValid(intArrayOf(3300, 0, 3300), hvVoltageV = null, declaredCellCount = 3))

        // 264 cells at 3300 mV = 871.2 V; within 3% of 870 V -> valid, outside 3% -> invalid
        val hanCells = IntArray(264) { 3300 }
        assertTrue(CellPackValidator.isPackSumValid(hanCells, hvVoltageV = 870.0, declaredCellCount = 255))
        assertFalse(CellPackValidator.isPackSumValid(hanCells, hvVoltageV = 920.0, declaredCellCount = 255))

        // Declared <= 254: valid when complete and within 10%, rejects gross >10% mismatch
        val smallPack = IntArray(100) { 3300 } // 330.0 V
        assertTrue(CellPackValidator.isPackSumValid(smallPack, hvVoltageV = null, declaredCellCount = 100))
        assertTrue(CellPackValidator.isPackSumValid(smallPack, hvVoltageV = 345.0, declaredCellCount = 100))
        assertFalse(CellPackValidator.isPackSumValid(smallPack, hvVoltageV = 450.0, declaredCellCount = 100))
    }

    @Test
    fun `pack validator rejects saturated 255 pack with fewer than 255 cells even within 3 percent hv sum`() {
        assertFalse(CellPackValidator.isPackSumValid(IntArray(252) { 3300 }, hvVoltageV = 842.0, declaredCellCount = 255))
        assertTrue(CellPackValidator.isPackSumValid(IntArray(255) { 3300 }, hvVoltageV = 842.0, declaredCellCount = 255))
    }

    @Test
    fun `vendor register and unregister run with CellStreamTap lock free`() {
        val device = FakeGbDevice(setOf(CellStreamProtocol.GB_STREAM_FID))
        CellStreamTap.deviceFactory = { device }

        val started = CellStreamTap.listen(true)
        assertEquals(CellListenResult.STATUS_OK, started.status)

        val stopped = CellStreamTap.listen(false)
        assertEquals(CellListenResult.STATUS_OK, stopped.status)

        assertTrue("expected register/unregister calls", device.lockFreeOnVendorCall.size >= 2)
        assertTrue(
            "CellStreamTap.lock must never be held during vendor register/unregister",
            device.lockFreeOnVendorCall.all { it },
        )
        assertEquals(1, device.unregisterCalls)
    }

    @Test
    fun `tap delivers frames through listener and supports listen off`() {
        val device = FakeGbDevice(setOf(CellStreamProtocol.GB_STREAM_FID))
        CellStreamTap.deviceFactory = { device }

        assertEquals(CellListenResult.STATUS_OK, CellStreamTap.listen(true).status)
        now = 2_500L
        device.fireStreamFrame(voltageFrame(idx = 0, c0 = 3305, c1 = 3308, c2 = 3311))
        device.fireStreamFrame(tempFrame(idx = 0, raw = intArrayOf(58, 59, 0xFF, 0xFF, 0xFF, 0xFF)))

        val snap = CellStreamTap.snapshot(declaredCellCount = 3, declaredTempCount = 2)
        assertEquals(2, snap.framesReceived)
        assertEquals(2_500L, snap.updatedAtElapsedMs)
        assertArrayEquals(intArrayOf(3305, 3308, 3311), snap.cellsMv)
        assertArrayEquals(intArrayOf(18, 19), snap.tempsC)

        assertEquals(CellListenResult.STATUS_OK, CellStreamTap.listen(false).status)
        assertEquals(1, device.unregisterCalls)
    }

    @Test
    fun `tap reports unsupported when fid missing from feature map or vendor class absent`() {
        val unsupportedDevice = FakeGbDevice(knownFids = emptySet())
        CellStreamTap.deviceFactory = { unsupportedDevice }
        val notMapped = CellStreamTap.listen(true)
        assertEquals(CellListenResult.STATUS_UNSUPPORTED, notMapped.status)

        CellStreamTap.resetForTest()
        CellStreamTap.autoWatchdog = false
        CellStreamTap.clock = { now }
        CellStreamTap.deviceFactory = { throw ClassNotFoundException("BYDAutoGBDevice") }
        val missingClass = CellStreamTap.listen(true)
        assertEquals(CellListenResult.STATUS_UNSUPPORTED, missingClass.status)
    }

    @Test
    fun `tap reports failed when vendor register throws security or runtime error`() {
        val failingDevice = FakeGbDevice(
            knownFids = setOf(CellStreamProtocol.GB_STREAM_FID),
            throwOnRegister = SecurityException("permission denied"),
        )
        CellStreamTap.deviceFactory = { failingDevice }

        val result = CellStreamTap.listen(true)
        assertNotEquals(CellListenResult.STATUS_OK, result.status)
        assertEquals(CellListenResult.STATUS_FAILED, result.status)
    }

    @Test
    fun `watchdog expires after 30s without contact and unregisters outside lock`() {
        val device = FakeGbDevice(setOf(CellStreamProtocol.GB_STREAM_FID))
        CellStreamTap.deviceFactory = { device }

        assertEquals(CellListenResult.STATUS_OK, CellStreamTap.listen(true).status)

        now += 20_000L
        assertFalse(CellStreamTap.checkWatchdog())
        assertEquals(0, device.unregisterCalls)

        // App heartbeat (snapshot poll) refreshes lastContactMs; incoming BMS frames alone must NOT
        // keep the listener alive if the app died.
        CellStreamTap.snapshot()
        now += 20_000L
        device.fireStreamFrame(voltageFrame(idx = 0, c0 = 3300, c1 = 3300, c2 = 3300))
        assertFalse(CellStreamTap.checkWatchdog())

        now += 10_000L
        assertTrue(CellStreamTap.checkWatchdog())
        assertEquals(1, device.unregisterCalls)
        assertTrue(
            "watchdog unregister must run outside CellStreamTap.lock",
            device.lockFreeOnVendorCall.all { it },
        )
        // Second call after expiry does nothing
        assertFalse(CellStreamTap.checkWatchdog())
    }

    @Test
    fun `tap retries failed unregisterListener outside lock until it succeeds`() {
        val device = FakeGbDevice(setOf(CellStreamProtocol.GB_STREAM_FID))
        CellStreamTap.deviceFactory = { device }

        assertEquals(CellListenResult.STATUS_OK, CellStreamTap.listen(true).status)
        device.failNextUnregisterCount = 1

        assertEquals(CellListenResult.STATUS_OK, CellStreamTap.listen(false).status)
        assertEquals(1, device.unregisterCalls)
        assertEquals(0, device.successfulUnregisterCalls)

        CellStreamTap.checkWatchdog()
        assertEquals(2, device.unregisterCalls)
        assertEquals(1, device.successfulUnregisterCalls)
        assertTrue(
            "retried unregisterListener must run with CellStreamTap.lock free",
            device.lockFreeOnVendorCall.all { it },
        )

        CellStreamTap.checkWatchdog()
        assertEquals(2, device.unregisterCalls)
        assertEquals(1, device.successfulUnregisterCalls)
    }

    @Test
    fun `tap refuses new registration while unregister is still pending and ignores stale listener frames`() {
        val device = FakeGbDevice(setOf(CellStreamProtocol.GB_STREAM_FID))
        CellStreamTap.deviceFactory = { device }

        assertEquals(CellListenResult.STATUS_OK, CellStreamTap.listen(true).status)
        assertEquals(1, device.registerCalls)
        val oldListener = device.registeredListeners.single()

        device.failNextUnregisterCount = 2

        CellStreamTap.listen(false)
        assertEquals(1, device.unregisterCalls)
        assertEquals(0, device.successfulUnregisterCalls)

        val refused = CellStreamTap.listen(true)
        assertEquals(2, device.unregisterCalls)
        assertEquals(0, device.successfulUnregisterCalls)
        assertEquals(CellListenResult.STATUS_FAILED, refused.status)
        assertEquals(1, device.registerCalls)

        now = 2_000L
        device.fireStreamFrameOn(oldListener, voltageFrame(idx = 0, c0 = 3305, c1 = 3308, c2 = 3311))
        assertEquals(0, CellStreamTap.snapshot(declaredCellCount = 3, declaredTempCount = 0).framesReceived)

        device.failNextUnregisterCount = 0
        val recovered = CellStreamTap.listen(true)
        assertEquals(CellListenResult.STATUS_OK, recovered.status)
        assertEquals(1, device.successfulUnregisterCalls)
        assertEquals(2, device.registerCalls)
        val newListener = device.registeredListeners.last()

        now = 3_000L
        device.fireStreamFrameOn(oldListener, voltageFrame(idx = 0, c0 = 3305, c1 = 3308, c2 = 3311))
        assertEquals(0, CellStreamTap.snapshot(declaredCellCount = 3, declaredTempCount = 0).framesReceived)

        now = 4_000L
        device.fireStreamFrameOn(newListener, voltageFrame(idx = 0, c0 = 3320, c1 = 3321, c2 = 3322))
        val snap = CellStreamTap.snapshot(declaredCellCount = 3, declaredTempCount = 0)
        assertEquals(1, snap.framesReceived)
        assertArrayEquals(intArrayOf(3320, 3321, 3322), snap.cellsMv)
    }

    private fun voltageFrame(idx: Int, c0: Int, c1: Int, c2: Int): ByteArray = ByteArray(18).apply {
        this[0] = 0x00
        this[1] = 0x00
        this[2] = 0x04
        this[3] = CellStreamProtocol.TYPE_VOLTAGES.toByte()
        this[4] = 0x00
        this[5] = 0x02
        this[10] = idx.toByte()
        putLe16(this, 11, c0)
        putLe16(this, 13, c1)
        putLe16(this, 15, c2)
    }

    private fun tempFrame(idx: Int, raw: IntArray): ByteArray = ByteArray(18).apply {
        this[0] = 0x00
        this[1] = 0x00
        this[2] = 0x04
        this[3] = CellStreamProtocol.TYPE_TEMPS.toByte()
        this[4] = 0x00
        this[5] = 0x02
        this[10] = idx.toByte()
        for (i in 0 until minOf(6, raw.size)) {
            this[11 + i] = raw[i].toByte()
        }
    }

    private fun putLe16(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun hex(text: String): ByteArray {
        require(text.length % 2 == 0) { "hex length must be even" }
        return ByteArray(text.length / 2) { i ->
            text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun lockIsFree(): Boolean {
        if (Thread.holdsLock(CellStreamTap.lock)) return false
        var acquired = false
        val probe = Thread { synchronized(CellStreamTap.lock) { acquired = true } }
        probe.start()
        probe.join(1_000L)
        return acquired
    }

    private inner class FakeGbDevice(
        private val knownFids: Set<Int>,
        private val throwOnRegister: Throwable? = null,
    ) {
        private val mIBYDAutoListenerMap = FakeListenerMap()
        var listener: IBYDAutoListener? = null
        val registeredListeners = mutableListOf<IBYDAutoListener>()
        val lockFreeOnVendorCall = mutableListOf<Boolean>()
        var registerCalls = 0
        var unregisterCalls = 0
        var successfulUnregisterCalls = 0
        var failNextUnregisterCount = 0

        fun registerListener(listener: IBYDAutoListener, featureIds: IntArray) {
            lockFreeOnVendorCall += lockIsFree()
            throwOnRegister?.let { throw it }
            registerCalls++
            registeredListeners += listener
            this.listener = listener
            featureIds.filterTo(mIBYDAutoListenerMap.ids) { it in knownFids }
        }

        fun unregisterListener(listener: IBYDAutoListener) {
            lockFreeOnVendorCall += lockIsFree()
            unregisterCalls++
            if (failNextUnregisterCount > 0) {
                failNextUnregisterCount--
                error("binder busy")
            }
            if (this.listener === listener) this.listener = null
            successfulUnregisterCalls++
        }

        fun fireStreamFrame(frame: ByteArray) {
            listener?.let { fireStreamFrameOn(it, frame) }
        }

        fun fireStreamFrameOn(target: IBYDAutoListener, frame: ByteArray) {
            val event = BYDAutoEventValue().apply { bufferDataValue = frame }
            target.onDataEventChanged(CellStreamProtocol.GB_STREAM_FID, event)
        }
    }

    private class FakeListenerMap {
        val ids = mutableSetOf<Int>()
        fun containsId(id: Int): Boolean = id in ids
    }
}
