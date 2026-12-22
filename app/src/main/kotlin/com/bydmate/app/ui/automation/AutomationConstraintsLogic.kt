package com.bydmate.app.ui.automation

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.ConstraintValidationError
import com.bydmate.app.data.automation.OneShotTrigger
import com.bydmate.app.data.automation.PowerOffWiperRule
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.automation.RuleShare
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.util.appLocalizedContext

/**
 * Events with no duration at all. service_start and once_at stay true for a while and wait for the
 * rest of «Когда», so moving a state out of there would change when the rule runs.
 */
private val INSTANT_EVENT_KINDS = setOf(
    "button_press",
    AutomationEngine.TRIGGER_KIND_STEERING_KEY,
    "voice",
    "network_available",
    PowerOffWiperRule.KIND,
)

private val AND_ONLY_KINDS = setOf(OneShotTrigger.KIND, PowerOffWiperRule.KIND)

private fun isStateEligible(trigger: TriggerDef): Boolean =
    trigger.kind in RuleConstraints.ALLOWED_CONSTRAINT_KINDS && !RuleConstraints.isExactSchedule(trigger) &&
        trigger.holdSeconds == 0

/**
 * Returns indexes of state triggers that belong in «Только если» when combined with an instant
 * event under AND. Returns empty under OR or when no state trigger is eligible.
 */
internal fun movableTriggerIndexes(triggers: List<TriggerDef>, triggerLogic: String): List<Int> {
    if (triggerLogic != "AND" || triggers.size < 2) return emptyList()
    if (triggers.none { it.kind in INSTANT_EVENT_KINDS }) return emptyList()
    return triggers.indices.filter { isStateEligible(triggers[it]) }
}

/**
 * [trigger] as a constraint: «Только если» looks at the moment itself, so there is nothing to hold,
 * and a place is named as being there, not as entering it.
 */
internal fun triggerAsConstraint(trigger: TriggerDef, lc: Context): TriggerDef {
    val moment = trigger.copy(holdSeconds = 0)
    if (trigger.kind !in RuleShare.PLACE_KINDS) return moment
    val inside = trigger.kind == "place_enter"
    val prefix = lc.getString(if (inside) R.string.auto_ui_constraint_place_in else R.string.auto_ui_constraint_place_out)
    return moment.copy(displayName = "$prefix «${trigger.placeName ?: "?"}»")
}

/** Without the constraint at [index]; one that is left alone joins nothing, so the logic goes back to AND. */
internal fun EditingRule.removeConstraintAt(index: Int): EditingRule {
    if (index !in constraints.indices) return this
    val remaining = constraints.toMutableList().apply { removeAt(index) }
    return copy(
        constraints = remaining,
        constraintLogic = if (remaining.size <= 1) "AND" else constraintLogic,
    )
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

/** The 1-based row of the first constraint [isAtFault] points at. */
private fun List<TriggerDef>.rowOf(isAtFault: (TriggerDef) -> Boolean): Int =
    indexOfFirst(isAtFault).coerceAtLeast(0) + 1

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
    is ConstraintValidationError.ValueNotNumber -> ctx.getString(
        R.string.auto_ui_miss_constraint_number,
        constraints.rowOf { it.kind == "param" && it.param == err.param },
    )
    ConstraintValidationError.BluetoothDeviceMissing -> ctx.getString(
        R.string.auto_ui_miss_constraint_bt_device,
        constraints.rowOf {
            (it.kind == AutomationEngine.TRIGGER_KIND_BT_CONNECTED ||
                it.kind == AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED) && it.value.isBlank()
        },
    )
    ConstraintValidationError.PlaceMissing -> ctx.getString(
        R.string.auto_ui_miss_constraint_place,
        constraints.rowOf { it.kind in RuleShare.PLACE_KINDS && it.placeId == null },
    )
    ConstraintValidationError.ScheduleExactNotAllowed -> ctx.getString(
        R.string.auto_ui_miss_constraint_exact_schedule,
        constraints.rowOf(RuleConstraints::isExactSchedule),
    )
}
