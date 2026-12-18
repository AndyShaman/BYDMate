package com.bydmate.app.ui.charges

import org.junit.Assert.assertEquals
import org.junit.Test

class ChargeTypeLabelTest {

    @Test
    fun `manual DC session keeps its badge despite the AC gunState the draft carries`() {
        // #562: onCreateNewCharge() and the agent's manual add both store gunState=2 while the
        // editor flips type to DC. The badge must follow the type the user chose.
        assertEquals("DC", chargeTypeLabel(type = "DC", gunState = 2))
    }

    @Test
    fun `type wins over a contradicting gunState in both directions`() {
        assertEquals("AC", chargeTypeLabel(type = "AC", gunState = 3))
        assertEquals("AC", chargeTypeLabel(type = "AC", gunState = 4))
        assertEquals("DC", chargeTypeLabel(type = "DC", gunState = 2))
    }

    @Test
    fun `type agrees with the gunState for classified automatic sessions`() {
        assertEquals("AC", chargeTypeLabel(type = "AC", gunState = 2))
        assertEquals("DC", chargeTypeLabel(type = "DC", gunState = 3))
        assertEquals("DC", chargeTypeLabel(type = "DC", gunState = 4))
    }

    @Test
    fun `session without a resolved type falls back to the gunState`() {
        assertEquals("AC", chargeTypeLabel(type = null, gunState = 2))
        assertEquals("DC", chargeTypeLabel(type = null, gunState = 3))
        assertEquals("DC", chargeTypeLabel(type = null, gunState = 4))
    }

    @Test
    fun `nothing to show is a dash`() {
        assertEquals("—", chargeTypeLabel(type = null, gunState = null))
        assertEquals("—", chargeTypeLabel(type = null, gunState = 1))
        assertEquals("—", chargeTypeLabel(type = "", gunState = -10011))
    }

    @Test
    fun `unknown non-blank type is still displayed when the gunState carries no type`() {
        assertEquals("GB_DC", chargeTypeLabel(type = "GB_DC", gunState = 1))
    }
}
