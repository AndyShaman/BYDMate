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
     * One check of a rule. [readings] are the raw answers of [triggers] (null: nothing to answer from
     * yet), [perTrigger] the answers used on this check, where null is false, [matched] their AND / OR.
     * [seededIndexes]: the triggers whose answer is only a starting state on this check, not an edge.
     * [restoredIndexes]: the triggers with no reading now whose answer was saved from an earlier one.
     */
    data class Check(
        val logic: String,
        val triggers: List<TriggerDef>,
        val readings: List<Boolean?>,
        val perTrigger: List<Boolean>,
        val matched: Boolean,
        val matchedViaEvent: Boolean,
        val firstPointOnly: Boolean,
        val seededIndexes: Set<Int> = emptySet(),
        val restoredIndexes: Set<Int> = emptySet(),
    )

    /**
     * [seededFirstCheck]: the condition was already true when first seen, at the first check or once
     * a late sensor answered, so it is remembered only.
     */
    data class Edge(val shouldFire: Boolean, val seededFirstCheck: Boolean = false)

    private class RuleState(val triggersHash: Int) {
        /** The last check; null until the first one. */
        var previous: Check? = null
        /** What a new edge is compared with: the last answers, the gaps of `param` sensors closed. */
        var previousEdgePerTrigger: List<Boolean> = emptyList()
        var previousEdgeMatched = false
        /** Triggers that have had a reading at least once. */
        val answered = mutableSetOf<Int>()
        /** Triggers that turned true while the rule did not match, and have not turned false since. */
        val roseWhileUnmatched = mutableSetOf<Int>()

        /** Whether trigger [i] turned true on [check]; its first reading ever is not such a turn. */
        fun rose(check: Check, i: Int): Boolean =
            i !in check.seededIndexes && i in answered &&
                !previousEdgePerTrigger.getOrElse(i) { false } && check.perTrigger[i]

        fun remember(check: Check) {
            if (previous != null && !check.matched) {
                roseWhileUnmatched += check.perTrigger.indices.filter { rose(check, it) }
            }
            // A `param` sensor that drops to null for a poll keeps its last answer here: taken as
            // false, the return of the same value would look like a new edge.
            val edgePerTrigger = check.perTrigger.mapIndexed { i, answer ->
                val gap = check.triggers[i].kind == "param" && check.readings[i] == null
                if (gap) previousEdgePerTrigger.getOrElse(i) { false } else answer
            }
            val gapClosedMatched = if (check.logic == "OR") edgePerTrigger.any { it } else edgePerTrigger.all { it }
            // A gap can keep a match that was there, never make one.
            previousEdgeMatched = check.matched || (previousEdgeMatched && gapClosedMatched)
            previousEdgePerTrigger = edgePerTrigger
            if (check.matched) roseWhileUnmatched.clear() else roseWhileUnmatched.removeAll { !edgePerTrigger[it] }
            previous = check
            check.readings.forEachIndexed { i, reading -> if (reading != null) answered += i }
            answered += check.restoredIndexes
        }
    }

    private val states = ConcurrentHashMap<Long, RuleState>()

    /** Forgets every rule not in [activeIds]. */
    fun retain(activeIds: Set<Long>) {
        states.keys.retainAll(activeIds)
    }

    /** Forgets [ruleIds]: their next check is a first one again. */
    fun forget(ruleIds: Set<Long>) {
        states.keys.removeAll(ruleIds)
    }

    /** Whether [check] fires the rule. The check is remembered whatever the answer. */
    fun onCheck(ruleId: Long, triggersHash: Int, check: Check): Edge {
        val state = stateOf(ruleId, triggersHash)
        val edge = when {
            check.matchedViaEvent -> Edge(check.matched)
            check.firstPointOnly -> Edge(false)
            state.previous == null -> Edge(false, seededFirstCheck = check.matched)
            else -> {
                val fired = check.matched && rises(state, check)
                val lateSeed = check.matched && !fired && !state.previousEdgeMatched &&
                    check.perTrigger.indices.any { it !in state.answered }
                Edge(fired, seededFirstCheck = lateSeed)
            }
        }
        state.remember(check)
        return edge
    }

    /**
     * Under OR any one trigger turned true, under AND the whole condition did. The first reading a
     * trigger ever gives is not such a turn: the sensor woke up, nothing happened to the car. Under
     * AND a turn made while another sensor had no reading yet still counts once that one answers.
     */
    private fun rises(state: RuleState, now: Check): Boolean {
        val triggerRose = now.perTrigger.indices.any { state.rose(now, it) }
        if (now.logic == "OR") return triggerRose
        return !state.previousEdgeMatched &&
            (triggerRose || state.roseWhileUnmatched.isNotEmpty() || now.perTrigger.indices.all { it in state.answered })
    }

    private fun stateOf(ruleId: Long, triggersHash: Int): RuleState =
        states[ruleId]?.takeIf { it.triggersHash == triggersHash } ?: RuleState(triggersHash).also { states[ruleId] = it }
}
