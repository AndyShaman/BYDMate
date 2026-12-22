package com.bydmate.app.data.automation

import com.bydmate.app.data.local.entity.ActionDef
import org.json.JSONArray

/** What «Ждать условие» and «держится N с» (#551) add to the share file of [RuleShare]. */
internal object RuleShareWait {

    /** An older build knows neither, so it must refuse the rule. */
    fun isUsedIn(rule: SharedRule): Boolean =
        rule.actions.any { it.kind == WaitConditionAction.KIND } || rule.triggers.any { it.holdSeconds > 0 }

    /**
     * The condition of a wait loses the same as a constraint; a payload nobody can read is not
     * shared at all. Every other action stays as it is.
     */
    fun strip(action: ActionDef): ActionDef = if (action.kind != WaitConditionAction.KIND) action else action.copy(
        displayName = BtMacRedaction.redactAll(action.displayName),
        payload = WaitConditionSpec.fromJson(action.payload)
            ?.let { it.copy(condition = stripTrigger(it.condition).copy(holdSeconds = 0)).toJson() },
    )

    /** Why the wait [action] of a file cannot be taken; null for one this build runs. */
    fun problem(action: ActionDef): RuleParseResult? {
        if (action.kind != WaitConditionAction.KIND) return null
        val raw = WaitConditionSpec.parseRaw(action.payload) ?: return RuleParseResult.Invalid
        return constraintProblem(raw.condition)
            ?: if (WaitConditionSpec.fromJson(action.payload) == null) RuleParseResult.Invalid else null
    }

    /** Whether a trigger holds for an impossible time, or is not a parameter: read as written, before the entity clamps it. */
    fun hasBadHold(triggers: JSONArray): Boolean = (0 until triggers.length()).any {
        val trigger = triggers.getJSONObject(it)
        trigger.has("holdSeconds") && isBadHold(strictJsonInt(trigger, "holdSeconds"), trigger.optString("kind", "param"))
    }

    private fun isBadHold(hold: Int?, kind: String): Boolean =
        hold == null || hold !in 0..HoldPresets.MAX_SECONDS || (hold > 0 && kind != "param")
}
