package com.bydmate.app.data.automation

import java.util.concurrent.ConcurrentHashMap

/** The «держится N с» choices of a parameter condition; 0 fires at once. */
internal object HoldPresets {
    val SECONDS = listOf(0, 5, 10, 15, 30, 60, 120)
    const val MAX_SECONDS = 600

    /** A sensor silent for less than this only stops the count; silent longer, the count starts over. */
    const val NULL_FREEZE_MAX_MS = 10_000L
}

/**
 * Turns the raw answer of a parameter condition into «true for N seconds in a row» (#551). A
 * condition already true when first seen counts as held: the answer is true at once, so
 * [TriggerEdgeTracker] remembers it as the starting state instead of firing N seconds later (#51).
 */
internal class TriggerHoldTracker {

    private class HoldState {
        var seeded = false
        var alreadyHeld = false
        var accumulatedMs = 0L
        var validTrueSamples = 0
        var lastTrueElapsedMs: Long? = null
        var nullSince: Long? = null

        fun reset() {
            alreadyHeld = false
            accumulatedMs = 0L
            validTrueSamples = 0
            lastTrueElapsedMs = null
            nullSince = null
        }
    }

    private class RuleState(val triggersHash: Int) {
        val holds = ConcurrentHashMap<Int, HoldState>()
    }

    private val rules = ConcurrentHashMap<Long, RuleState>()

    /** Forgets every rule not in [activeIds]. */
    fun retain(activeIds: Set<Long>) {
        rules.keys.retainAll(activeIds)
    }

    /** Forgets everything; returns the rules it had a count for. */
    fun clearAll(): Set<Long> {
        val known = rules.keys.toSet()
        rules.clear()
        return known
    }

    /**
     * The answer of condition [triggerIndex] on this check: [raw] as it is without a hold, otherwise
     * true only once it has been true for [holdSeconds] over at least two readings.
     */
    @Suppress("LongParameterList") // the condition's identity, its hold and one timed reading
    fun evaluate(
        ruleId: Long,
        triggersHash: Int,
        triggerIndex: Int,
        holdSeconds: Int,
        raw: Boolean?,
        nowElapsedMs: Long,
    ): Boolean? {
        if (holdSeconds <= 0) return raw
        val rule = rules[ruleId]?.takeIf { it.triggersHash == triggersHash }
            ?: RuleState(triggersHash).also { rules[ruleId] = it }
        val hold = rule.holds.getOrPut(triggerIndex) { HoldState() }
        return when (raw) {
            null -> {
                onMissing(hold, nowElapsedMs)
                null
            }
            false -> {
                hold.seeded = true
                hold.reset()
                false
            }
            true -> onTrue(hold, holdSeconds, nowElapsedMs)
        }
    }

    private fun onMissing(hold: HoldState, now: Long) {
        if (hold.lastTrueElapsedMs == null) return
        val since = hold.nullSince ?: now.also { hold.nullSince = it }
        if (now - since >= HoldPresets.NULL_FREEZE_MAX_MS) hold.reset()
    }

    private fun onTrue(hold: HoldState, holdSeconds: Int, now: Long): Boolean {
        // One missing reading does not tell how long the sensor was silent, the reading after it does.
        val nullSince = hold.nullSince
        if (nullSince != null && now - nullSince >= HoldPresets.NULL_FREEZE_MAX_MS) hold.reset()
        val last = hold.lastTrueElapsedMs
        if (!hold.seeded) {
            hold.seeded = true
            hold.alreadyHeld = true
        } else if (!hold.alreadyHeld) {
            // The gap a silent sensor left is not counted: nobody saw the condition hold through it.
            if (last != null && hold.nullSince == null) hold.accumulatedMs += (now - last).coerceAtLeast(0L)
            hold.validTrueSamples++
            hold.alreadyHeld = hold.validTrueSamples >= 2 && hold.accumulatedMs >= holdSeconds * 1000L
        }
        hold.lastTrueElapsedMs = now
        hold.nullSince = null
        return hold.alreadyHeld
    }
}
