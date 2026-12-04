package com.bydmate.app.data.automation

import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.TriggerDef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * «Машина выключается» runs in the daemon after the app is gone: it can only raise the wipers,
 * and its other conditions are checked beforehand, so only AND and only param conditions.
 */
class PowerOffRuleValidationTest {

    private val powerOff = TriggerDef("", "", "", "", "off", kind = PowerOffWiperRule.KIND)
    private val frost = TriggerDef("ExtTemp", "车外温度", "<", "0", "ext < 0")
    private val raise = ActionDef(PowerOffWiperRule.ACTION, "up")

    private fun validate(triggers: List<TriggerDef>, logic: String = "AND") =
        RuleDraftValidator.validateTriggers(triggers, -1L, emptyList(), triggerLogic = logic)

    @Test fun `the power-off with param conditions and AND is valid`() {
        assertNull(validate(listOf(powerOff, frost)))
        assertNull(validate(listOf(powerOff)))
    }

    @Test fun `the power-off with OR is refused`() {
        assertEquals(TriggerValidationError.PowerOffWithOr, validate(listOf(powerOff, frost), "OR"))
    }

    @Test fun `the power-off with an event or another kind of condition is refused`() {
        val start = TriggerDef("ServiceStart", "", "==", "true", "start", kind = "service_start")
        assertEquals(TriggerValidationError.PowerOffWithEvent, validate(listOf(powerOff, start)))
    }

    @Test fun `under the power-off only the wiper raise is allowed`() {
        assertFalse(RuleDraftValidator.powerOffActionsInvalid(listOf(powerOff), listOf(raise)))
        assertTrue(RuleDraftValidator.powerOffActionsInvalid(listOf(powerOff), listOf(raise, ActionDef("车窗关闭", "close"))))
        assertTrue(RuleDraftValidator.powerOffActionsInvalid(listOf(powerOff), listOf(ActionDef("车窗关闭", "close"))))
    }

    @Test fun `rules without the power-off are not limited`() {
        assertFalse(RuleDraftValidator.powerOffActionsInvalid(listOf(frost), listOf(ActionDef("车窗关闭", "close"))))
    }
}
