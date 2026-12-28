package com.bydmate.app.data.automation

import android.util.Log
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The runs in progress: a run can wait for minutes or hours in a pause or in «Ждать условие», and
 * must not go on with a rule that was edited, switched off or deleted meanwhile (#551).
 */
internal class RuleRuns {

    private class Run(val signature: Int, val oneShot: Boolean, val job: Job)

    /** Guards [runs] and [generation]; a job is never cancelled under it. */
    private val lock = Any()
    private val runs = HashMap<Long, List<Run>>()

    /** Grows with every [cancelAll]. */
    private var generation = 0L

    fun currentGeneration(): Long = synchronized(lock) { generation }

    /** Whether [cancelAll] was called after [gen] was read. */
    fun isCancelledSince(gen: Long): Boolean = synchronized(lock) { generation != gen }

    /** How many runs of [ruleId] are in progress. */
    fun count(ruleId: Long): Int = synchronized(lock) { runs[ruleId]?.size ?: 0 }

    /**
     * Starts [block] in [scope] as a run of [rule]; it is counted before this returns. When
     * [cancelAll] came after [expectedGeneration] was read, the job is returned cancelled, never started.
     */
    fun launch(
        scope: CoroutineScope,
        rule: RuleEntity,
        expectedGeneration: Long? = null,
        block: suspend () -> Unit,
    ): Job {
        val oneShot = isOneShot(rule)
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        val run = Run(signatureOf(rule), oneShot, job)
        val registered = synchronized(lock) {
            val current = expectedGeneration == null || generation == expectedGeneration
            if (current) runs[rule.id] = runs[rule.id].orEmpty() + run
            current
        }
        if (!registered) {
            job.cancel()
            return job
        }
        job.invokeOnCompletion { remove(rule.id, run) }
        job.start()
        return job
    }

    private fun remove(ruleId: Long, run: Run) = synchronized(lock) {
        val left = runs[ruleId].orEmpty() - run
        if (left.isEmpty()) runs.remove(ruleId) else runs[ruleId] = left
    }

    fun cancelAll() {
        val all = synchronized(lock) {
            generation++
            runs.values.flatten().also { runs.clear() }
        }
        all.forEach { it.job.cancel() }
        if (all.isNotEmpty()) Log.i(TAG, "cancelled ${all.size} run(s) in progress")
    }

    /**
     * Cancels the runs whose rule is no longer the one in [enabled] that started them. A one-shot
     * rule switches itself off as it fires, so its run ends only once [stored] says that the rule
     * was edited or deleted.
     */
    suspend fun cancelStale(enabled: List<RuleEntity>, stored: suspend (Long) -> RuleEntity?) {
        val inProgress = synchronized(lock) {
            if (runs.isEmpty()) return
            runs.toMap()
        }
        for ((ruleId, list) in inProgress) {
            val active = enabled.firstOrNull { it.id == ruleId }?.let(::signatureOf)
            for (run in list) {
                val current = active ?: if (run.oneShot) stored(ruleId)?.let(::signatureOf) else null
                if (current == run.signature) continue
                Log.i(TAG, "rule $ruleId: run cancelled, the rule was edited, switched off or deleted")
                run.job.cancel()
            }
        }
    }

    /** Whether [rule] still matches what [fetchCurrent] returns right now. */
    suspend fun isCurrent(rule: RuleEntity, oneShot: Boolean, fetchCurrent: suspend () -> RuleEntity?): Boolean {
        val current = fetchCurrent() ?: return false
        if (!oneShot && !current.enabled) return false
        return signatureOf(current) == signatureOf(rule)
    }

    /** Whether [rule] switches itself off as it fires. */
    fun isOneShot(rule: RuleEntity): Boolean =
        TriggerDef.listFromJson(rule.triggers).any { it.kind == OneShotTrigger.KIND }

    /** What a run depends on: a new name, cooldown or trigger count does not stop it. */
    private fun signatureOf(rule: RuleEntity): Int = listOf(
        rule.triggers, rule.triggerLogic, rule.constraints, rule.constraintLogic, rule.actions, rule.requirePark,
    ).hashCode()

    private companion object {
        const val TAG = "AutomationEngine"
    }
}
