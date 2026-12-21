package com.bydmate.app.data.automation

import com.bydmate.app.data.local.entity.TriggerDef
import java.util.concurrent.ConcurrentHashMap

/**
 * Edge detection of the rules: a rule fires when its condition turns true, not while it stays so.
 * Remembers per rule what its triggers answered at the last check. The triggers' hash detects an
 * edit, so a saved edit starts over instead of being compared with the answers of the old rule,
 * which fired rules right at save time (#51).
 */
internal class TriggerEdgeTracker {

    /**
     * One check of a rule. [readings] are the raw answers (null: nothing to answer from yet),
     * [perTrigger] the answers used on this check, [matched] their AND / OR.
     */
    data class Check(
        val logic: String,
        val readings: List<Boolean?>,
        val perTrigger: List<Boolean>,
        val matched: Boolean,
        val matchedViaEvent: Boolean,
        val firstPointOnly: Boolean,
    )

    /** [seededFirstCheck]: the condition was already true when first seen, so it is remembered only. */
    data class Edge(val shouldFire: Boolean, val seededFirstCheck: Boolean = false)

    private class RuleState(val triggersHash: Int) {
        /** The last check; null until the first one. */
        var previous: Check? = null
        val lastValidParamMatched = mutableMapOf<Int, Boolean>()
        /** Triggers that have had a reading at least once. */
        val answered = mutableSetOf<Int>()
    }

    private val states = ConcurrentHashMap<Long, RuleState>()

    /** Forgets every rule not in [activeIds]. */
    fun retain(activeIds: Set<Long>) {
        states.keys.retainAll(activeIds)
    }

    /**
     * [readings] with the gaps closed. A `param` sensor that drops to null for a poll keeps its last
     * answer: taken as false, the return of the same value would look like a new edge. With no
     * answer to keep, a gap is false.
     */
    fun closeGaps(ruleId: Long, triggersHash: Int, triggers: List<TriggerDef>, readings: List<Boolean?>): List<Boolean> {
        val lastValid = stateOf(ruleId, triggersHash).lastValidParamMatched
        return readings.mapIndexed { i, reading ->
            when {
                triggers[i].kind != "param" -> reading ?: false
                reading == null -> lastValid[i] ?: false
                else -> reading.also { lastValid[i] = it }
            }
        }
    }

    /** Whether [check] fires the rule. The check is remembered whatever the answer. */
    fun onCheck(ruleId: Long, triggersHash: Int, check: Check): Edge {
        val state = stateOf(ruleId, triggersHash)
        val previous = state.previous
        val edge = when {
            check.matchedViaEvent -> Edge(check.matched)
            check.firstPointOnly -> Edge(false)
            previous == null -> Edge(false, seededFirstCheck = check.matched)
            else -> Edge(rises(previous, check, state.answered))
        }
        state.previous = check
        check.readings.forEachIndexed { i, reading -> if (reading != null) state.answered += i }
        return edge
    }

    /**
     * The whole condition turned true, or, under OR, any one trigger did while another kept the
     * condition true. The first reading a trigger ever gives is not such a turn: the sensor woke
     * up, nothing happened to the car.
     */
    private fun rises(previous: Check, now: Check, answered: Set<Int>): Boolean {
        if (!previous.matched && now.matched) return true
        return now.logic == "OR" &&
            now.perTrigger.indices.any { it in answered && !previous.perTrigger[it] && now.perTrigger[it] }
    }

    private fun stateOf(ruleId: Long, triggersHash: Int): RuleState =
        states[ruleId]?.takeIf { it.triggersHash == triggersHash } ?: RuleState(triggersHash).also { states[ruleId] = it }
}
