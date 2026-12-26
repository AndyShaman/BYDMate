package com.bydmate.app.ui.automation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.SharedRule
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.util.appLocalizedContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RuleTextAndImportConstraintsTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val zone = ZoneOffset.UTC
    private val now = LocalDateTime.of(2026, 9, 27, 10, 0).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        LocalePreferences(ctx).setLanguage("ru")
    }

    private fun param(name: String, op: String, value: String) =
        TriggerDef(param = name, chineseName = "", operator = op, value = value, displayName = name, kind = "param")

    private fun internet(value: String) = TriggerDef(
        param = "InternetConnected",
        chineseName = "",
        operator = "==",
        value = value,
        displayName = "",
        kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
    )

    private fun baseRule(constraints: List<TriggerDef>, constraintLogic: String = "AND") = RuleEntity(
        name = "Test",
        triggerLogic = "AND",
        triggers = TriggerDef.listToJson(listOf(newButtonPressTrigger(1))),
        actions = ActionDef.listToJson(listOf(ActionDef("车窗关闭", "Close"))),
        constraintLogic = constraintLogic,
        constraints = TriggerDef.listToJson(constraints),
    )

    @Test
    fun `rulePhrase renders constraints phrase in Russian and English and keeps empty constraints unchanged`() {
        val constraints = listOf(param("ExtTemp", "<", "10"), param("Gear", "==", "1"))

        val ruAnd = rulePhrase(baseRule(constraints, "AND"), ctx, now)
        val ruOr = rulePhrase(baseRule(constraints, "OR"), ctx, now)
        assertTrue(ruAnd.constraints.isNotBlank())
        assertTrue(ruAnd.constraints, ruAnd.constraints.contains("только если", ignoreCase = true))
        assertTrue(ruAnd.constraints, ruAnd.constraints.contains(" и "))
        assertTrue(ruOr.constraints, ruOr.constraints.contains("только если", ignoreCase = true))
        assertTrue(ruOr.constraints, ruOr.constraints.contains(" или "))
        val ruText = ruAnd.text(ctx)
        assertTrue(ruText, ruText.contains(ruAnd.conditions))
        assertTrue(ruText, ruText.contains(ruAnd.constraints))
        assertTrue(ruText, ruText.contains(ruAnd.actions))

        LocalePreferences(ctx).setLanguage("en")
        val enAnd = rulePhrase(baseRule(constraints, "AND"), ctx, now)
        val enOr = rulePhrase(baseRule(constraints, "OR"), ctx, now)
        assertTrue(enAnd.constraints.isNotBlank())
        assertTrue(enAnd.constraints, enAnd.constraints.contains("only if", ignoreCase = true))
        assertTrue(enAnd.constraints, enAnd.constraints.contains(" and "))
        assertTrue(enOr.constraints, enOr.constraints.contains("only if", ignoreCase = true))
        assertTrue(enOr.constraints, enOr.constraints.contains(" or "))
        val enText = enAnd.text(ctx)
        assertTrue(enText, enText.contains(enAnd.conditions))
        assertTrue(enText, enText.contains(enAnd.constraints))
        assertTrue(enText, enText.contains(enAnd.actions))

        // Empty constraints preserve legacy format unchanged.
        val empty = rulePhrase(baseRule(emptyList()), ctx, now)
        val legacy = rulePhrase(
            listOf(newButtonPressTrigger(1)),
            "AND",
            listOf(ActionDef("车窗关闭", "Close")),
            ctx,
            now,
        )
        assertEquals("", empty.constraints)
        assertEquals(legacy.text(ctx), empty.text(ctx))
    }

    @Test
    fun `rulePhrase renders state wording for internet_connected, place and BT inside constraints`() {
        val online = rulePhrase(baseRule(listOf(internet("1"))), ctx, now).constraints
        val offline = rulePhrase(baseRule(listOf(internet("0"))), ctx, now).constraints
        assertTrue(online.isNotBlank())
        assertTrue(offline.isNotBlank())
        assertNotEquals(online, offline)

        val placeEnter = rulePhrase(
            baseRule(listOf(TriggerDef("Place", "", "==", "enter", "", kind = "place_enter", placeId = 1L, placeName = "Дача"))),
            ctx,
            now,
        ).constraints
        val placeExit = rulePhrase(
            baseRule(listOf(TriggerDef("Place", "", "==", "exit", "", kind = "place_exit", placeId = 1L, placeName = "Дача"))),
            ctx,
            now,
        ).constraints
        assertTrue(placeEnter, placeEnter.contains("Дача"))
        assertTrue(placeExit, placeExit.contains("Дача"))
        assertNotEquals(placeEnter, placeExit)

        val btOn = rulePhrase(
            baseRule(
                listOf(
                    TriggerDef(
                        "Bluetooth", "", "==", "AA:BB", "Pixel",
                        kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
                    ),
                ),
            ),
            ctx,
            now,
        ).constraints
        val btOff = rulePhrase(
            baseRule(
                listOf(
                    TriggerDef(
                        "Bluetooth", "", "==", "AA:BB", "Pixel",
                        kind = AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED,
                    ),
                ),
            ),
            ctx,
            now,
        ).constraints
        assertTrue(btOn, btOn.contains("Pixel"))
        assertTrue(btOff, btOff.contains("Pixel"))
        assertNotEquals(btOn, btOff)
    }

    @Test
    fun `missingParts flags incomplete param, missing BT device and exact schedule inside constraints`() {
        val lc = ctx.appLocalizedContext()
        val base = EditingRule(
            name = "Constrained",
            triggers = listOf(newButtonPressTrigger(1)),
            actions = listOf(ActionDef("车窗关闭", "Close")),
        )

        val missingParam = missingParts(base.copy(constraints = listOf(newParamTrigger())), ctx)
        assertTrue(missingParam.any { it is Missing.Param })

        val missingValue = missingParts(base.copy(constraints = listOf(param("Gear", "==", ""))), ctx)
        assertTrue(missingValue.any { it is Missing.Value })

        val missingOperator = missingParts(base.copy(constraints = listOf(param("Gear", ">", "1"))), ctx)
        assertTrue(missingOperator.any { it is Missing.Operator })

        val missingNumber = missingParts(base.copy(constraints = listOf(param("ExtTemp", "<", "abc"))), ctx)
        assertTrue(missingNumber.any { it is Missing.Number })

        val missingBt = missingParts(
            base.copy(
                constraints = listOf(
                    TriggerDef("Bluetooth", "", "==", "", "", kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED),
                ),
            ),
            ctx,
        )
        assertTrue(missingBt.any { it is Missing.BluetoothDevice })

        val exactSchedule = TriggerDef(
            "Schedule", "", "==", ScheduleSpec(480, 480, emptySet()).toJson(), "", kind = "time_range",
        )
        val missingExact = missingParts(base.copy(constraints = listOf(exactSchedule)), ctx)
        assertTrue(missingExact.isNotEmpty())
        assertTrue(missingExact.first().text(lc).isNotBlank())

        val valid = base.copy(
            constraints = listOf(
                param("ExtTemp", "<", "0"),
                internet("1"),
                TriggerDef("Schedule", "", "==", ScheduleSpec(480, 600, emptySet()).toJson(), "", kind = "time_range"),
            ),
        )
        assertEquals(emptyList<Missing>(), missingParts(valid, ctx))
    }

    @Test
    fun `RuleImportSummary preview populates constraints and constraintLogic including internet_connected`() {
        val rule = SharedRule(
            name = "Import constraints",
            triggerLogic = "AND",
            triggers = listOf(newButtonPressTrigger(1)),
            actions = listOf(ActionDef("车窗关闭", "Close")),
            cooldownSeconds = 60,
            requirePark = false,
            confirmBeforeExecute = false,
            fireOncePerTrip = false,
            playSound = false,
            constraintLogic = "OR",
            constraints = listOf(param("ExtTemp", "<", "0"), internet("1"), internet("0")),
        )

        val previewOr = RuleImportSummary.preview(rule, ctx) { false }
        val previewAnd = RuleImportSummary.preview(rule.copy(constraintLogic = "AND"), ctx) { false }
        assertTrue(previewOr.constraintLogic.isNotBlank())
        assertTrue(previewAnd.constraintLogic.isNotBlank())
        assertNotEquals(previewOr.constraintLogic, previewAnd.constraintLogic)
        assertEquals(3, previewOr.constraints.size)
        assertTrue(previewOr.constraints[0], previewOr.constraints[0].contains("0"))
        assertTrue(previewOr.constraints[1].isNotBlank())
        assertTrue(previewOr.constraints[2].isNotBlank())
        assertNotEquals(previewOr.constraints[1], previewOr.constraints[2])

        val previewEmpty = RuleImportSummary.preview(rule.copy(constraints = emptyList()), ctx) { false }
        assertEquals("", previewEmpty.constraintLogic)
        assertEquals(emptyList<String>(), previewEmpty.constraints)
    }
}
