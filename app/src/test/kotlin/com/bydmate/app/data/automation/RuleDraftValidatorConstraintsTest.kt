package com.bydmate.app.data.automation

import com.bydmate.app.data.local.entity.TriggerDef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RuleDraftValidatorConstraintsTest {

    private fun internet() = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = "1",
        displayName = "Internet",
        kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
    )

    private fun param(name: String, value: String) = TriggerDef(
        param = name,
        chineseName = "",
        operator = ">",
        value = value,
        displayName = name,
        kind = "param",
    )

    private fun bt(address: String) = TriggerDef(
        param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
        chineseName = "",
        operator = "==",
        value = address,
        displayName = "Phone",
        kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
    )

    private fun place() = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = "",
        displayName = "Home",
        kind = "place_enter",
        placeId = 1L,
        placeName = "Home",
    )

    private fun schedule(from: Int, to: Int) = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = ScheduleSpec(from, to, emptySet()).toJson(),
        displayName = "Window",
        kind = "time_range",
    )

    @Test
    fun `empty constraints list is valid`() {
        assertNull(RuleDraftValidator.validateConstraints(emptyList()))
    }

    @Test
    fun `five valid mixed constraints are valid`() {
        val list = listOf(
            internet(),
            param("ExtTemp", "5"),
            bt("AA:BB:CC:DD:EE:FF"),
            place(),
            schedule(480, 1080),
        )
        assertNull(RuleDraftValidator.validateConstraints(list))
    }

    @Test
    fun `six constraints returns TooMany`() {
        val list = (1..6).map { param("Speed", it.toString()) }
        assertEquals(ConstraintValidationError.TooMany, RuleDraftValidator.validateConstraints(list))
    }

    @Test
    fun `disallowed event kinds return EventNotAllowed`() {
        for (kind in listOf("button_press", "service_start", "network_available")) {
            val bad = TriggerDef(param = "", chineseName = "", operator = "==", value = "1", displayName = kind, kind = kind)
            assertEquals(
                kind,
                ConstraintValidationError.EventNotAllowed(kind),
                RuleDraftValidator.validateConstraints(listOf(bad)),
            )
        }
    }

    @Test
    fun `non-numeric param value returns ValueNotNumber`() {
        assertEquals(
            ConstraintValidationError.ValueNotNumber("ExtTemp"),
            RuleDraftValidator.validateConstraints(listOf(param("ExtTemp", "abc"))),
        )
    }

    @Test
    fun `blank bluetooth device address returns BluetoothDeviceMissing`() {
        assertEquals(
            ConstraintValidationError.BluetoothDeviceMissing,
            RuleDraftValidator.validateConstraints(listOf(bt("  "))),
        )
    }

    @Test
    fun `exact-minute schedule returns ScheduleExactNotAllowed`() {
        assertEquals(
            ConstraintValidationError.ScheduleExactNotAllowed,
            RuleDraftValidator.validateConstraints(listOf(schedule(480, 480))),
        )
    }
}
