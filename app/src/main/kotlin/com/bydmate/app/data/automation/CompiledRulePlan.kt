package com.bydmate.app.data.automation

import android.location.Location
import androidx.annotation.VisibleForTesting
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.remote.DiParsData
import java.time.Instant
import java.time.ZoneId

/**
 * Precompiled trigger/constraint node: parses JSON schedules, numeric thresholds, solar phase
 * targets, and Bluetooth addresses once per rule version instead of on every 1 Hz tick.
 */
internal class CompiledTrigger(
    val def: TriggerDef,
    val scheduleSpec: ScheduleSpec?,
    val numberThreshold: Double?,
    val timeOfDayTarget: TimeOfDay?,
    val btTargetTrimmed: String?,
) {
    val isPlace: Boolean = def.kind in RuleShare.PLACE_KINDS
    val isEvent: Boolean = def.kind in EVENT_TRIGGER_KINDS

    companion object {
        fun compile(def: TriggerDef): CompiledTrigger {
            val scheduleSpec = if (def.kind == "time_range") ScheduleSpec.fromJson(def.value) else null
            val numberThreshold = if (def.kind == "param") TriggerNumber.parse(def.value) else null
            val timeOfDayTarget = if (def.kind == "time_of_day") {
                TimeOfDay.entries.firstOrNull { it.name.equals(def.value, ignoreCase = true) }
            } else {
                null
            }
            val btTargetTrimmed = if (
                def.kind == AutomationEngine.TRIGGER_KIND_BT_CONNECTED ||
                def.kind == AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED
            ) {
                def.value.trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
            return CompiledTrigger(def, scheduleSpec, numberThreshold, timeOfDayTarget, btTargetTrimmed)
        }
    }
}

/**
 * Precompiled immutable plan for a rule's definition fields (triggers, triggerLogic, constraints,
 * actions). Reused across [RuleEntity] instances when only runtime metadata like `lastTriggeredAt`
 * changes.
 */
internal class CompiledRuleBody private constructor(rule: RuleEntity) {
    val triggers: List<TriggerDef> = TriggerDef.listFromJson(rule.triggers)
    val compiledTriggers: List<CompiledTrigger> = triggers.map(CompiledTrigger::compile)
    val hasRawConstraints: Boolean = RuleConstraints.hasRawConstraints(rule)
    val constraintsUnreadable: Boolean
    val constraints: List<TriggerDef>
    val compiledConstraints: List<CompiledTrigger>
    val actions: List<ActionDef> = ActionDef.listFromJson(rule.actions)
    val triggersHash: Int = (rule.triggers + rule.triggerLogic).hashCode()
    val isOrTriggerLogic: Boolean = rule.triggerLogic == "OR"
    val noDataLogKey: String = "${rule.id}:no data"

    init {
        val parsed = if (hasRawConstraints) TriggerDef.parseListOrNull(rule.constraints) else emptyList()
        constraintsUnreadable = hasRawConstraints && parsed == null
        constraints = parsed.orEmpty()
        compiledConstraints = if (constraints.isEmpty()) emptyList() else constraints.map(CompiledTrigger::compile)
    }

    val hasPlaceTrigger: Boolean = compiledTriggers.any { it.isPlace }
    val hasEventTrigger: Boolean = compiledTriggers.any { it.isEvent }
    val hasPowerOffTrigger: Boolean = triggers.any { it.kind == PowerOffWiperRule.KIND }
    val hasPowerOffWiperAction: Boolean = actions.any { it.kind == "param" && it.command == PowerOffWiperRule.ACTION }
    val powerOffActionsInvalid: Boolean = RuleDraftValidator.powerOffActionsInvalid(triggers, actions)
    val hasHoldTrigger: Boolean = triggers.any { it.kind == "param" && it.holdSeconds > 0 }
    val hasNetworkAvailableTrigger: Boolean = triggers.any { it.kind == "network_available" }
    val hasServiceStartTrigger: Boolean = triggers.any { it.kind == "service_start" }
    val oneShotTrigger: TriggerDef? = triggers.firstOrNull { it.kind == OneShotTrigger.KIND }
    val placeTriggerMask: BooleanArray? = if (hasPlaceTrigger) {
        BooleanArray(compiledTriggers.size) { compiledTriggers[it].isPlace }
    } else {
        null
    }
    val placeTriggerIndexes: Set<Int> = if (hasPlaceTrigger) {
        buildSet {
            for (i in compiledTriggers.indices) {
                if (compiledTriggers[i].isPlace) add(i)
            }
        }
    } else {
        emptySet()
    }

    companion object {
        fun compile(rule: RuleEntity): CompiledRuleBody = CompiledRuleBody(rule)
    }
}

/** A [RuleEntity] paired with its precompiled [CompiledRuleBody]. */
internal class CompiledRule(
    val rule: RuleEntity,
    val body: CompiledRuleBody,
) {
    val triggers: List<TriggerDef> get() = body.triggers
    val compiledTriggers: List<CompiledTrigger> get() = body.compiledTriggers
    val compiledConstraints: List<CompiledTrigger> get() = body.compiledConstraints
    val actions: List<ActionDef> get() = body.actions
    val hasRawConstraints: Boolean get() = body.hasRawConstraints
    val constraintsUnreadable: Boolean get() = body.constraintsUnreadable
    val triggersHash: Int get() = body.triggersHash
    val hasPlaceTrigger: Boolean get() = body.hasPlaceTrigger
    val hasEventTrigger: Boolean get() = body.hasEventTrigger
    val hasPowerOffTrigger: Boolean get() = body.hasPowerOffTrigger
    val hasPowerOffWiperAction: Boolean get() = body.hasPowerOffWiperAction
    val powerOffActionsInvalid: Boolean get() = body.powerOffActionsInvalid
    val hasHoldTrigger: Boolean get() = body.hasHoldTrigger
    val hasNetworkAvailableTrigger: Boolean get() = body.hasNetworkAvailableTrigger
    val hasServiceStartTrigger: Boolean get() = body.hasServiceStartTrigger
    val oneShotTrigger: TriggerDef? get() = body.oneShotTrigger
    val placeTriggerMask: BooleanArray? get() = body.placeTriggerMask
    val placeTriggerIndexes: Set<Int> get() = body.placeTriggerIndexes
    val isOrTriggerLogic: Boolean get() = body.isOrTriggerLogic
    val noDataLogKey: String get() = body.noDataLogKey

    fun combineByLogic(results: List<Boolean>): Boolean =
        if (isOrTriggerLogic) anyTrue(results) else allTrue(results)

    /**
     * Whether a matched rule was driven by an event trigger (`service_start`, `network_available`,
     * or one-shot). Allocation-free indexed check matching the original OR/AND semantics.
     */
    fun matchedViaEvent(perTrigger: List<Boolean>): Boolean {
        if (!hasEventTrigger) return false
        return if (isOrTriggerLogic) {
            for (i in compiledTriggers.indices) {
                if (perTrigger[i] && compiledTriggers[i].isEvent) return true
            }
            false
        } else {
            allTrue(perTrigger)
        }
    }
}

/** Precompiled snapshot bound to an enabled rules list. */
internal class CompiledRuleSnapshot(
    val sourceRules: List<RuleEntity>,
    val compiled: List<CompiledRule>,
    val activeIds: Set<Long>,
)

/**
 * Snapshot-bound + bounded-LRU per-rule compilation cache.
 *
 * - Hot path (unchanged snapshot list or identical `RuleEntity` references): O(N) pointer check,
 *   zero allocations, zero JSON parsing.
 * - Fallback path (fresh lists in tests or Room reload after a rule edit / `lastTriggeredAt`
 *   update): bounded LRU keyed by `(id, triggers, triggerLogic, constraints, actions)` with
 *   capacity `>= 512` (never thrashes at 150+ active rules, invalidates edited rules immediately).
 */
internal class CompiledRuleCache {

    private data class RuleCompileKey(
        val id: Long,
        val triggers: String,
        val triggerLogic: String,
        val constraints: String,
        val actions: String,
    )

    private val lock = Any()
    private var maxLruEntries: Int = MIN_LRU_CAPACITY
    private val bodyLru = object : LinkedHashMap<RuleCompileKey, CompiledRuleBody>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RuleCompileKey, CompiledRuleBody>?): Boolean =
            size > maxLruEntries
    }
    private var lastSnapshot: CompiledRuleSnapshot? = null

    private var compileCounter: Int = 0

    @VisibleForTesting
    internal val compileCount: Int
        get() = synchronized(lock) { compileCounter }

    fun resolve(rules: List<RuleEntity>): CompiledRuleSnapshot = synchronized(lock) {
        val prev = lastSnapshot
        if (prev != null && sameRuleReferences(rules, prev.compiled)) {
            return prev
        }
        val neededCapacity = maxOf(MIN_LRU_CAPACITY, rules.size * 2)
        if (neededCapacity > maxLruEntries) maxLruEntries = neededCapacity

        val compiled = ArrayList<CompiledRule>(rules.size)
        val ids = HashSet<Long>(rules.size * 2)
        for (rule in rules) {
            ids.add(rule.id)
            compiled.add(CompiledRule(rule, getOrCompileBodyLocked(rule)))
        }
        val activeIds = if (prev != null && prev.activeIds == ids) prev.activeIds else ids
        return CompiledRuleSnapshot(rules, compiled, activeIds).also { lastSnapshot = it }
    }

    fun compileRule(rule: RuleEntity): CompiledRule = synchronized(lock) {
        CompiledRule(rule, getOrCompileBodyLocked(rule))
    }

    private fun getOrCompileBodyLocked(rule: RuleEntity): CompiledRuleBody {
        val key = RuleCompileKey(rule.id, rule.triggers, rule.triggerLogic, rule.constraints, rule.actions)
        return bodyLru[key] ?: CompiledRuleBody.compile(rule).also {
            compileCounter++
            bodyLru[key] = it
        }
    }

    private fun sameRuleReferences(rules: List<RuleEntity>, compiled: List<CompiledRule>): Boolean {
        if (rules.size != compiled.size) return false
        for (i in rules.indices) {
            if (rules[i] !== compiled[i].rule) return false
        }
        return true
    }

    private companion object {
        const val MIN_LRU_CAPACITY = 512
        const val INITIAL_CAPACITY = 64
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * Once-per-tick evaluation context shared across all rules in a single [AutomationEngine.evaluate]
 * call. Computes local schedule time (`nowMinuteOfDay`, `nowDayOfWeek`) and solar phase lazily at
 * most once per tick.
 */
internal class TickContext(
    val data: DiParsData?,
    val location: Location?,
    val placesById: Map<Long, PlaceEntity>,
    val nowMs: Long,
) {
    private var scheduleResolved = false
    var nowMinuteOfDay: Int = 0
        private set
    var nowDayOfWeek: Int = 1
        private set

    private var sunPhaseResolved = false
    private var cachedSunPhase: TimeOfDay? = null

    fun ensureScheduleClock() {
        if (scheduleResolved) return
        scheduleResolved = true
        val wallMs = System.currentTimeMillis()
        val offsetSec = ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(wallMs)).totalSeconds
        val localSec = Math.floorDiv(wallMs, MILLIS_PER_SECOND) + offsetSec
        val localDays = Math.floorDiv(localSec, SECONDS_PER_DAY)
        val secOfDay = Math.floorMod(localSec, SECONDS_PER_DAY).toInt()
        nowMinuteOfDay = secOfDay / SECONDS_PER_MINUTE
        // 1970-01-01 (epoch day 0) was Thursday (ISO 4) -> (day + 3) mod 7 + 1 maps to ISO 1..7.
        nowDayOfWeek = Math.floorMod(localDays + EPOCH_DAY_DOW_OFFSET, DAYS_PER_WEEK).toInt() + 1
    }

    fun sunPhase(): TimeOfDay? {
        val loc = location ?: return null
        if (!sunPhaseResolved) {
            sunPhaseResolved = true
            cachedSunPhase = SunTimeCalculator.currentPhase(loc)
        }
        return cachedSunPhase
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val SECONDS_PER_MINUTE = 60
        const val SECONDS_PER_DAY = 86_400L
        const val DAYS_PER_WEEK = 7L
        const val EPOCH_DAY_DOW_OFFSET = 3L
    }
}

internal val SINGLE_READING_TRUE: List<Boolean?> = listOf(true)
internal val SINGLE_READING_FALSE: List<Boolean?> = listOf(false)
internal val SINGLE_READING_NULL: List<Boolean?> = listOf(null)
internal val SINGLE_BOOL_TRUE: List<Boolean> = listOf(true)
internal val SINGLE_BOOL_FALSE: List<Boolean> = listOf(false)
internal val CONSTRAINT_PASS_OUTCOME = ConstraintsOutcome(ConstraintEval.PASS)
internal val CONSTRAINT_FAIL_OUTCOME = ConstraintsOutcome(ConstraintEval.FAIL)

internal fun singleReadingList(value: Boolean?): List<Boolean?> = when (value) {
    true -> SINGLE_READING_TRUE
    false -> SINGLE_READING_FALSE
    null -> SINGLE_READING_NULL
}

internal fun readingsToBooleans(readings: List<Boolean?>): List<Boolean> {
    if (readings.size == 1) {
        return if (readings[0] == true) SINGLE_BOOL_TRUE else SINGLE_BOOL_FALSE
    }
    return List(readings.size) { readings[it] == true }
}

internal fun anyTrue(values: List<Boolean>): Boolean {
    for (i in values.indices) {
        if (values[i]) return true
    }
    return false
}

internal fun allTrue(values: List<Boolean>): Boolean {
    for (i in values.indices) {
        if (!values[i]) return false
    }
    return true
}

/**
 * Allocation-free equivalent of [RuleConstraints.evaluate] operating on precompiled constraints.
 * Priority under OR: PASS > SENSOR_MISSING > FAIL.
 * Priority under AND: FAIL > SENSOR_MISSING > PASS.
 */
internal inline fun evaluateCompiledConstraints(
    constraints: List<CompiledTrigger>,
    logic: String,
    judge: (CompiledTrigger) -> ConstraintEval,
): ConstraintsOutcome {
    if (constraints.isEmpty()) return CONSTRAINT_PASS_OUTCOME
    val isOr = logic == "OR"
    var firstMissing: TriggerDef? = null
    var firstFail: TriggerDef? = null
    for (i in constraints.indices) {
        val c = constraints[i]
        when (judge(c)) {
            ConstraintEval.PASS -> if (isOr) return CONSTRAINT_PASS_OUTCOME
            ConstraintEval.FAIL -> {
                if (!isOr) return ConstraintsOutcome(ConstraintEval.FAIL, c.def)
                if (firstFail == null) firstFail = c.def
            }
            ConstraintEval.SENSOR_MISSING -> if (firstMissing == null) firstMissing = c.def
        }
    }
    return when {
        firstMissing != null -> ConstraintsOutcome(ConstraintEval.SENSOR_MISSING, firstMissing)
        isOr -> ConstraintsOutcome(ConstraintEval.FAIL, firstFail)
        else -> CONSTRAINT_PASS_OUTCOME
    }
}
