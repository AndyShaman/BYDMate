package com.bydmate.app.data.automation

import com.bydmate.app.data.automation.ActionDispatcher.BlockReason
import com.bydmate.app.data.remote.diParsData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests for the composite safety gate [ActionDispatcher.safetyBlockReason] which
 * combines blocked-pattern, frunk parked-only, door-unlock, and window/sunroof
 * speed checks into a single pure function used by the "Выполнить сейчас" button,
 * and of the frunk and door-unlock gates it is built from. Door unlock ("车门解锁")
 * is forbidden above 30 km/h and at unknown speed; locking ("车门上锁") is never gated.
 */
class ActionDispatcherSafetyGateTest {

    private fun gate(cmd: String, speed: Int?) =
        ActionDispatcher.safetyBlockReason(cmd, diParsData(speed = speed))

    @Test fun `blocked pattern is rejected regardless of speed`() {
        assertEquals(BlockReason.Forbidden, ActionDispatcher.safetyBlockReason("发送CAN123", null))
    }

    @Test fun `window open blocked above 120`() {
        assertEquals(BlockReason.WindowsSpeed(121), gate("车窗全开", 121))
        assertNull(gate("车窗全开", 120))
    }

    @Test fun `sunroof open blocked above 80`() {
        assertEquals(BlockReason.SunroofSpeed(81), gate("天窗全开", 81))
        assertNull(gate("天窗全开", 80))
    }

    @Test fun `frunk open only when parked and fails closed`() {
        assertEquals(BlockReason.FrunkMoving(1), gate("前备箱打开", 1))
        assertNull(ActionDispatcher.safetyBlockReason("前备箱打开", diParsData(speed = 0, gear = 1)))
        assertEquals(
            BlockReason.FrunkNotParked,
            ActionDispatcher.safetyBlockReason("前备箱打开", diParsData(speed = 0, gear = 4)),
        )
        assertEquals(
            BlockReason.FrunkNotParked,
            ActionDispatcher.safetyBlockReason("前备箱打开", diParsData(speed = 0, gear = null)),
        )
        assertEquals(BlockReason.FrunkSpeedUnknown, ActionDispatcher.safetyBlockReason("前备箱打开", null))
    }

    @Test fun `frontTrunkGateBlockReason requires speed 0 and gear Park`() {
        assertEquals(
            BlockReason.FrunkSpeedUnknown,
            ActionDispatcher.frontTrunkGateBlockReason("前备箱打开", speed = null, gear = 1),
        )
        assertEquals(
            BlockReason.FrunkMoving(5),
            ActionDispatcher.frontTrunkGateBlockReason("前备箱打开", speed = 5, gear = 1),
        )
        assertEquals(
            BlockReason.FrunkNotParked,
            ActionDispatcher.frontTrunkGateBlockReason("前备箱打开", speed = 0, gear = 4),
        )
        assertEquals(
            BlockReason.FrunkNotParked,
            ActionDispatcher.frontTrunkGateBlockReason("前备箱打开", speed = 0, gear = null),
        )
        assertNull(ActionDispatcher.frontTrunkGateBlockReason("前备箱打开", speed = 0, gear = 1))
        assertNull(ActionDispatcher.frontTrunkGateBlockReason("前备箱关闭", speed = null, gear = 4))
    }

    @Test fun `unlock blocked above 30 and fails closed`() {
        assertEquals(BlockReason.UnlockSpeed(31), gate("车门解锁", 31))
        assertNull(gate("车门解锁", 30))
        assertEquals(BlockReason.UnlockSpeedUnknown, ActionDispatcher.safetyBlockReason("车门解锁", null))
    }

    @Test fun `only the frunk open is a frunk open, not the rear trunk or a window`() {
        assertFalse(ActionDispatcher.isFrontTrunkOpenCommand("开后备箱"))
        assertFalse(ActionDispatcher.isFrontTrunkOpenCommand("主驾打开100"))
    }

    @Test fun `unlock gate passes parked, blocks fast, never gates lock or other commands`() {
        assertFalse(ActionDispatcher.isDoorUnlockCommand("车门上锁"))
        assertNull(ActionDispatcher.unlockGateBlockReason("车门解锁", 0))
        assertEquals(BlockReason.UnlockSpeed(90), ActionDispatcher.unlockGateBlockReason("车门解锁", 90))
        assertNull(ActionDispatcher.unlockGateBlockReason("车门上锁", 120))
        assertNull(ActionDispatcher.unlockGateBlockReason("车门上锁", null))
        assertNull(ActionDispatcher.unlockGateBlockReason("车窗全开", 200))
    }

    @Test fun `window open allowed when whole snapshot missing - existing semantics`() {
        assertNull(ActionDispatcher.safetyBlockReason("车窗全开", null))
    }

    @Test fun `harmless command passes`() {
        assertNull(gate("车窗关闭", 200))
    }

    @Test fun `new per-window commands are speed gated`() {
        assertNotNull(gate("后左打开100", 121))   // rear-left open blocked >120
        assertNull(gate("后左打开0", 200))         // close never gated
        assertNotNull(gate("主驾通风", 121))       // driver vent = open, blocked >120
        assertNotNull(gate("后右打开100", 121))   // rear-right open blocked >120
        assertNull(gate("后右打开0", 200))         // close never gated
        assertNotNull(gate("副驾通风", 121))       // passenger vent blocked >120
        assertNotNull(gate("后左通风", 121))       // rear-left vent blocked >120
        assertNotNull(gate("后右通风", 121))       // rear-right vent blocked >120
    }

    @Test fun `new sunroof commands gated correctly`() {
        assertNotNull(gate("天窗通风", 81))        // tilt vent = open, blocked >80
        assertNotNull(gate("天窗舒适打开", 81))    // comfort open blocked >80
        assertNull(gate("天窗停止", 200))          // stop is always allowed
    }
}
