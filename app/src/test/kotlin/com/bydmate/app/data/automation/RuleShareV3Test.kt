package com.bydmate.app.data.automation

import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleShareV3Test {

    private fun baseRule(
        triggers: List<TriggerDef> = listOf(TriggerDef("Speed", "车速", ">", "7", "Скорость", kind = "param")),
        constraints: List<TriggerDef> = emptyList(),
        constraintLogic: String = "AND",
    ) = SharedRule.fromEntity(
        RuleEntity(
            name = "ShareV3",
            triggers = TriggerDef.listToJson(triggers),
            actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
            constraintLogic = constraintLogic,
            constraints = TriggerDef.listToJson(constraints),
        ),
    )

    private fun btConstraint(mac: String = "AA:BB:CC:DD:EE:FF", name: String = "Phone") = TriggerDef(
        param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
        chineseName = "",
        operator = "==",
        value = mac,
        displayName = name,
        kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
    )

    private fun placeConstraint(placeId: Long? = 11L, placeName: String = "Дача") = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = "",
        displayName = "Въезд в «$placeName»",
        kind = "place_enter",
        placeId = placeId,
        placeName = placeName,
    )

    private fun internetConstraint(value: String = "1") = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = value,
        displayName = "Internet",
        kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
    )

    @Test
    fun `VERSION is 3`() {
        assertEquals(3, RuleShare.VERSION)
    }

    @Test
    fun `export without constraints stays version 1 or 2`() {
        val plain = JSONObject(RuleShare.exportJson(baseRule(), "4.6.0"))
        assertEquals(1, plain.getInt("version"))

        val doubleKey = TriggerDef(
            param = AutomationEngine.TRIGGER_PARAM_STEERING_KEY,
            chineseName = "",
            operator = "==",
            value = "305",
            displayName = "Key 305",
            kind = AutomationEngine.TRIGGER_KIND_STEERING_KEY,
            press = TriggerDef.PRESS_DOUBLE,
        )
        val v2 = JSONObject(RuleShare.exportJson(baseRule(triggers = listOf(doubleKey)), "4.6.0"))
        assertEquals(2, v2.getInt("version"))
    }

    @Test
    fun `export with constraints writes version 3 and strips bt mac and placeId`() {
        val rule = baseRule(
            constraintLogic = "OR",
            constraints = listOf(btConstraint(), placeConstraint(), internetConstraint("1")),
        )
        val text = RuleShare.exportJson(rule, "4.6.0")
        val root = JSONObject(text)
        assertEquals(3, root.getInt("version"))
        assertFalse(text.contains("AA:BB:CC:DD:EE:FF"))

        val body = root.getJSONObject("rule")
        assertEquals("OR", body.getString("constraint_logic"))
        val arr = body.getJSONArray("constraints")
        assertEquals(3, arr.length())

        val btJson = arr.getJSONObject(0)
        assertEquals("", btJson.getString("value"))
        assertEquals("Phone", btJson.getString("displayName"))

        val placeJson = arr.getJSONObject(1)
        assertFalse(placeJson.has("placeId"))
        assertEquals("Дача", placeJson.getString("placeName"))
    }

    @Test
    fun `parse v3 round-trips constraintLogic and constraints`() {
        val rule = baseRule(
            constraintLogic = "OR",
            constraints = listOf(
                internetConstraint("0"),
                TriggerDef("ExtTemp", "车外温度", "<", "0", "ExtTemp", kind = "param"),
            ),
        )
        val parsed = RuleShare.parse(RuleShare.exportJson(rule, "4.6.0"), "Звонок") as RuleParseResult.Ok
        assertEquals("OR", parsed.rule.constraintLogic)
        assertEquals(2, parsed.rule.constraints.size)
        assertEquals(AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED, parsed.rule.constraints[0].kind)
        assertEquals("0", parsed.rule.constraints[0].value)
        assertEquals("ExtTemp", parsed.rule.constraints[1].param)
        assertFalse(parsed.rule.hasUnresolved())
    }

    @Test
    fun `resolvePlaces resolves place constraint by name and tracks unresolved`() {
        val rule = baseRule(constraints = listOf(placeConstraint(11L, "Дача"), placeConstraint(12L, "Офис")))
        val parsed = (RuleShare.parse(RuleShare.exportJson(rule, "4.6.0"), "Звонок") as RuleParseResult.Ok).rule
        assertEquals(listOf(0, 1), parsed.unresolvedConstraintPlaceIndexes())
        assertTrue(parsed.hasUnresolved())

        val places = listOf(PlaceEntity(id = 42L, name = "дача", lat = 54.0, lon = 27.0))
        val resolved = RuleShare.resolvePlaces(parsed, places, "Въезд в", "Выезд из")
        assertEquals(42L, resolved.constraints[0].placeId)
        assertNull(resolved.constraints[1].placeId)
        assertEquals(listOf(1), resolved.unresolvedConstraintPlaceIndexes())
        assertTrue(resolved.hasUnresolved())
        assertFalse(RuleShare.toEntity(resolved, resolved.name, enableNow = true).enabled)
    }

    @Test
    fun `parse rejects disallowed event kind in constraints as Invalid`() {
        for (kind in listOf("button_press", "service_start")) {
            val bad = TriggerDef(param = "", chineseName = "", operator = "==", value = "1", displayName = kind, kind = kind)
            val json = JSONObject(RuleShare.exportJson(baseRule(), "4.6.0")).apply {
                put("version", 3)
                getJSONObject("rule").put("constraints", JSONArray().put(bad.toJson()))
            }.toString()
            assertEquals(kind, RuleParseResult.Invalid, RuleShare.parse(json, "Звонок"))
        }
    }

    @Test
    fun `parse rejects exact-minute time_range constraint as Invalid`() {
        val exact = TriggerDef(
            param = "",
            chineseName = "",
            operator = "==",
            value = ScheduleSpec(480, 480, emptySet()).toJson(),
            displayName = "08:00",
            kind = "time_range",
        )
        val json = JSONObject(RuleShare.exportJson(baseRule(), "4.6.0")).apply {
            put("version", 3)
            getJSONObject("rule").put("constraints", JSONArray().put(exact.toJson()))
        }.toString()
        assertEquals(RuleParseResult.Invalid, RuleShare.parse(json, "Звонок"))
    }

    @Test
    fun `parse rejects unknown constraint kind and version 4 as NewerVersion`() {
        val unknown = TriggerDef(param = "", chineseName = "", operator = "==", value = "1", displayName = "x", kind = "warp_field")
        val json = JSONObject(RuleShare.exportJson(baseRule(), "4.6.0")).apply {
            put("version", 3)
            getJSONObject("rule").put("constraints", JSONArray().put(unknown.toJson()))
        }.toString()
        assertEquals(RuleParseResult.NewerVersion, RuleShare.parse(json, "Звонок"))

        val v4 = JSONObject(RuleShare.exportJson(baseRule(), "4.6.0")).apply {
            put("version", 4)
        }.toString()
        assertEquals(RuleParseResult.NewerVersion, RuleShare.parse(v4, "Звонок"))
    }
}
