package com.bydmate.app.data.automation

import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef

/** What one constraint, or all of them together, says right now. */
enum class ConstraintEval {
    PASS,
    FAIL,

    /** The car, the GPS or the network has not answered yet, so the constraint cannot be judged. */
    SENSOR_MISSING,
}

/** [failedConstraint]: the first one to blame when [eval] is not [ConstraintEval.PASS]. */
data class ConstraintsOutcome(val eval: ConstraintEval, val failedConstraint: TriggerDef? = null)

/**
 * The «Только если» layer of a rule (#551): states checked at the moment the rule is started. They
 * never start it themselves, so events cannot be constraints.
 */
object RuleConstraints {
    const val MAX_CONSTRAINTS = 5

    /** States only. `internet_connected` exists here alone: as a trigger it is `network_available`. */
    val ALLOWED_CONSTRAINT_KINDS = setOf(
        "param", AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
        AutomationEngine.TRIGGER_KIND_BT_CONNECTED, AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED,
        "place_enter", "place_exit", "time_of_day", "time_range",
    )

    /**
     * [constraints] joined by [logic], each judged by [judge]. A missing reading decides only when
     * the ones that did answer do not: under AND a failed one still fails, under OR a passed one
     * still passes.
     */
    fun evaluate(
        constraints: List<TriggerDef>,
        logic: String,
        judge: (TriggerDef) -> ConstraintEval,
    ): ConstraintsOutcome {
        if (constraints.isEmpty()) return ConstraintsOutcome(ConstraintEval.PASS)
        val judged = constraints.map { it to judge(it) }
        val order = if (logic == "OR") {
            listOf(ConstraintEval.PASS, ConstraintEval.SENSOR_MISSING, ConstraintEval.FAIL)
        } else {
            listOf(ConstraintEval.FAIL, ConstraintEval.SENSOR_MISSING, ConstraintEval.PASS)
        }
        val eval = order.first { wanted -> judged.any { it.second == wanted } }
        val toBlame = if (eval == ConstraintEval.PASS) null else judged.first { it.second == eval }.first
        return ConstraintsOutcome(eval, toBlame)
    }

    /** Whether [rule] has anything stored as its constraints, readable or not; a blank string is unreadable. */
    fun hasRawConstraints(rule: RuleEntity): Boolean = rule.constraints.trim() != "[]"

    /** Whether the constraints stored in [rule] cannot be read: nothing may take them for «none». */
    fun areUnreadable(rule: RuleEntity): Boolean =
        hasRawConstraints(rule) && TriggerDef.parseListOrNull(rule.constraints) == null

    /** `internet_connected`: value "0" wants the car offline. While a probe runs, neither answer is known yet. */
    fun internet(constraint: TriggerDef, monitor: NetworkAvailableMonitor): ConstraintEval {
        val wantOnline = (constraint.value != "0") xor (constraint.operator == "!=")
        val online = monitor.isOnline
        return when {
            !online && monitor.probePending -> ConstraintEval.SENSOR_MISSING
            online == wantOnline -> ConstraintEval.PASS
            else -> ConstraintEval.FAIL
        }
    }

    /** An exact minute («в 08:00») is a moment, not a state; so is a schedule that cannot be read. */
    internal fun isExactSchedule(constraint: TriggerDef): Boolean =
        constraint.kind == "time_range" && ScheduleSpec.fromJson(constraint.value)?.isExact != false
}
