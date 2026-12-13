package com.bydmate.app.data.nativestack

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.autoservice.AutoserviceClient
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.BatchReadItem
import com.bydmate.app.data.vehicle.DumpFidsResult
import com.bydmate.app.data.vehicle.HelperClient
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Di150VCP late Tyre high-byte corruption re-probe (F5):
 * Boot resolution keeps healthy Tyre (257 kPa, dev=1016); when Tyre later emits
 * corrupted high-byte word 1537, FieldGuards drops it and triggers a rate-limited
 * re-probe in FidCatalogManager so tirePressFL switches to Instrument (dev=1007, 262 kPa).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class FidCatalogManagerLateTyreFallbackTest {

    private lateinit var ctx: Context

    private val di150VcpDump = """
        BYDAutoConstants.BYDAUTO_DEVICE_TYRE=1016
        BYDAutoConstants.BYDAUTO_DEVICE_INSTRUMENT=1007
        Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT=-1728052956
        Tyre.TYRE_PRESSURE_VALUE_RIGHT_FRONT=-1728052952
        Tyre.TYRE_PRESSURE_VALUE_LEFT_REAR=-1728052948
        Tyre.TYRE_PRESSURE_VALUE_RIGHT_REAR=-1728052944
        Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE=1246781456
        Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE=1246781468
        Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE=1246781480
        Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE=1246781492
    """.trimIndent()

    private val tyreFids = setOf(-1728052956, -1728052952, -1728052948, -1728052944)
    private val instrumentFids = setOf(1246781456, 1246781468, 1246781480, 1246781492)

    private inner class ScriptedTyreHelper(
        var tyreWord: Int,
        var instrumentWord: Int,
    ) : HelperClient by mockk(relaxed = true) {
        var probeBatchCalls = 0

        override suspend fun dumpFids(): DumpFidsResult = DumpFidsResult.Success(di150VcpDump)

        override suspend fun readBatch(items: List<BatchReadItem>): List<Pair<Int, Int>>? {
            if (items.size < FidMap.entries.size) {
                probeBatchCalls++
            }
            return items.map { item ->
                when {
                    item.dev == 1016 && item.fid in tyreFids -> 0 to tyreWord
                    item.dev == 1007 && item.fid in instrumentFids -> 0 to instrumentWord
                    item.dev == 1014 && item.fid == 1246777400 -> 0 to java.lang.Float.floatToRawIntBits(75.0f)
                    item.dev == 1014 && item.fid == 1246765072 -> 0 to 1000
                    item.dev == 1009 && item.fid == 1145045016 -> 0 to java.lang.Float.floatToRawIntBits(0.0f)
                    else -> -1 to 0
                }
            }
        }
    }

    private fun silentAutoservice(): AutoserviceClient = mockk<AutoserviceClient>(relaxed = true).also {
        coEvery { it.isAvailable() } returns false
        coEvery { it.getIntRaw(any(), any()) } returns null
        coEvery { it.getInt(any(), any()) } returns null
        coEvery { it.getFloat(any(), any()) } returns null
    }

    private fun activeGate(): BatchReadGate = mockk<BatchReadGate>(relaxed = true).also {
        coEvery { it.mode() } returns BatchMode.ACTIVE
    }

    private fun settings(): SettingsRepository = mockk<SettingsRepository>().also {
        coEvery { it.getBatteryCapacity() } returns 72.9
    }

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        FidAddresses.resetToConstants()
        File(ctx.filesDir, FidCatalogManager.CACHE_FILE).delete()
    }

    @After
    fun tearDown() {
        FidAddresses.resetToConstants()
        File(ctx.filesDir, FidCatalogManager.CACHE_FILE).delete()
    }

    @Test
    fun `late Tyre high-byte corruption 1537 drops reading and switches tirePressFL to Instrument 262 kPa`() = runTest {
        val helper = ScriptedTyreHelper(tyreWord = 257, instrumentWord = 262)
        val auto = silentAutoservice()
        val manager = FidCatalogManager(ctx, helper, auto)
        val reader = NativeParsReader(auto, settings(), helper, activeGate(), kindMonitor(), manager)

        // 1. Boot resolution: healthy Tyre 257 kPa stays on dev=1016
        manager.ensureResolved()
        assertEquals(1016, FidAddresses.device("tirePressFL"))
        assertTrue(manager.resolveStatus, manager.resolveStatus.contains("installed"))

        // 2-3. Later poll tick emits corrupted high-byte word 1537 -> FieldGuards drops it
        // and triggers FidCatalogManager re-probe to Instrument (dev=1007, fid=1246781456).
        helper.tyreWord = 1537
        val corruptedTick = reader.fetch()
        assertNotNull(corruptedTick)
        assertNull("1537 must be dropped by FieldGuards on the corrupted tick", corruptedTick!!.tirePressFL)
        assertEquals(1007, FidAddresses.device("tirePressFL"))
        assertEquals(1246781456, FidAddresses.fid("tirePressFL"))

        // 4. Subsequent fetch reads 262 kPa from Instrument.
        val recoveredTick = reader.fetch()
        assertNotNull(recoveredTick)
        assertEquals(262, recoveredTick!!.tirePressFL)
    }

    @Test
    fun `healthy PSI cluster 240 triggers no re-probe and decibar Instrument 25 rejects fallback with rate limit`() = runTest {
        // 5a. PSI cluster: Tyre answers 240 (within 0..600) -> no re-probe triggered.
        val psiHelper = ScriptedTyreHelper(tyreWord = 240, instrumentWord = 24)
        val auto = silentAutoservice()
        val psiManager = FidCatalogManager(ctx, psiHelper, auto)
        val psiReader = NativeParsReader(auto, settings(), psiHelper, activeGate(), kindMonitor(), psiManager)

        psiManager.ensureResolved()
        val probesAfterBoot = psiHelper.probeBatchCalls
        val psiTick = psiReader.fetch()
        assertNotNull(psiTick)
        assertEquals(240, psiTick!!.tirePressFL)
        assertEquals(1016, FidAddresses.device("tirePressFL"))
        assertEquals("healthy 240 must not trigger re-probe", probesAfterBoot, psiHelper.probeBatchCalls)

        // 5b. Corrupted Tyre + decibar Instrument (25 < 100): fallback rejected and rate-limited.
        FidAddresses.resetToConstants()
        File(ctx.filesDir, FidCatalogManager.CACHE_FILE).delete()
        val decibarHelper = ScriptedTyreHelper(tyreWord = 257, instrumentWord = 25)
        val decibarManager = FidCatalogManager(ctx, decibarHelper, auto)
        val decibarReader = NativeParsReader(auto, settings(), decibarHelper, activeGate(), kindMonitor(), decibarManager)

        decibarManager.ensureResolved()
        assertEquals(1016, FidAddresses.device("tirePressFL"))
        decibarHelper.probeBatchCalls = 0
        decibarHelper.tyreWord = 1537

        repeat(5) {
            val tick = decibarReader.fetch()
            assertNotNull(tick)
            assertNull(tick!!.tirePressFL)
        }
        assertEquals("decibar 25 must be rejected, keeping Tyre dev=1016", 1016, FidAddresses.device("tirePressFL"))
        assertFalse("rate-limit must prevent re-probing on every 1 Hz tick", decibarHelper.probeBatchCalls > 1)
        assertEquals("exactly one re-probe attempt should occur across 5 consecutive ticks", 1, decibarHelper.probeBatchCalls)
    }
}
