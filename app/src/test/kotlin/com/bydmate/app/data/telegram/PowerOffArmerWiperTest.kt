package com.bydmate.app.data.telegram

import com.bydmate.app.data.automation.PowerOffWiperRule
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.vehicle.HelperClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test

/**
 * «Дворники при выключении» on the app side: the power-off loop keeps the daemon armed while the
 * engine wants it, re-arms a restarted daemon, and disarms until the daemon confirms.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PowerOffArmerWiperTest {

    private val reporter = mockk<TelegramReporter>(relaxed = true)
    private val helper = mockk<HelperClient>(relaxed = true)
    private val settings = mockk<SettingsRepository>(relaxed = true)
    private val want = PowerOffWiperRule()
    private lateinit var armer: PowerOffArmer

    @Before fun setUp() {
        armer = PowerOffArmer(reporter, helper, settings, PowerOffArmState(helper), want)
        every { settings.observeString(any()) } returns MutableStateFlow(null)
        coEvery { reporter.powerOffReport(any()) } returns null
        coEvery { helper.offReportDisarm() } returns true
        coEvery { helper.offWiperArm(any()) } returns true
    }

    private fun TestScope.start(): Job {
        armer.clock = { 1_790_000_000_000L + testScheduler.currentTime }
        armer.bootstrapAttempted()
        val job = launch { armer.run() }
        runCurrent()
        return job
    }

    @Test fun `wanted, the daemon is armed, and again once a minute for a restarted daemon`() = runTest {
        want.wanted = true
        val job = start()
        coVerify(exactly = 1) { helper.offWiperArm(true) }

        advanceTimeBy(PowerOffArmer.REFRESH_MS * 2 + 1)
        coVerify(exactly = 1) { helper.offWiperArm(true) }

        advanceTimeBy(PowerOffArmer.REARM_MS)
        coVerify(exactly = 2) { helper.offWiperArm(true) }
        job.cancel()
    }

    @Test fun `the Telegram outbox goes out before the wiper call, as before the wipers`() = runTest {
        want.wanted = true
        val job = start()

        coVerifyOrder {
            reporter.drainOutbox(any())
            helper.offWiperArm(true)
        }
        job.cancel()
    }

    @Test fun `not wanted from the start, the first tick disarms once`() = runTest {
        val job = start()
        advanceTimeBy(PowerOffArmer.REFRESH_MS * 3)

        coVerify(exactly = 1) { helper.offWiperArm(false) }
        coVerify(exactly = 0) { helper.offWiperArm(true) }
        job.cancel()
    }

    @Test fun `no longer wanted, disarmed on the next tick and retried until confirmed`() = runTest {
        want.wanted = true
        val job = start()
        coEvery { helper.offWiperArm(false) } returns false
        want.wanted = false
        advanceTimeBy(PowerOffArmer.REFRESH_MS + 1)
        advanceTimeBy(PowerOffArmer.REFRESH_MS)
        coVerify(exactly = 2) { helper.offWiperArm(false) }

        coEvery { helper.offWiperArm(false) } returns true
        advanceTimeBy(PowerOffArmer.REFRESH_MS)
        advanceTimeBy(PowerOffArmer.REFRESH_MS * 3)
        coVerify(exactly = 3) { helper.offWiperArm(false) }
        job.cancel()
    }

    @Test fun `an arm the daemon did not take is tried again on the next tick`() = runTest {
        want.wanted = true
        coEvery { helper.offWiperArm(true) } returns false
        val job = start()
        coEvery { helper.offWiperArm(true) } returns true
        advanceTimeBy(PowerOffArmer.REFRESH_MS + 1)

        coVerify(exactly = 2) { helper.offWiperArm(true) }
        job.cancel()
    }
}
