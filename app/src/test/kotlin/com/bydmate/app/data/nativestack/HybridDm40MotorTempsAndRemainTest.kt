package com.bydmate.app.data.nativestack

import com.bydmate.app.data.autoservice.AutoserviceClient
import com.bydmate.app.data.push.FidPushApplier
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.BatchReadItem
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.ui.tech.inverterTempForDisplay
import com.bydmate.app.ui.tech.remainKwhForDisplay
import com.bydmate.app.ui.tech.rpmForDisplay
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Regression tests for DM 4.0 / DM 5.0 hybrid motor & inverter temperatures (_DM40_464),
 * idle rear motor RPM = 1, and the batteryRemainKwh 128.0 (0x80) firmware stub.
 */
class HybridDm40MotorTempsAndRemainTest {

    private val tangFixture = "native-stack-fixtures/tech-tangl-dm50-20261216.txt"

    private val devGb = 1039
    private val fidMotorTempFrontDm40 = 1178624024
    private val fidMotorTempRearDm40 = 1178624040
    private val fidInverterTempFrontDm40 = 1178624016
    private val fidInverterTempRearDm40 = 1178624032

    private val dm40Fids = setOf(
        fidMotorTempFrontDm40,
        fidMotorTempRearDm40,
        fidInverterTempFrontDm40,
        fidInverterTempRearDm40,
    )

    private data class Addr(val tx: Int, val dev: Int, val fid: Int)

    private fun entryAddr(field: String): Addr =
        FidMap.entries.first { it.field == field }.let { Addr(it.transact, it.device, it.fid) }

    private val socAddr = entryAddr("soc")
    private val remainAddr = entryAddr("batteryRemainKwh")
    private val insAddr = entryAddr("insulationKohm")
    private val mFAddr = entryAddr("motorTempFront")
    private val mRAddr = entryAddr("motorTempRear")
    private val iFAddr = entryAddr("inverterTempFront")
    private val iRAddr = entryAddr("inverterTempRear")
    private val hvVoltAddr = entryAddr("hvVoltage")
    private val hvCurAddr = entryAddr("hvCurrent")
    private val rFAddr = entryAddr("motorRpmFront")
    private val rRAddr = entryAddr("motorRpmRear")

    private fun floatBits(value: Float): Int = java.lang.Float.floatToRawIntBits(value)

    private fun settings(capacity: Double = 36.6): SettingsRepository =
        mockk<SettingsRepository>().also {
            coEvery { it.getBatteryCapacity() } returns capacity
        }

    private fun gate(mode: BatchMode): BatchReadGate =
        mockk<BatchReadGate>().also {
            coEvery { it.mode() } returns mode
            coEvery { it.recordComparison(any(), any()) } just Runs
            every { it.recordBatchUnavailable() } just Runs
        }

    private fun tangTechLine(): Map<String, String> =
        HybridTechFixture.techLines(tangFixture).single()

    private fun tangBatchAnswers(
        line: Map<String, String>,
        dm40Status: Int = 0,
    ): Map<Addr, Pair<Int, Int>> = buildMap {
        put(socAddr, 0 to floatBits(line.getValue("soc").toFloat()))
        put(remainAddr, 0 to floatBits(line.getValue("remain").toFloat()))
        put(insAddr, 0 to line.getValue("ins").toInt())
        put(mFAddr, 0 to line.getValue("mF").toInt())
        put(mRAddr, 0 to line.getValue("mR").toInt())
        put(iFAddr, 0 to line.getValue("iF").toInt())
        put(iRAddr, 0 to line.getValue("iR").toInt())
        put(hvVoltAddr, 0 to line.getValue("V").toInt())
        put(hvCurAddr, 0 to floatBits(line.getValue("I").toFloat()))
        put(rFAddr, 0 to line.getValue("rF").toInt())
        put(rRAddr, 0 to line.getValue("rR").toInt())
        put(Addr(5, devGb, fidMotorTempFrontDm40), dm40Status to line.getValue("mF464").toInt())
        put(Addr(5, devGb, fidMotorTempRearDm40), dm40Status to line.getValue("mR464").toInt())
        put(Addr(5, devGb, fidInverterTempFrontDm40), dm40Status to line.getValue("iF464").toInt())
        put(Addr(5, devGb, fidInverterTempRearDm40), dm40Status to line.getValue("iR464").toInt())
    }

    private fun batchHelper(
        answers: Map<Addr, Pair<Int, Int>>,
        captured: MutableList<BatchReadItem>? = null,
    ): HelperClient = mockk<HelperClient>().also { helper ->
        coEvery { helper.readBatch(any()) } answers {
            val items = firstArg<List<BatchReadItem>>()
            captured?.addAll(items)
            items.map { item ->
                answers[Addr(item.tx, item.dev, item.fid)] ?: (0 to -10011)
            }
        }
    }

    private fun adbAutoservice(
        soc: Float = 53.0f,
        remain: Float? = null,
        ints: Map<Pair<Int, Int>, Int?> = emptyMap(),
    ): AutoserviceClient = mockk<AutoserviceClient>().also { auto ->
        coEvery { auto.isAvailable() } returns true
        coEvery { auto.getInt(any(), any()) } answers {
            ints[firstArg<Int>() to secondArg<Int>()]
        }
        coEvery { auto.getIntRaw(any(), any()) } returns null
        coEvery { auto.getFloat(any(), any()) } returns null
        coEvery { auto.getFloat(socAddr.dev, socAddr.fid) } returns soc
        if (remain != null) {
            coEvery { auto.getFloat(remainAddr.dev, remainAddr.fid) } returns remain
        }
    }

    @Suppress("LongParameterList") // test helper pairing 4 EV and 4 DM40 motor/inverter temps
    private fun evAndDm40Answers(
        mF: Int,
        mR: Int,
        iF: Int,
        iR: Int,
        dm40F: Int?,
        dm40R: Int?,
        dm40IF: Int?,
        dm40IR: Int?,
        dm40Status: Int = 0,
    ): Map<Addr, Pair<Int, Int>> = buildMap {
        put(socAddr, 0 to floatBits(53.0f))
        put(mFAddr, 0 to mF)
        put(mRAddr, 0 to mR)
        put(iFAddr, 0 to iF)
        put(iRAddr, 0 to iR)
        if (dm40F != null) put(Addr(5, devGb, fidMotorTempFrontDm40), dm40Status to dm40F)
        if (dm40R != null) put(Addr(5, devGb, fidMotorTempRearDm40), dm40Status to dm40R)
        if (dm40IF != null) put(Addr(5, devGb, fidInverterTempFrontDm40), dm40Status to dm40IF)
        if (dm40IR != null) put(Addr(5, devGb, fidInverterTempRearDm40), dm40Status to dm40IR)
    }

    @Before fun setUp() {
        FidAddresses.resetToConstants()
    }

    @After fun tearDown() {
        FidAddresses.resetToConstants()
    }

    @Test fun `Tang L DM-p AWD batch poll reads DM40 temps, drops 128 kWh stub, and displays idle rear rpm 1 as 0`() = runTest {
        val line = tangTechLine()
        val reader = NativeParsReader(
            mockk<AutoserviceClient>(),
            settings(),
            batchHelper(tangBatchAnswers(line)),
            gate(BatchMode.ACTIVE),
            kindMonitor(VehicleKind.HYBRID),
        )

        val data = checkNotNull(reader.fetch())

        assertEquals(-4, data.motorTempFront)
        assertEquals(-4, data.motorTempRear)
        assertEquals(-5, data.inverterTempFront)
        assertEquals(30, data.inverterTempRear)
        assertNull(data.batteryRemainKwh)
        assertEquals(1, data.motorRpmRear)
        assertEquals(0, rpmForDisplay(data.motorRpmRear))
        assertNull(inverterTempForDisplay(data.inverterTempRear))
        assertEquals(-5, inverterTempForDisplay(data.inverterTempFront))
        assertNull(remainKwhForDisplay(data.batteryRemainKwh, data.soc))
    }

    @Test fun `Tang L DM-p AWD ADB poll reads DM40 temps and drops 128 kWh stub`() = runTest {
        val line = tangTechLine()
        val ints = mapOf(
            (mFAddr.dev to mFAddr.fid) to line.getValue("mF").toInt(),
            (mRAddr.dev to mRAddr.fid) to line.getValue("mR").toInt(),
            (iFAddr.dev to iFAddr.fid) to line.getValue("iF").toInt(),
            (iRAddr.dev to iRAddr.fid) to line.getValue("iR").toInt(),
            (rRAddr.dev to rRAddr.fid) to line.getValue("rR").toInt(),
            (devGb to fidMotorTempFrontDm40) to line.getValue("mF464").toInt(),
            (devGb to fidMotorTempRearDm40) to line.getValue("mR464").toInt(),
            (devGb to fidInverterTempFrontDm40) to line.getValue("iF464").toInt(),
            (devGb to fidInverterTempRearDm40) to line.getValue("iR464").toInt(),
        )
        val reader = NativeParsReader(
            adbAutoservice(soc = line.getValue("soc").toFloat(), remain = line.getValue("remain").toFloat(), ints = ints),
            settings(),
            mockk<HelperClient>(),
            gate(BatchMode.OFF),
            kindMonitor(VehicleKind.HYBRID),
        )

        val data = checkNotNull(reader.fetch())

        assertEquals(-4, data.motorTempFront)
        assertEquals(-4, data.motorTempRear)
        assertEquals(-5, data.inverterTempFront)
        assertEquals(30, data.inverterTempRear)
        assertNull(data.batteryRemainKwh)
        assertEquals(1, data.motorRpmRear)
    }

    @Test fun `push guard drops EV motor and inverter updates while DM40 is active and restores after reset`() = runTest {
        val line = tangTechLine()
        val reader = NativeParsReader(
            mockk<AutoserviceClient>(),
            settings(),
            batchHelper(tangBatchAnswers(line)),
            gate(BatchMode.ACTIVE),
            kindMonitor(VehicleKind.HYBRID),
        )
        checkNotNull(reader.fetch())

        for (field in listOf("motorTempFront", "motorTempRear", "inverterTempFront", "inverterTempRear")) {
            assertNull("push for $field must be ignored when DM40 is active", FidPushApplier.apply(diParsData(), field, 116, 0.0))
            assertNull("push for $field must be ignored when DM40 is active", FidPushApplier.apply(diParsData(), field, 65, 0.0))
        }
        assertEquals(460, FidPushApplier.apply(diParsData(), "hvVoltage", 460, 0.0)?.hvVoltage)

        FidAddresses.resetToConstants()
        assertEquals(35, FidPushApplier.apply(diParsData(), "motorTempRear", 35, 0.0)?.motorTempRear)
    }

    @Test fun `DM40 process latch holds across a one-tick read error without flashing EV garbage`() = runTest {
        val line = tangTechLine()
        var currentAnswers = tangBatchAnswers(line, dm40Status = 0)
        val helper = mockk<HelperClient>().also {
            coEvery { it.readBatch(any()) } answers {
                firstArg<List<BatchReadItem>>().map { item ->
                    currentAnswers[Addr(item.tx, item.dev, item.fid)] ?: (0 to -10011)
                }
            }
        }
        val reader = NativeParsReader(
            mockk<AutoserviceClient>(),
            settings(),
            helper,
            gate(BatchMode.ACTIVE),
            kindMonitor(VehicleKind.HYBRID),
        )

        val tick1 = checkNotNull(reader.fetch())
        assertEquals(-4, tick1.motorTempFront)
        assertEquals(-4, tick1.motorTempRear)

        currentAnswers = tangBatchAnswers(line, dm40Status = -1)
        val tick2 = checkNotNull(reader.fetch())
        assertNull(tick2.motorTempFront)
        assertNull(tick2.motorTempRear)
        assertNull(tick2.inverterTempFront)
        assertNull(tick2.inverterTempRear)
    }

    @Test fun `VALIDATING shadow batch does not latch DM40 mode when ADB sees only EV temps`() = runTest {
        val adbInts = mapOf(
            (mFAddr.dev to mFAddr.fid) to -40,
            (iFAddr.dev to iFAddr.fid) to -40,
            (mRAddr.dev to mRAddr.fid) to -5,
            (iRAddr.dev to iRAddr.fid) to 35,
        )
        val shadowAnswers = evAndDm40Answers(
            mF = -40, mR = 44, iF = -40, iR = 116,
            dm40F = -4, dm40R = -4, dm40IF = -5, dm40IR = 30,
        )
        val reader = NativeParsReader(
            adbAutoservice(ints = adbInts),
            settings(),
            batchHelper(shadowAnswers),
            gate(BatchMode.VALIDATING),
            kindMonitor(VehicleKind.HYBRID),
        )

        val data = checkNotNull(reader.fetch())
        assertNull(data.motorTempFront)
        assertNull(data.inverterTempFront)
        assertEquals(-5, data.motorTempRear)
        assertEquals(35, data.inverterTempRear)

        val pushed = FidPushApplier.apply(diParsData(), "motorTempRear", 40, 0.0)
        assertEquals(40, pushed?.motorTempRear)
    }

    @Test fun `FWD DM 5_0 hybrid uses whole-family DM40 switch and leaves absent rear temps null`() = runTest {
        val answers = evAndDm40Answers(
            mF = -40, iF = -40, mR = -36, iR = 65,
            dm40F = 18, dm40IF = 7, dm40R = -40, dm40IR = -40,
        )
        val reader = NativeParsReader(
            mockk<AutoserviceClient>(),
            settings(),
            batchHelper(answers),
            gate(BatchMode.ACTIVE),
            kindMonitor(VehicleKind.HYBRID),
        )

        val data = checkNotNull(reader.fetch())
        assertEquals(18, data.motorTempFront)
        assertEquals(7, data.inverterTempFront)
        assertNull(data.motorTempRear)
        assertNull(data.inverterTempRear)
    }

    @Test fun `DM 3_0 hybrid falls back to EV temps when all DM40 fids return sentinel or -40`() = runTest {
        for (deadValue in listOf(-10011, -40)) {
            FidAddresses.resetToConstants()
            val answers = evAndDm40Answers(
                mF = -40, iF = -40, mR = -5, iR = 35,
                dm40F = deadValue, dm40R = deadValue, dm40IF = deadValue, dm40IR = deadValue,
            )
            val reader = NativeParsReader(
                mockk<AutoserviceClient>(),
                settings(),
                batchHelper(answers),
                gate(BatchMode.ACTIVE),
                kindMonitor(VehicleKind.HYBRID),
            )

            val data = checkNotNull(reader.fetch())
            assertNull("deadValue=$deadValue", data.motorTempFront)
            assertNull("deadValue=$deadValue", data.inverterTempFront)
            assertEquals("deadValue=$deadValue", -5, data.motorTempRear)
            assertEquals("deadValue=$deadValue", 35, data.inverterTempRear)
            assertEquals(
                "deadValue=$deadValue",
                42,
                FidPushApplier.apply(diParsData(), "motorTempRear", 42, 0.0)?.motorTempRear,
            )
        }
    }

    @Test fun `pure EV and UNKNOWN never poll DM40 and keep EV motor temps and push`() = runTest {
        for (kind in listOf(VehicleKind.EV, VehicleKind.UNKNOWN)) {
            FidAddresses.resetToConstants()
            val captured = mutableListOf<BatchReadItem>()
            val answers = evAndDm40Answers(
                mF = 16, mR = 23, iF = 30, iR = 30,
                dm40F = -4, dm40R = -4, dm40IF = -5, dm40IR = 30,
            )
            val reader = NativeParsReader(
                mockk<AutoserviceClient>(),
                settings(capacity = 72.9),
                batchHelper(answers, captured),
                gate(BatchMode.ACTIVE),
                kindMonitor(kind),
            )

            val data = checkNotNull(reader.fetch())
            assertEquals("$kind batch size", FidMap.entries.size, captured.size)
            assertTrue("$kind must not poll DM40", captured.none { it.fid in dm40Fids })
            assertEquals("$kind motorTempFront", 16, data.motorTempFront)
            assertEquals("$kind motorTempRear", 23, data.motorTempRear)
            assertEquals("$kind inverterTempFront", 30, data.inverterTempFront)
            assertEquals("$kind inverterTempRear", 30, data.inverterTempRear)
            assertEquals(
                "$kind push",
                25,
                FidPushApplier.apply(diParsData(), "motorTempRear", 25, 0.0)?.motorTempRear,
            )
        }
    }

    @Test fun `switching from HYBRID to EV clears DM40 latch and restores EV motor push`() = runTest {
        val line = tangTechLine()
        val kindFlow = MutableStateFlow(VehicleKind.HYBRID)
        val monitor = mockk<VehicleKindMonitor>(relaxed = true) { every { kind } returns kindFlow }
        var currentAnswers = tangBatchAnswers(line)
        val helper = mockk<HelperClient>().also {
            coEvery { it.readBatch(any()) } answers {
                firstArg<List<BatchReadItem>>().map { item ->
                    currentAnswers[Addr(item.tx, item.dev, item.fid)] ?: (0 to -10011)
                }
            }
        }
        val reader = NativeParsReader(
            mockk<AutoserviceClient>(),
            settings(),
            helper,
            gate(BatchMode.ACTIVE),
            monitor,
        )

        checkNotNull(reader.fetch())
        assertNull(FidPushApplier.apply(diParsData(), "motorTempRear", 35, 0.0))

        kindFlow.value = VehicleKind.EV
        currentAnswers = evAndDm40Answers(
            mF = 16, mR = 23, iF = 30, iR = 30,
            dm40F = -4, dm40R = -4, dm40IF = -5, dm40IR = 30,
        )
        val evData = checkNotNull(reader.fetch())

        assertEquals(16, evData.motorTempFront)
        assertEquals(23, evData.motorTempRear)
        assertEquals(30, evData.inverterTempFront)
        assertEquals(30, evData.inverterTempRear)
        assertEquals(35, FidPushApplier.apply(diParsData(), "motorTempRear", 35, 0.0)?.motorTempRear)
    }

    @Test fun `VehicleKindMonitor confirming EV clears DM40 latch before next fetch`() = runTest {
        val line = tangTechLine()
        val kindSettings = mockk<SettingsRepository>().also { s ->
            coEvery { s.getString(any(), any()) } answers {
                if (firstArg<String>() == SettingsRepository.KEY_VEHICLE_KIND) VehicleKind.HYBRID.name else secondArg()
            }
            coEvery { s.setStrings(any()) } just Runs
        }
        val evReply = listOf(0 to 1048575, 0 to 12345, 0 to 255)
        val kindHelper = mockk<HelperClient>().also {
            coEvery { it.readBatch(VehicleKindMonitor.ITEMS) } returns evReply
        }
        val monitor = VehicleKindMonitor(kindSettings, kindHelper)
        monitor.awaitCache()
        assertEquals(VehicleKind.HYBRID, monitor.kind.value)

        val reader = NativeParsReader(
            mockk<AutoserviceClient>(),
            settings(),
            batchHelper(tangBatchAnswers(line)),
            gate(BatchMode.ACTIVE),
            monitor,
        )
        checkNotNull(reader.fetch())
        assertTrue(HybridMotorTemps.dm40Active)
        assertNull(FidPushApplier.apply(diParsData(), "motorTempRear", 35, 0.0))

        monitor.onServiceStart(0L)
        assertTrue(monitor.claimProbe(10_000L))
        monitor.probe(10_000L)
        assertEquals(VehicleKind.EV, monitor.kind.value)

        assertEquals(35, FidPushApplier.apply(diParsData(), "motorTempRear", 35, 0.0)?.motorTempRear)
    }

    @Test fun `in-flight HYBRID poll does not re-latch DM40 after VehicleKindMonitor confirms EV mid-batch`() = runTest {
        val kindSettings = mockk<SettingsRepository>().also { s ->
            coEvery { s.getString(any(), any()) } answers {
                if (firstArg<String>() == SettingsRepository.KEY_VEHICLE_KIND) VehicleKind.HYBRID.name else secondArg()
            }
            coEvery { s.setStrings(any()) } just Runs
        }
        val kindHelper = mockk<HelperClient>().also {
            coEvery { it.readBatch(VehicleKindMonitor.ITEMS) } returns listOf(0 to 1048575, 0 to 12345, 0 to 255)
        }
        val monitor = VehicleKindMonitor(kindSettings, kindHelper)
        monitor.awaitCache()
        assertEquals(VehicleKind.HYBRID, monitor.kind.value)

        val answers = evAndDm40Answers(
            mF = 16, mR = 23, iF = 30, iR = 30,
            dm40F = -4, dm40R = -4, dm40IF = -5, dm40IR = 30,
        )
        val batchStarted = CompletableDeferred<Unit>()
        val releaseBatch = CompletableDeferred<Unit>()
        var suspendNextBatch = false
        val helper = mockk<HelperClient>().also {
            coEvery { it.readBatch(any()) } coAnswers {
                if (suspendNextBatch) {
                    suspendNextBatch = false
                    batchStarted.complete(Unit)
                    releaseBatch.await()
                }
                firstArg<List<BatchReadItem>>().map { item ->
                    answers[Addr(item.tx, item.dev, item.fid)] ?: (0 to -10011)
                }
            }
        }
        val reader = NativeParsReader(
            mockk<AutoserviceClient>(),
            settings(),
            helper,
            gate(BatchMode.ACTIVE),
            monitor,
        )

        // Latch DM40 before the racing poll starts, then suspend the next HYBRID batch mid-flight.
        checkNotNull(reader.fetch())
        assertTrue(HybridMotorTemps.dm40Active)

        suspendNextBatch = true
        val stalePoll = async { reader.fetch() }
        batchStarted.await()

        monitor.probe(0L)
        monitor.probe(VehicleKindConfirmation.MIN_GAP_MS)
        assertEquals(VehicleKind.EV, monitor.kind.value)
        assertFalse(HybridMotorTemps.dm40Active)

        releaseBatch.complete(Unit)
        val data = checkNotNull(stalePoll.await())

        assertEquals(16, data.motorTempFront)
        assertEquals(23, data.motorTempRear)
        assertEquals(30, data.inverterTempFront)
        assertEquals(30, data.inverterTempRear)
        assertFalse(HybridMotorTemps.dm40Active)
        assertEquals(35, FidPushApplier.apply(diParsData(), "motorTempRear", 35, 0.0)?.motorTempRear)
    }

    @Test fun `batteryRemainKwh guard rejects 128 stub and out-of-range values across FieldGuards, poll, and push`() = runTest {
        assertNull(FieldGuards.double("batteryRemainKwh", 128.0))
        assertNull(FieldGuards.double("batteryRemainKwh", 255.0))
        assertNull(FieldGuards.double("batteryRemainKwh", -0.1))
        assertNull(FieldGuards.double("batteryRemainKwh", 200.1))
        assertEquals(0.0, FieldGuards.double("batteryRemainKwh", 0.0)!!, 0.001)
        assertEquals(42.9, FieldGuards.double("batteryRemainKwh", 42.9)!!, 0.001)
        assertEquals(108.8, FieldGuards.double("batteryRemainKwh", 108.8)!!, 0.001)

        assertNull(FidPushApplier.apply(diParsData(), "batteryRemainKwh", 0, 128.0))
        assertNull(FidPushApplier.apply(diParsData(), "batteryRemainKwh", 0, 255.0))
        assertNull(FidPushApplier.apply(diParsData(), "batteryRemainKwh", 0, -0.1))
        assertEquals(42.9, FidPushApplier.apply(diParsData(), "batteryRemainKwh", 0, 42.9)?.batteryRemainKwh!!, 0.001)

        val stubBatch = NativeParsReader(
            mockk<AutoserviceClient>(),
            settings(capacity = 72.9),
            batchHelper(mapOf(socAddr to (0 to floatBits(53.0f)), remainAddr to (0 to floatBits(128.0f)))),
            gate(BatchMode.ACTIVE),
            kindMonitor(VehicleKind.EV),
        )
        assertNull(checkNotNull(stubBatch.fetch()).batteryRemainKwh)

        val liveBatch = NativeParsReader(
            mockk<AutoserviceClient>(),
            settings(capacity = 72.9),
            batchHelper(mapOf(socAddr to (0 to floatBits(90.0f)), remainAddr to (0 to floatBits(108.8f)))),
            gate(BatchMode.ACTIVE),
            kindMonitor(VehicleKind.EV),
        )
        assertEquals(108.8, checkNotNull(liveBatch.fetch()).batteryRemainKwh!!, 0.001)

        val stubAdb = NativeParsReader(
            adbAutoservice(soc = 53.0f, remain = 128.0f),
            settings(capacity = 72.9),
            mockk<HelperClient>(),
            gate(BatchMode.OFF),
            kindMonitor(VehicleKind.EV),
        )
        assertNull(checkNotNull(stubAdb.fetch()).batteryRemainKwh)

        val liveAdb = NativeParsReader(
            adbAutoservice(soc = 90.0f, remain = 108.8f),
            settings(capacity = 72.9),
            mockk<HelperClient>(),
            gate(BatchMode.OFF),
            kindMonitor(VehicleKind.EV),
        )
        assertEquals(108.8, checkNotNull(liveAdb.fetch()).batteryRemainKwh!!, 0.001)
    }
}
