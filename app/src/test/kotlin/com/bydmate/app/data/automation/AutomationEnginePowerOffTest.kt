package com.bydmate.app.data.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.local.dao.RuleLogDao
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.diParsData
import com.bydmate.app.data.repository.PlaceRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * «Машина выключается»: the app is gone at the power-off, so the engine never fires such a rule.
 * While the car is on it only says whether the daemon should be armed to raise the wipers: an
 * enabled rule whose other conditions hold now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutomationEnginePowerOffTest {

    private val powerOff = TriggerDef(
        param = "", chineseName = "", operator = "", value = "", displayName = "off", kind = PowerOffWiperRule.KIND,
    )
    private val frost = TriggerDef("ExtTemp", "车外温度", "<", "0", "ext < 0")
    private val raise = ActionDef(PowerOffWiperRule.ACTION, "up")

    private fun rule(triggers: List<TriggerDef>) = RuleEntity(
        id = 1, name = "wipers", triggerLogic = "AND",
        triggers = TriggerDef.listToJson(triggers),
        actions = ActionDef.listToJson(listOf(raise)),
        cooldownSeconds = 0,
    )

    private val dispatcher = mockk<ActionDispatcher>(relaxed = true)
    private val want = PowerOffWiperRule()

    private fun engine(rules: List<RuleEntity>): AutomationEngine {
        val ruleDao = mockk<RuleDao>(relaxed = true) { coEvery { getEnabled() } returns rules }
        return AutomationEngine(
            ruleDao = ruleDao,
            ruleLogDao = mockk<RuleLogDao>(relaxed = true),
            actionDispatcher = dispatcher,
            placeRepository = mockk<PlaceRepository> { coEvery { getAllSnapshot() } returns emptyList() },
            networkAvailableMonitor = mockk<NetworkAvailableMonitor> {
                every { lastAvailableAt } returns 0L
                every { probePending } returns false
            },
            context = ApplicationProvider.getApplicationContext<Context>(),
            appStrings = com.bydmate.app.util.AppStrings(ApplicationProvider.getApplicationContext()),
            powerOffWiper = want,
        )
    }

    @Test fun `an enabled rule whose other conditions hold arms the daemon`() = runBlocking {
        engine(listOf(rule(listOf(powerOff, frost)))).evaluate(diParsData(exteriorTemp = -5), null)

        assertTrue(want.wanted)
    }

    @Test fun `when the other conditions stop holding the daemon is disarmed`() = runBlocking {
        val engine = engine(listOf(rule(listOf(powerOff, frost))))
        engine.evaluate(diParsData(exteriorTemp = -5), null)
        engine.evaluate(diParsData(exteriorTemp = 4), null)

        assertFalse(want.wanted)
    }

    @Test fun `an unknown temperature does not arm`() = runBlocking {
        engine(listOf(rule(listOf(powerOff, frost)))).evaluate(diParsData(), null)

        assertFalse(want.wanted)
    }

    @Test fun `the power-off alone arms`() = runBlocking {
        engine(listOf(rule(listOf(powerOff)))).evaluate(diParsData(), null)

        assertTrue(want.wanted)
    }

    @Test fun `no enabled power-off rule, nothing armed`() = runBlocking {
        want.wanted = true
        engine(emptyList()).evaluate(diParsData(exteriorTemp = -5), null)

        assertFalse(want.wanted)
    }

    @Test fun `the engine itself never runs the action`() = runBlocking {
        val engine = engine(listOf(rule(listOf(powerOff, frost))))
        engine.evaluate(diParsData(exteriorTemp = 4), null)
        engine.evaluate(diParsData(exteriorTemp = -5), null)
        engine.evaluate(diParsData(exteriorTemp = -6), null)

        coVerify(exactly = 0) { dispatcher.dispatch(any(), any()) }
    }
}
