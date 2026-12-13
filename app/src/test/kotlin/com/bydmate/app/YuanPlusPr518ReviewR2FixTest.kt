package com.bydmate.app

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.autoservice.AutoserviceClient
import com.bydmate.app.data.nativestack.Decoder
import com.bydmate.app.data.nativestack.FidAddress
import com.bydmate.app.data.nativestack.FidAddresses
import com.bydmate.app.data.nativestack.FidCatalog
import com.bydmate.app.data.nativestack.FidCatalogCache
import com.bydmate.app.data.nativestack.FidCatalogManager
import com.bydmate.app.data.nativestack.FidEntry
import com.bydmate.app.data.nativestack.FidMap
import com.bydmate.app.data.nativestack.FidProbe
import com.bydmate.app.data.nativestack.FidResolution
import com.bydmate.app.data.nativestack.FidResolver
import com.bydmate.app.data.vehicle.BatchReadItem
import com.bydmate.app.data.vehicle.DumpFidsResult
import com.bydmate.app.data.vehicle.FrontSeatHeatState
import com.bydmate.app.data.vehicle.HelperClient
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Failing (RED) unit tests reproducing PR #518 Codex Round 2 findings:
 * R2-Y4, R2-Y5, and R2-Y8.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class YuanPlusPr518ReviewR2FixTest {

    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        FidAddresses.resetToConstants()
        cacheFile().delete()
    }

    @After
    fun tearDown() {
        FidAddresses.resetToConstants()
        cacheFile().delete()
    }

    private fun cacheFile(): File = File(ctx.filesDir, FidCatalogManager.CACHE_FILE)

    private fun silentAutoservice(): AutoserviceClient = mockk<AutoserviceClient>(relaxed = true).also {
        coEvery { it.getIntRaw(any(), any()) } returns null
        coEvery { it.getFloat(any(), any()) } returns null
    }

    // ─── R2-Y4: post-probe collision in resolvePreferredFallbacks ─────────────

    @Test
    fun `R2-Y4 resolvePreferredFallbacks rejects fallback that collides with reverted sibling constant`() = runTest {
        val catalog = FidCatalog(
            symbols = mapOf(
                "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE" to 1246781456,
                "Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE" to 1246781468,
                "Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE" to 1246781480,
                "Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE" to 1246781492,
                "Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT" to -1728052952,
                "Tyre.TYRE_PRESSURE_VALUE_RIGHT_FRONT" to 222222,
            ),
            devices = mapOf("TYRE" to 1016, "INSTRUMENT" to 1007),
        )
        val probe = FidProbe { requests ->
            requests.map { req ->
                when {
                    req.device == 1007 -> null
                    req.device == 1016 && req.fid == -1728052952 -> 245
                    req.device == 1016 && req.fid == 222222 -> null
                    else -> null
                }
            }
        }

        val outcome = FidResolver.resolve(FidMap.all, catalog, probe, "test")

        assertNotEquals(
            "tirePressFL must not duplicate tirePressFR's reverted constant address",
            outcome.table.address("tirePressFL"),
            outcome.table.address("tirePressFR"),
        )
        assertEquals(FidMap.byField.getValue("tirePressFL").fid, outcome.table.fid("tirePressFL"))
        assertEquals(-1728052952, outcome.table.fid("tirePressFR"))
    }

    @Test
    fun `fallback-round post-probe collision rejects Instrument fallback when sibling reverts onto its address`() = runTest {
        val instrumentLf = FidAddress(1007, 1246781456)
        val entries = listOf(
            FidMap.byField.getValue("tirePressFL"),
            FidEntry(
                field = "otherSensor",
                device = instrumentLf.device,
                fid = instrumentLf.fid,
                transact = 5,
                decoder = Decoder.INT_RAW,
                symbol = "Other.PRIMARY_SYMBOL",
                preferredSymbol = "Other.FALLBACK_SYMBOL",
            ),
        )
        val catalog = FidCatalog(
            symbols = mapOf(
                "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE" to instrumentLf.fid,
                "Other.FALLBACK_SYMBOL" to 888888,
            ),
            devices = mapOf("TYRE" to 1016, "INSTRUMENT" to 1007, "OTHER" to 1007),
        )
        var probeCalls = 0
        val probe = FidProbe { requests ->
            probeCalls++
            if (probeCalls == 1) {
                List(requests.size) { null }
            } else {
                requests.map { req ->
                    when {
                        req.device == 1007 && req.fid == instrumentLf.fid -> 245
                        else -> null
                    }
                }
            }
        }

        val outcome = FidResolver.resolve(entries, catalog, probe, "test")

        assertEquals(2, probeCalls)
        assertNotEquals(
            "tirePressFL fallback must not share instrumentLf address with reverted otherSensor",
            outcome.table.address("tirePressFL"),
            outcome.table.address("otherSensor"),
        )
        assertEquals(FidMap.byField.getValue("tirePressFL").fid, outcome.table.fid("tirePressFL"))
        assertEquals(instrumentLf, outcome.table.address("otherSensor"))
        val note = outcome.table.notes.first { it.field == "tirePressFL" }
        assertEquals(FidResolution.REJECTED, note.outcome)
        assertEquals("collision", note.reason)
    }

    // ─── R2-Y5: retry cold-boot silent primary Tyre despite Instrument fallback answer ─

    @Test
    fun `R2-Y5 ensureResolved retries cold-boot silent primary Tyre even when Instrument fallback answers`() = runTest {
        val dump = """
            BYDAutoConstants.BYDAUTO_DEVICE_TYRE=1016
            BYDAutoConstants.BYDAUTO_DEVICE_INSTRUMENT=1007
            Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE=1246781456
            Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE=1246781468
            Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE=1246781480
            Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE=1246781492
            Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT=111111
        """.trimIndent()
        val helper = object : HelperClient by mockk(relaxed = true) {
            var batchCalls = 0
            override suspend fun dumpFids(): DumpFidsResult = DumpFidsResult.Success(dump)
            override suspend fun readBatch(items: List<BatchReadItem>): List<Pair<Int, Int>>? {
                batchCalls++
                return when (batchCalls) {
                    1 -> null
                    2 -> items.map { 0 to 245 }
                    else -> items.map { 0 to 245 }
                }
            }
        }

        FidCatalogManager(ctx, helper, silentAutoservice()).ensureResolved()

        assertEquals(3, helper.batchCalls)
        assertEquals(1016, FidAddresses.device("tirePressFL"))
        assertEquals(111111, FidAddresses.fid("tirePressFL"))
    }

    // ─── R2-Y8: keep same-firmware older-schema cache until re-dump succeeds ───

    @Test
    fun `R2-Y8 same-firmware schema=1 cache remains usable before and across failed re-dump`() = runTest {
        val fp = Build.FINGERPRINT ?: ""
        val symbol = FrontSeatHeatState.SYMBOLS.first()
        val expectedFid = 1335885835
        val schema1Header = "fingerprint=$fp app=${BuildConfig.VERSION_CODE} schema=1 symbols_total=1"
        cacheFile().writeText(
            """
            $schema1Header
            BYDAutoConstants.BYDAUTO_DEVICE_SETTING=1023
            $symbol=$expectedFid
            """.trimIndent(),
        )

        // Sub-case A: readable before dumpFids() runs
        val beforeDump = FidCatalogManager.readCachedCatalog(ctx)
        assertNotNull("Same-firmware schema=1 cache must remain readable before re-dump", beforeDump)
        assertEquals(expectedFid, beforeDump!!.fidOf(symbol))

        // Sub-case B: not deleted when dumpFids() fails (daemon not ready yet)
        val failingHelper = object : HelperClient by mockk(relaxed = true) {
            override suspend fun dumpFids(): DumpFidsResult = DumpFidsResult.BinderAbsent
        }
        FidCatalogManager(ctx, failingHelper, silentAutoservice()).ensureResolved()
        val afterFailedDump = FidCatalogManager.readCachedCatalog(ctx)
        assertNotNull(
            "Same-firmware schema=1 cache must not be deleted before a fresh dump succeeds",
            afterFailedDump,
        )
        assertEquals(expectedFid, afterFailedDump!!.fidOf(symbol))

        // Sub-case C (anti-vacuity): different firmware fingerprint is still rejected
        val otherHeader = FidCatalogCache.header("BYD/other-firmware:12/TEST/1", BuildConfig.VERSION_CODE, 1)
        cacheFile().writeText(
            """
            $otherHeader
            BYDAutoConstants.BYDAUTO_DEVICE_SETTING=1023
            $symbol=$expectedFid
            """.trimIndent(),
        )
        assertNull(
            "Cache from another firmware fingerprint must still be rejected",
            FidCatalogManager.readCachedCatalog(ctx),
        )
    }
}
