package com.bydmate.app.ui.settings

import com.bydmate.app.data.automation.AutomationEngine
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
}
