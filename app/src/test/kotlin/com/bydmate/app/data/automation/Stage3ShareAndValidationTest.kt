package com.bydmate.app.data.automation

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.local.database.AppDatabase
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Stage3ShareAndValidationTest {

    private fun speedTrigger(holdSeconds: Int = 0) = TriggerDef(
        param = "Speed",
        chineseName = "",
        operator = ">",
        value = "10",
        displayName = "Speed",
        kind = "param",
        holdSeconds = holdSeconds,
    )

    private fun waitAction(
        condition: TriggerDef,
        timeoutSeconds: Int = 30,
        onTimeout: String = WaitConditionAction.ON_TIMEOUT_STOP,
    ) = ActionDef(
        command = WaitConditionAction.KIND,
        displayName = "wait",
        kind = WaitConditionAction.KIND,
        payload = WaitConditionSpec(condition, timeoutSeconds, onTimeout).toJson(),
    )

    private fun btCondition(mac: String = "AA:BB:CC:DD:EE:FF", displayName: String = mac) = TriggerDef(
        param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE,
        chineseName = "",
        operator = "==",
        value = mac,
        displayName = displayName,
        kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
    )

    private fun placeCondition(placeId: Long? = 11L, placeName: String = "Дача") = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = "",
        displayName = "Въезд в «$placeName»",
        kind = "place_enter",
        placeId = placeId,
        placeName = placeName,
    )

    private fun internetCondition(value: String = "1") = TriggerDef(
        param = "",
        chineseName = "",
        operator = "==",
        value = value,
        displayName = "internet",
        kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
    )

    @Test
    fun `RuleShare exports v3 for wait_condition and strips BT MAC and placeId inside wait payload`() {
        assertTrue(WaitConditionAction.KIND in RuleShare.KNOWN_ACTION_KINDS)

        // Sub-case A: BT MAC and MAC-in-displayName redaction inside wait_condition.
        val btRule = SharedRule.fromEntity(
            RuleEntity(
                name = "wait-bt-share",
                triggers = TriggerDef.listToJson(listOf(speedTrigger())),
                actions = ActionDef.listToJson(
                    listOf(
                        waitAction(btCondition(mac = "AA:BB:CC:DD:EE:FF", displayName = "Car AA:BB:CC:DD:EE:FF")),
                        ActionDef("车窗关闭", "Close"),
                    ),
                ),
            ),
        )
        val btExport = RuleShare.exportJson(btRule, "5.2.0")
        assertEquals(RuleShare.VERSION, JSONObject(btExport).getInt("version"))
        assertFalse(btExport.contains("AA:BB:CC:DD:EE:FF", ignoreCase = true))

        val btParsed = (RuleShare.parse(btExport, "Звонок") as RuleParseResult.Ok).rule
        assertEquals(listOf(0), btParsed.unresolvedWaitBtIndexes())
        assertTrue(btParsed.hasUnresolved())
        assertFalse(RuleShare.toEntity(btParsed, btParsed.name, enableNow = true).enabled)

        // Sub-case B: placeId stripped on export, tracked as unresolved, and resolved by resolvePlaces.
        val placeRule = SharedRule.fromEntity(
            RuleEntity(
                name = "wait-place-share",
                triggers = TriggerDef.listToJson(listOf(speedTrigger())),
                actions = ActionDef.listToJson(
                    listOf(
                        waitAction(placeCondition(placeId = 11L, placeName = "Дача")),
                        ActionDef("车窗关闭", "Close"),
                    ),
                ),
            ),
        )
        val placeExport = RuleShare.exportJson(placeRule, "5.2.0")
        assertEquals(RuleShare.VERSION, JSONObject(placeExport).getInt("version"))

        val placeParsed = (RuleShare.parse(placeExport, "Звонок") as RuleParseResult.Ok).rule
        val parsedWaitSpec = WaitConditionSpec.fromJson(placeParsed.actions[0].payload)
        assertNotNull(parsedWaitSpec)
        assertNull(parsedWaitSpec!!.condition.placeId)
        assertEquals("Дача", parsedWaitSpec.condition.placeName)
        assertEquals(listOf(0), placeParsed.unresolvedWaitPlaceIndexes())
        assertTrue(placeParsed.hasUnresolved())
        assertFalse(RuleShare.toEntity(placeParsed, placeParsed.name, enableNow = true).enabled)

        val resolved = RuleShare.resolvePlaces(
            placeParsed,
            listOf(PlaceEntity(id = 42L, name = "дача", lat = 54.0, lon = 27.0)),
            "Въезд в",
            "Выезд из",
        )
        val resolvedSpec = WaitConditionSpec.fromJson(resolved.actions[0].payload)
        assertEquals(42L, resolvedSpec!!.condition.placeId)
        assertEquals(emptyList<Int>(), resolved.unresolvedWaitPlaceIndexes())
        assertFalse(resolved.hasUnresolved())
    }

    @Test
    fun `RuleShare exports v3 when param trigger has holdSeconds gt 0 and round-trips holdSeconds`() {
        val rule = SharedRule.fromEntity(
            RuleEntity(
                name = "hold-share",
                triggers = TriggerDef.listToJson(listOf(speedTrigger(holdSeconds = 15))),
                actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
            ),
        )
        val exported = RuleShare.exportJson(rule, "5.2.0")
        assertEquals(RuleShare.VERSION, JSONObject(exported).getInt("version"))

        val parsed = (RuleShare.parse(exported, "Звонок") as RuleParseResult.Ok).rule
        assertEquals(15, parsed.triggers.single().holdSeconds)
    }

    @Test
    fun `RuleDraftValidator validates wait_condition payload, timeout range 5 to 300 and trigger holdSeconds`() {
        assertNull(RuleDraftValidator.validateActions(listOf(waitAction(internetCondition("1"), timeoutSeconds = 5))))
        assertNull(RuleDraftValidator.validateActions(listOf(waitAction(internetCondition("1"), timeoutSeconds = 300))))

        assertNotNull(RuleDraftValidator.validateActions(listOf(waitAction(internetCondition("1"), timeoutSeconds = 4))))
        assertNotNull(RuleDraftValidator.validateActions(listOf(waitAction(internetCondition("1"), timeoutSeconds = 301))))
        assertNotNull(RuleDraftValidator.validateActions(listOf(waitAction(internetCondition("1"), onTimeout = "boom"))))
        assertNotNull(
            RuleDraftValidator.validateActions(
                listOf(ActionDef(WaitConditionAction.KIND, "wait", WaitConditionAction.KIND, "{bad-json")),
            ),
        )
        val eventCond = TriggerDef("button_press", "", "==", "1", "Btn", kind = "button_press")
        assertNotNull(RuleDraftValidator.validateActions(listOf(waitAction(eventCond, timeoutSeconds = 30))))
        val exactSchedule = TriggerDef("", "", "==", ScheduleSpec(480, 480, emptySet()).toJson(), "08:00", kind = "time_range")
        assertNotNull(RuleDraftValidator.validateActions(listOf(waitAction(exactSchedule, timeoutSeconds = 30))))

        // Trigger holdSeconds bounds.
        assertNull(RuleDraftValidator.validateTriggers(listOf(speedTrigger(holdSeconds = 0)), -1L, emptyList()))
        assertNull(RuleDraftValidator.validateTriggers(listOf(speedTrigger(holdSeconds = 10)), -1L, emptyList()))
        assertNull(RuleDraftValidator.validateTriggers(listOf(speedTrigger(holdSeconds = HoldPresets.MAX_SECONDS)), -1L, emptyList()))
        assertNotNull(RuleDraftValidator.validateTriggers(listOf(speedTrigger(holdSeconds = -1)), -1L, emptyList()))
        assertNotNull(
            RuleDraftValidator.validateTriggers(listOf(speedTrigger(holdSeconds = HoldPresets.MAX_SECONDS + 1)), -1L, emptyList()),
        )
    }

    @Test
    fun `RuleDao countRulesUsingPlace counts placeId referenced inside wait_condition action`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.ruleDao()
            dao.insert(
                RuleEntity(
                    name = "wait-place-7",
                    triggers = TriggerDef.listToJson(listOf(speedTrigger())),
                    actions = ActionDef.listToJson(listOf(waitAction(placeCondition(placeId = 7L, placeName = "Home")))),
                ),
            )
            dao.insert(
                RuleEntity(
                    name = "wait-place-17",
                    triggers = TriggerDef.listToJson(listOf(speedTrigger())),
                    actions = ActionDef.listToJson(listOf(waitAction(placeCondition(placeId = 17L, placeName = "Office")))),
                ),
            )
            dao.insert(
                RuleEntity(
                    name = "no-place",
                    triggers = TriggerDef.listToJson(listOf(speedTrigger())),
                    actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
                ),
            )

            assertEquals(1, dao.countRulesUsingPlace(7L))
            assertEquals(1, dao.countRulesUsingPlace(17L))
            assertEquals(0, dao.countRulesUsingPlace(99L))
        } finally {
            db.close()
        }
    }
}
