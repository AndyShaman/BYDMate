package com.bydmate.app.ui.settings

import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.WaitConditionSpec
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.TriggerDef
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticDumpBtRedactionTest {

    // F11 (P2)
    @Test
    fun `describeRuleTriggers redacts Bluetooth MAC for both bt_connected and bt_disconnected while keeping param values`() {
        val json = TriggerDef.listToJson(
            listOf(
                TriggerDef(
                    param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
                    chineseName = "",
                    operator = "==",
                    value = "AA:BB:CC:DD:EE:FF",
                    displayName = "Phone",
                    kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
                ),
                TriggerDef(
                    param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
                    chineseName = "",
                    operator = "==",
                    value = "11:22:33:44:55:66",
                    displayName = "Headset",
                    kind = AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED,
                ),
                TriggerDef(
                    param = "ExtTemp",
                    chineseName = "",
                    operator = "<",
                    value = "0",
                    displayName = "ExtTemp",
                    kind = "param",
                ),
            ),
        )

        val described = describeRuleTriggers(json)

        assertFalse(described.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(described.contains("11:22:33:44:55:66"))
        assertTrue(described.contains(AutomationEngine.TRIGGER_KIND_BT_CONNECTED))
        assertTrue(described.contains(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED))
        assertTrue(described.contains("ExtTemp"))
        assertTrue(described.contains("value=0"))
    }

    // F-13: holdSeconds in describeRuleTriggers and wait_condition details in describeRuleActions
    @Test
    fun `describeRuleTriggers prints holdSeconds and describeRuleActions prints redacted wait_condition details`() {
        val triggersJson = TriggerDef.listToJson(
            listOf(
                TriggerDef("ExtTemp", "", "<", "0", "ExtTemp", kind = "param", holdSeconds = 15),
                TriggerDef("Speed", "", ">", "20", "Speed", kind = "param", holdSeconds = 0),
            ),
        )
        val describedTriggers = describeRuleTriggers(triggersJson)
        assertTrue("expected hold=15s in: $describedTriggers", describedTriggers.contains("hold=15s"))
        val speedPart = describedTriggers.substringAfter("[param param=Speed")
        assertFalse("hold= must not be printed when holdSeconds=0: $describedTriggers", speedPart.contains("hold="))

        val btWait = ActionDef(
            command = WaitConditionAction.KIND,
            displayName = "wait",
            kind = WaitConditionAction.KIND,
            payload = WaitConditionSpec(
                condition = TriggerDef(
                    param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
                    chineseName = "",
                    operator = "==",
                    value = "AA:BB:CC:DD:EE:FF",
                    displayName = "Phone",
                    kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
                ),
                timeoutSeconds = 30,
                onTimeout = WaitConditionAction.ON_TIMEOUT_STOP,
            ).toJson(),
        )
        val placeWait = ActionDef(
            command = WaitConditionAction.KIND,
            displayName = "wait",
            kind = WaitConditionAction.KIND,
            payload = WaitConditionSpec(
                condition = TriggerDef(
                    param = "",
                    chineseName = "",
                    operator = "==",
                    value = "",
                    displayName = "Въезд в «Дача»",
                    kind = "place_enter",
                    placeId = 7L,
                    placeName = "Дача",
                ),
                timeoutSeconds = 30,
                onTimeout = WaitConditionAction.ON_TIMEOUT_STOP,
            ).toJson(),
        )

        val describedBtWait = describeRuleActions(ActionDef.listToJson(listOf(btWait)))
        assertTrue(describedBtWait.contains("wait_condition"))
        assertTrue(describedBtWait.contains("timeout=30s"))
        assertTrue(describedBtWait.contains("onTimeout=stop"))
        assertTrue(describedBtWait.contains("<redacted>"))
        assertFalse(describedBtWait.contains("AA:BB:CC:DD:EE:FF"))

        val describedPlaceWait = describeRuleActions(ActionDef.listToJson(listOf(placeWait)))
        assertTrue(describedPlaceWait.contains("placeId=7"))
        assertFalse(describedPlaceWait.contains("Дача"))
    }
}
