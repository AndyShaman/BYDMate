package com.bydmate.app.ui.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.testDispatcher
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.vehicle.VehicleApi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Safety lock for the manual "execute now" button in the rule editor: speed-gated commands
 * (windows, sunroof, frunk, unlock, terrain modes) read speed fresh via ActionDispatcher and
 * fail closed when the fresh read fails — even if a stale poll snapshot still says speed=0.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class AutomationExecuteCommandSafetyTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(testDispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun newVm(
        vehicleApi: VehicleApi,
        freshSpeed: suspend () -> Int?,
        staleSpeed: Int? = null,
    ): AutomationViewModel {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dispatcher = testDispatcher(vehicleApi = vehicleApi, context = ctx).apply {
            readSpeedNow = freshSpeed
        }
        return AutomationViewModel(
            ruleDao = mockk(relaxed = true),
            ruleLogDao = mockk(relaxed = true),
            placeRepository = mockk(relaxed = true),
            vehicleApi = vehicleApi,
            actionDispatcher = dispatcher,
            settingsRepository = mockk(relaxed = true),
            context = ctx,
        ).apply {
            liveSnapshot = { staleSpeed?.let { diParsData(speed = it) } }
        }
    }

    @Test
    fun `executeNow blocks window and sunroof opens when fresh speed read fails even with stale speed 0`() =
        runTest(testDispatcher) {
            val vehicleApi = mockk<VehicleApi>()
            coEvery { vehicleApi.dispatch(any()) } returns Result.success(Unit)
            val vm = newVm(vehicleApi, freshSpeed = { null }, staleSpeed = 0)

            vm.executeNow(ActionDef("车窗全开", "Открыть все окна"))
            vm.executeNow(ActionDef("天窗打开100", "Открыть люк"))
            advanceUntilIdle()

            coVerify(exactly = 0) { vehicleApi.dispatch("车窗全开") }
            coVerify(exactly = 0) { vehicleApi.dispatch("天窗打开100") }
        }

    @Test
    fun `executeNow allows safe close without speed read and window open when fresh speed is 0`() =
        runTest(testDispatcher) {
            val vehicleApi = mockk<VehicleApi>()
            coEvery { vehicleApi.dispatch(any()) } returns Result.success(Unit)
            var currentSpeed: Int? = null
            val vm = newVm(vehicleApi, freshSpeed = { currentSpeed })

            vm.executeNow(ActionDef("车窗关闭", "Закрыть окна"))
            advanceUntilIdle()
            coVerify(exactly = 1) { vehicleApi.dispatch("车窗关闭") }

            currentSpeed = 0
            vm.executeNow(ActionDef("车窗全开", "Открыть все окна"))
            advanceUntilIdle()
            coVerify(exactly = 1) { vehicleApi.dispatch("车窗全开") }
        }
}
