package com.bydmate.app.data.vehicle

import com.bydmate.app.data.autoservice.AutoserviceClient
import com.bydmate.app.data.local.dao.VehicleWriteLogDao
import com.bydmate.app.data.nativestack.FidCatalog
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #531: Tang DM DiLink 3.0 (`car_autotype=52`) door lock/unlock uses fid=383 (dev=1001)
 * only when the car's catalog confirms `Bodywork.BODYWORK_FOUR_DOOR_SET == 383`.
 */
class VehicleApiImplDoors383Test {

    private val allowlist = WriteAllowlist.loadProduction { "{}" }

    private val seatStore = object : SeatChannelStore {
        override fun winner() = SeatChannel.UNKNOWN
        override fun setWinner(channel: SeatChannel) = Unit
        override fun reprobeExhausted() = false
        override fun claimReprobe() = true
    }

    private val windowStore = object : WindowChannelStore {
        override fun winner() = WindowChannel.UNKNOWN
        override fun setWinner(channel: WindowChannel) = Unit
        override fun ctrlCandidateAtMs() = 0L
        override fun setCtrlCandidateAtMs(ts: Long) = Unit
    }

    private fun catalog(name: String): FidCatalog {
        val text = checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "missing fixture $name" }
            .bufferedReader().readText()
        return FidCatalog.parse(text)
    }

    private fun api(helper: HelperClient, catalog: FidCatalog?): VehicleApiImpl = VehicleApiImpl(
        mockk<AutoserviceClient>(relaxed = true),
        helper,
        allowlist,
        mockk<VehicleWriteLogDao>(relaxed = true),
        seatStore,
        windowStore,
        rearCatalog = { catalog },
    )

    @Test
    fun `issue 531 - tang dm catalog routes doors unlock and lock to fid 383`() = runTest {
        val helper: HelperClient = mockk {
            coEvery { write(1001, any(), any()) } returns true
        }
        val tangApi = api(helper, catalog("fid-catalog-tang-dm-531.txt"))

        assertTrue(tangApi.dispatch("车门解锁").isSuccess)
        coVerify(exactly = 1) { helper.write(1001, 383, 1) }

        assertTrue(tangApi.dispatch("车门上锁").isSuccess)
        coVerify(exactly = 1) { helper.write(1001, 383, 2) }
    }

    @Test
    fun `issue 531 - null or leopard3 catalog keeps doors unlock on fid 1276141590`() = runTest {
        val helperNull: HelperClient = mockk {
            coEvery { write(1001, any(), any()) } returns true
        }
        assertTrue(api(helperNull, null).dispatch("车门解锁").isSuccess)
        coVerify(exactly = 1) { helperNull.write(1001, 1276141590, 1) }

        val helperLeopard: HelperClient = mockk {
            coEvery { write(1001, any(), any()) } returns true
        }
        assertTrue(api(helperLeopard, catalog("fid-catalog-leopard3.txt")).dispatch("车门解锁").isSuccess)
        coVerify(exactly = 1) { helperLeopard.write(1001, 1276141590, 1) }
    }
}
