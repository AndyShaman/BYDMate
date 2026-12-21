package com.bydmate.app.ui.automation

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.ConstraintValidationError
import com.bydmate.app.data.automation.OneShotTrigger
import com.bydmate.app.data.automation.PowerOffWiperRule
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.util.appLocalizedContext

private val INSTANT_EVENT_KINDS = setOf(
    "button_press",
    AutomationEngine.TRIGGER_KIND_STEERING_KEY,
    "voice",
    "service_start",
    "network_available",
    OneShotTrigger.KIND,
    PowerOffWiperRule.KIND,
)

private val BT_OR_PLACE_KINDS = setOf(
    AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
    AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED,
    "place_enter",
    "place_exit",
)

private val AND_ONLY_KINDS = setOf(OneShotTrigger.KIND, PowerOffWiperRule.KIND)

private fun isStateEligible(trigger: TriggerDef): Boolean =
    trigger.kind in RuleConstraints.ALLOWED_CONSTRAINT_KINDS && !RuleConstraints.isExactSchedule(trigger)

/**
 * Returns indexes of state triggers that belong in «Только если» when combined with an event,
 * Bluetooth or place trigger under AND. Returns empty under OR or when no state trigger is eligible.
 */
internal fun movableTriggerIndexes(triggers: List<TriggerDef>, triggerLogic: String): List<Int> {
    if (triggerLogic != "AND" || triggers.size < 2) return emptyList()
    return when {
        triggers.any { it.kind in INSTANT_EVENT_KINDS } ->
            triggers.indices.filter { i ->
                triggers[i].kind !in INSTANT_EVENT_KINDS && isStateEligible(triggers[i])
            }
        triggers.any { it.kind in BT_OR_PLACE_KINDS } && triggers.any { it.kind == "param" } ->
            triggers.indices.filter { i -> triggers[i].kind == "param" }
        else -> emptyList()
    }
}

/**
 * True when state triggers under AND can be safely moved into the «Только если» block without
 * changing rule semantics (refuses moving into an existing OR constraints group).
 */
internal fun canMoveTriggersToConstraints(editing: EditingRule): Boolean {
    if (editing.constraints.isNotEmpty() && editing.constraintLogic == "OR") return false
    val movable = movableTriggerIndexes(editing.triggers, editing.triggerLogic)
    return movable.isNotEmpty() && editing.constraints.size + movable.size <= RuleConstraints.MAX_CONSTRAINTS
}

/**
 * Computes trigger logic when [added] is appended to [editing]. New rules default to OR on their
 * second trigger (since AND filters live in «Только если»), while one-shot/power-off rules stay AND.
 */
internal fun defaultTriggerLogicOnAdd(editing: EditingRule, added: TriggerDef): String = when {
    added.kind in AND_ONLY_KINDS || editing.triggers.any { it.kind in AND_ONLY_KINDS } -> "AND"
    editing.isNew && editing.triggers.size == 1 -> "OR"
    else -> editing.triggerLogic
}

/** Builds an «Интернет сейчас» state constraint defaulting to online ("1"). */
internal fun newInternetConstraint(context: Context): TriggerDef = TriggerDef(
    param = "",
    chineseName = "",
    operator = "==",
    value = "1",
    displayName = context.appLocalizedContext().getString(R.string.auto_ui_constraint_type_internet),
    kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
)

/** Maps a [ConstraintValidationError] from [com.bydmate.app.data.automation.RuleDraftValidator] to localized text. */
internal fun constraintErrorText(
    err: ConstraintValidationError,
    constraints: List<TriggerDef>,
    ctx: Context,
): String = when (err) {
    ConstraintValidationError.TooMany ->
        ctx.getString(R.string.auto_ui_err_constraints_too_many, RuleConstraints.MAX_CONSTRAINTS)
    is ConstraintValidationError.EventNotAllowed ->
        ctx.getString(R.string.auto_ui_err_constraint_event_not_allowed)
    is ConstraintValidationError.ValueNotNumber -> {
        val idx = constraints.indexOfFirst { it.kind == "param" && it.param == err.param }
        ctx.getString(R.string.auto_ui_miss_constraint_number, if (idx >= 0) idx + 1 else 1)
    }
    ConstraintValidationError.BluetoothDeviceMissing -> {
        val idx = constraints.indexOfFirst {
            (it.kind == AutomationEngine.TRIGGER_KIND_BT_CONNECTED ||
                it.kind == AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED) && it.value.isBlank()
        }
        ctx.getString(R.string.auto_ui_miss_constraint_bt_device, if (idx >= 0) idx + 1 else 1)
    }
    ConstraintValidationError.ScheduleExactNotAllowed -> {
        val idx = constraints.indexOfFirst { RuleConstraints.isExactSchedule(it) }
        ctx.getString(R.string.auto_ui_miss_constraint_exact_schedule, if (idx >= 0) idx + 1 else 1)
    }
}
