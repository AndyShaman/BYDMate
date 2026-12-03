package com.bydmate.app.ui.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.remote.DiParsData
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
 * Safety lock for the manual "execute now" button in the rule editor: window and sunroof
 * open commands must fail closed when vehicle telemetry is missing (speed unknown).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class AutomationExecuteCommandSafetyTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(testDispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun newVm(vehicleApi: VehicleApi, snapshot: () -> DiParsData?): AutomationViewModel =
        AutomationViewModel(
            ruleDao = mockk(relaxed = true),
            ruleLogDao = mockk(relaxed = true),
            placeRepository = mockk(relaxed = true),
            vehicleApi = vehicleApi,
            actionDispatcher = mockk(relaxed = true),
            settingsRepository = mockk(relaxed = true),
            context = ApplicationProvider.getApplicationContext<Context>(),
        ).apply {
            liveSnapshot = snapshot
        }

    @Test
    fun `executeNow blocks window and sunroof opens when telemetry is missing`() = runTest(testDispatcher) {
        val vehicleApi = mockk<VehicleApi>()
        coEvery { vehicleApi.dispatch(any()) } returns Result.success(Unit)
        val vm = newVm(vehicleApi) { null }

        vm.executeNow(ActionDef("车窗全开", "Открыть все окна"))
        vm.executeNow(ActionDef("天窗打开100", "Открыть люк"))
        advanceUntilIdle()

        coVerify(exactly = 0) { vehicleApi.dispatch("车窗全开") }
        coVerify(exactly = 0) { vehicleApi.dispatch("天窗打开100") }
    }

    @Test
    fun `executeNow allows safe close without telemetry and window open at standstill`() = runTest(testDispatcher) {
        val vehicleApi = mockk<VehicleApi>()
        coEvery { vehicleApi.dispatch(any()) } returns Result.success(Unit)
        var current: DiParsData? = null
        val vm = newVm(vehicleApi) { current }

        vm.executeNow(ActionDef("车窗关闭", "Закрыть окна"))
        advanceUntilIdle()
        coVerify(exactly = 1) { vehicleApi.dispatch("车窗关闭") }

        current = diParsData(speed = 0)
        vm.executeNow(ActionDef("车窗全开", "Открыть все окна"))
        advanceUntilIdle()
        coVerify(exactly = 1) { vehicleApi.dispatch("车窗全开") }
    }
}
