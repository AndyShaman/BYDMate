package com.bydmate.app.ui.range

import com.bydmate.app.data.repository.ProfileCase
import com.bydmate.app.data.repository.RangeSetupRepository
import com.bydmate.app.data.repository.RangeSetupValues
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RangeSetupViewModelTest {
    private val values = RangeSetupValues(30, 83.0, 80.0, 800.0)
    private lateinit var repo: RangeSetupRepository

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        repo = mockk(relaxed = true)
        coEvery { repo.currentValues() } returns values
        coEvery { repo.profileCase() } returns ProfileCase.NONE
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    @Test fun `steppers clamp`() {
        val vm = RangeSetupViewModel(repo)
        vm.setEngineStart(5); assertEquals(10, vm.uiState.value.values.engineStartPercent)
        vm.setEngineStart(90); assertEquals(70, vm.uiState.value.values.engineStartPercent)
        vm.setEngineStart(33); assertEquals(35, vm.uiState.value.values.engineStartPercent)
        vm.setTank(5.0); assertEquals(20.0, vm.uiState.value.values.tankLitres, 0.0)
        vm.setTank(500.0); assertEquals(200.0, vm.uiState.value.values.tankLitres, 0.0)
        vm.setFullBatteryKm(1.0); assertEquals(10.0, vm.uiState.value.values.fullBatteryKm, 0.0)
        vm.setFullBatteryKm(999.0); assertEquals(300.0, vm.uiState.value.values.fullBatteryKm, 0.0)
        vm.setFullTankKm(10.0); assertEquals(100.0, vm.uiState.value.values.fullTankKm, 0.0)
        vm.setFullTankKm(5000.0); assertEquals(2000.0, vm.uiState.value.values.fullTankKm, 0.0)
        vm.setFullTankKm(830.0); assertEquals(850.0, vm.uiState.value.values.fullTankKm, 0.0)
    }

    @Test fun `other installation asks same car before saving`() {
        coEvery { repo.profileCase() } returns ProfileCase.OTHER_INSTALLATION
        val vm = RangeSetupViewModel(repo)
        assertTrue(vm.uiState.value.askSameCar)
        vm.save()
        coVerify(exactly = 0) { repo.save(any(), any()) }
        assertFalse(vm.uiState.value.saved)
        vm.answerSameCar(false)
        assertFalse(vm.uiState.value.askSameCar)
        vm.save()
        coVerify(exactly = 1) { repo.save(values, false) }
        assertTrue(vm.uiState.value.saved)
    }

    @Test fun `a rejected save shows an error`() {
        coEvery { repo.save(any(), any()) } throws IllegalArgumentException("revision too low")
        val vm = RangeSetupViewModel(repo)
        vm.save()
        assertNotNull(vm.uiState.value.error)
        assertFalse(vm.uiState.value.saved)
        assertFalse(vm.uiState.value.saving)
    }

    @Test fun `a successful save marks saved without an error`() {
        val vm = RangeSetupViewModel(repo)
        vm.save()
        coVerify { repo.save(values, null) }
        assertTrue(vm.uiState.value.saved)
        assertNull(vm.uiState.value.error)
    }
}
