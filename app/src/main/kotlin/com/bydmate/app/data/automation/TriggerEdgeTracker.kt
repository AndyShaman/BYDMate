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
        var hasPrevious = false

        /** What a new edge is compared with: the last answers, the gaps of `param` sensors closed. */
        var previousEdgePerTrigger: List<Boolean> = emptyList()
        var previousEdgeMatched = false

        /** Triggers that have had a reading at least once. */
        val answered = mutableSetOf<Int>()

        /** Triggers that turned true while the rule did not match, and have not turned false since. */
        val roseWhileUnmatched = mutableSetOf<Int>()

        /** Whether trigger [i] turned true; its first reading ever is not such a turn. */
        fun rose(perTrigger: List<Boolean>, seededIndexes: Set<Int>, i: Int): Boolean {
            if (!perTrigger[i]) return false
            if (seededIndexes.isNotEmpty() && i in seededIndexes) return false
            if (i !in answered) return false
            val prev = if (i < previousEdgePerTrigger.size) previousEdgePerTrigger[i] else false
            return !prev
        }

        fun rises(isOr: Boolean, perTrigger: List<Boolean>, seededIndexes: Set<Int>): Boolean {
            var triggerRose = false
            for (i in perTrigger.indices) {
                if (rose(perTrigger, seededIndexes, i)) {
                    triggerRose = true
                    break
                }
            }
            if (isOr) return triggerRose
            return !previousEdgeMatched && (triggerRose || roseWhileUnmatched.isNotEmpty())
        }

        @Suppress("LongParameterList") // internal hot-path state update avoiding per-tick wrapper allocation
        fun remember(
            isOr: Boolean,
            triggers: List<TriggerDef>,
            readings: List<Boolean?>,
            perTrigger: List<Boolean>,
            matched: Boolean,
            seededIndexes: Set<Int>,
            restoredIndexes: Set<Int>,
        ) {
            if (hasPrevious && !matched) {
                for (i in perTrigger.indices) {
                    if (rose(perTrigger, seededIndexes, i)) roseWhileUnmatched.add(i)
                }
            }
            val edgePerTrigger = closeParamGaps(triggers, readings, perTrigger)
            val gapClosedMatched = if (isOr) anyTrue(edgePerTrigger) else allTrue(edgePerTrigger)
            // A gap can keep a match that was there, never make one.
            previousEdgeMatched = matched || (previousEdgeMatched && gapClosedMatched)
            previousEdgePerTrigger = edgePerTrigger
            updateRoseWhileUnmatched(matched, edgePerTrigger)
            hasPrevious = true
            recordAnswered(readings, restoredIndexes)
        }

        // A `param` sensor that drops to null for a poll keeps its last answer here: taken as
        // false, the return of the same value would look like a new edge.
        private fun closeParamGaps(
            triggers: List<TriggerDef>,
            readings: List<Boolean?>,
            perTrigger: List<Boolean>,
        ): List<Boolean> {
            var edgePerTrigger = perTrigger
            var copied: ArrayList<Boolean>? = null
            for (i in perTrigger.indices) {
                if (triggers[i].kind == "param" && readings[i] == null) {
                    val prev = if (i < previousEdgePerTrigger.size) previousEdgePerTrigger[i] else false
                    if (prev != perTrigger[i]) {
                        val list = copied ?: ArrayList(perTrigger).also {
                            copied = it
                            edgePerTrigger = it
                        }
                        list[i] = prev
                    }
                }
            }
            return edgePerTrigger
        }

        private fun updateRoseWhileUnmatched(matched: Boolean, edgePerTrigger: List<Boolean>) {
            if (roseWhileUnmatched.isEmpty()) return
            if (matched) {
                roseWhileUnmatched.clear()
            } else {
                roseWhileUnmatched.removeAll { !edgePerTrigger[it] }
            }
        }

        private fun recordAnswered(readings: List<Boolean?>, restoredIndexes: Set<Int>) {
            if (answered.size >= readings.size) return
            for (i in readings.indices) {
                if (readings[i] != null) answered.add(i)
            }
            if (restoredIndexes.isNotEmpty()) answered.addAll(restoredIndexes)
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
        val isOr = check.logic == "OR"
        val edge = computeEdge(
            state = state,
            isOr = isOr,
            perTrigger = check.perTrigger,
            matched = check.matched,
            matchedViaEvent = check.matchedViaEvent,
            firstPointOnly = check.firstPointOnly,
            seededIndexes = check.seededIndexes,
        )
        state.remember(
            isOr = isOr,
            triggers = check.triggers,
            readings = check.readings,
            perTrigger = check.perTrigger,
            matched = check.matched,
            seededIndexes = check.seededIndexes,
            restoredIndexes = check.restoredIndexes,
        )
        return edge
    }

    /** Allocation-free hot-path overload used by [AutomationEngine.evaluate]. */
    fun onCheck(
        compiled: CompiledRule,
        readings: List<Boolean?>,
        perTrigger: List<Boolean>,
        matched: Boolean,
        placeResolution: PlaceMemory.Resolution?,
    ): Edge {
        val state = stateOf(compiled.rule.id, compiled.triggersHash)
        val isOr = compiled.isOrTriggerLogic
        val matchedViaEvent = matched && compiled.matchedViaEvent(perTrigger)
        val firstPointOnly = placeResolution?.firstPointOnly == true
        val seededIndexes = placeResolution?.seededPlaceIndexes ?: emptySet()
        val restoredIndexes = placeResolution?.restoredPlaceIndexes ?: emptySet()
        val edge = computeEdge(
            state = state,
            isOr = isOr,
            perTrigger = perTrigger,
            matched = matched,
            matchedViaEvent = matchedViaEvent,
            firstPointOnly = firstPointOnly,
            seededIndexes = seededIndexes,
        )
        state.remember(
            isOr = isOr,
            triggers = compiled.triggers,
            readings = readings,
            perTrigger = perTrigger,
            matched = matched,
            seededIndexes = seededIndexes,
            restoredIndexes = restoredIndexes,
        )
        return edge
    }

    @Suppress("LongParameterList") // internal hot-path edge decision without Check allocation
    private fun computeEdge(
        state: RuleState,
        isOr: Boolean,
        perTrigger: List<Boolean>,
        matched: Boolean,
        matchedViaEvent: Boolean,
        firstPointOnly: Boolean,
        seededIndexes: Set<Int>,
    ): Edge = when {
        matchedViaEvent -> if (matched) EDGE_FIRE else EDGE_NONE
        firstPointOnly -> EDGE_NONE
        !state.hasPrevious -> if (matched) EDGE_SEEDED else EDGE_NONE
        !matched -> EDGE_NONE
        state.rises(isOr, perTrigger, seededIndexes) -> EDGE_FIRE
        !state.previousEdgeMatched -> EDGE_SEEDED
        else -> EDGE_NONE
    }

    private fun stateOf(ruleId: Long, triggersHash: Int): RuleState =
        states[ruleId]?.takeIf { it.triggersHash == triggersHash } ?: RuleState(triggersHash).also { states[ruleId] = it }

    private companion object {
        val EDGE_NONE = Edge(shouldFire = false, seededFirstCheck = false)
        val EDGE_FIRE = Edge(shouldFire = true, seededFirstCheck = false)
        val EDGE_SEEDED = Edge(shouldFire = false, seededFirstCheck = true)
    }
}
