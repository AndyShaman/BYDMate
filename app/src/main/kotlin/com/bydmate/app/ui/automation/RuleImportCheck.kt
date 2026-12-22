@file:Suppress("MatchingDeclarationName") // the import checks of a shared rule, not a file for one type

package com.bydmate.app.ui.automation

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.automation.RuleDraftValidator
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.SharedRule
import com.bydmate.app.data.automation.TimeOfDay
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.mapWaitCondition
import com.bydmate.app.data.automation.waitCondition
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.vehicle.CommandTranslator

/** Why an imported rule cannot be added: the engine would never fire it or the editor could not re-save it. */
internal sealed interface ImportProblem {
    data class Condition(val index: Int) : ImportProblem   // 1-based, constraints counted after the triggers
    data class Action(val index: Int) : ImportProblem      // 1-based
    data object TooManyActions : ImportProblem
}

// The widget offers buttons 1..4, the same range the editor's button picker shows. The engine
// matches the pressed button by its text, so "01" or "+1" would never fire.
private val WIDGET_BUTTONS = (1..4).map { it.toString() }

/** Stand-in device for validating an imported Bluetooth condition whose address was removed on export. */
private const val VALIDATION_BT = "00:00:00:00:00:00"

/** Stand-in place for validating an imported place condition that points at no local place yet. */
private const val VALIDATION_PLACE_ID = 1L

/**
 * The editor's checks on a rule read from a share file: the action limit, then each condition,
 * each constraint and each action; the first problem wins. Rules built in the menus always pass.
 */
internal fun importProblem(rule: SharedRule): ImportProblem? {
    if (rule.actions.size > MAX_RULE_ACTIONS) return ImportProblem.TooManyActions
    rule.triggers.forEachIndexed { i, t -> if (!triggerOk(t)) return ImportProblem.Condition(i + 1) }
    rule.constraints.forEachIndexed { i, c ->
        if (i >= RuleConstraints.MAX_CONSTRAINTS || !constraintOk(c)) return ImportProblem.Condition(rule.triggers.size + i + 1)
    }
    rule.actions.forEachIndexed { i, a -> if (!actionOk(a)) return ImportProblem.Action(i + 1) }
    return null
}

/**
 * The editor's own validation of the constraints, run on «Добавить». A constraint whose Bluetooth
 * device or place did not travel with the file has none by design: the rest is validated around it.
 */
internal fun constraintDraftProblem(rule: SharedRule): ImportProblem? {
    val noDevice = rule.unresolvedConstraintBtIndexes().toSet()
    val noPlace = rule.unresolvedConstraintPlaceIndexes().toSet()
    val forValidation = rule.constraints.mapIndexed { i, c -> withStandIn(c, i in noDevice, i in noPlace) }
    if (RuleDraftValidator.validateConstraints(forValidation) == null) return null
    val index = forValidation.indexOfFirst { RuleDraftValidator.validateConstraints(listOf(it)) != null }
    return ImportProblem.Condition(rule.triggers.size + index + 1)
}

/** The triggers of [rule] for the editor's validation: one whose Bluetooth device was removed on export gets a stand-in. */
internal fun triggersForValidation(rule: SharedRule): List<TriggerDef> {
    val noDevice = rule.unresolvedTriggerBtIndexes().toSet()
    return rule.triggers.mapIndexed { i, t -> withStandIn(t, i in noDevice, noPlace = false) }
}

/** The actions of [rule] for the editor's validation: a wait whose Bluetooth device or place did not travel gets a stand-in. */
internal fun actionsForValidation(rule: SharedRule): List<ActionDef> {
    val noDevice = rule.unresolvedWaitBtIndexes().toSet()
    val noPlace = rule.unresolvedWaitPlaceIndexes().toSet()
    return rule.actions.mapIndexed { i, a -> a.mapWaitCondition { withStandIn(it, i in noDevice, i in noPlace) } }
}

private fun withStandIn(condition: TriggerDef, noDevice: Boolean, noPlace: Boolean): TriggerDef = when {
    noDevice -> condition.copy(value = VALIDATION_BT)
    noPlace -> condition.copy(placeId = VALIDATION_PLACE_ID)
    else -> condition
}

internal fun ImportProblem.text(lc: Context): String = when (this) {
    is ImportProblem.Condition -> lc.getString(R.string.automation_import_bad_condition, index)
    is ImportProblem.Action -> lc.getString(R.string.automation_import_bad_action, index)
    ImportProblem.TooManyActions -> lc.getString(R.string.automation_import_too_many_actions, MAX_RULE_ACTIONS)
}

private fun triggerOk(t: TriggerDef): Boolean = when (t.kind) {
    "param" -> {
        val option = TRIGGER_PARAMS.firstOrNull { it.param == t.param }
        when {
            option == null -> false
            option.enumValues != null ->
                t.operator in operatorsFor(option) && option.enumValues.any { it.first == t.value }
            else -> t.operator in OPERATORS
        }
    }
    "time_range" -> ScheduleSpec.fromJson(t.value) != null
    // The engine compares the upper-cased value with the phase name.
    "time_of_day" -> TimeOfDay.entries.any { it.name == t.value.uppercase() }
    "button_press" -> t.value in WIDGET_BUTTONS
    else -> true
}

private fun constraintOk(c: TriggerDef): Boolean = when (c.kind) {
    AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED -> c.value == "0" || c.value == "1"
    "time_range" -> !RuleConstraints.isExactSchedule(c)
    else -> c.kind in RuleConstraints.ALLOWED_CONSTRAINT_KINDS && triggerOk(c)
}

private fun actionOk(a: ActionDef): Boolean = when (a.kind) {
    // The write path's own test, not the menu list: a legacy command the car still accepts imports.
    // runCatching: a level number too big for an Int («设置温度2147483648») throws in the translator.
    "param" -> runCatching {
        CommandTranslator.resolveRearSeatHeat(a.command) != null ||
            CommandTranslator.resolveSeat(a.command) != null ||
            CommandTranslator.resolve(a.command).isNotEmpty()
    }.getOrDefault(false)
    "delay" -> a.payload?.toLongOrNull()?.let { it in 0..ActionDispatcher.MAX_DELAY_MS } == true
    WaitConditionAction.KIND -> a.waitCondition()?.let(::constraintOk) == true
    else -> true
}
