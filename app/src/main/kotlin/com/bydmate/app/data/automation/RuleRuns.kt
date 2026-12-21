package com.bydmate.app.data.automation

import android.util.Log
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.data.local.entity.TriggerDef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The runs in progress: a run can wait for minutes or hours in a pause or in «Ждать условие», and
 * must not go on with a rule that was edited, switched off or deleted meanwhile (#551).
 */
internal class RuleRuns {

    private class Run(val signature: Int, val oneShot: Boolean, val job: Job)

    private val runs = ConcurrentHashMap<Long, List<Run>>()

    /** How many runs of [ruleId] are in progress. */
    fun count(ruleId: Long): Int = runs[ruleId]?.size ?: 0

    /** Starts [block] in [scope] as a run of [rule]; it is counted before this returns. */
    fun launch(scope: CoroutineScope, rule: RuleEntity, block: suspend () -> Unit): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        val oneShot = TriggerDef.listFromJson(rule.triggers).any { it.kind == OneShotTrigger.KIND }
        val run = Run(signatureOf(rule), oneShot, job)
        runs.merge(rule.id, listOf(run)) { old, new -> old + new }
        job.invokeOnCompletion {
            runs.computeIfPresent(rule.id) { _, list -> (list - run).ifEmpty { null } }
        }
        job.start()
        return job
    }

    fun cancelAll() {
        val all = runs.values.flatten()
        runs.clear()
        all.forEach { it.job.cancel() }
        if (all.isNotEmpty()) Log.i(TAG, "cancelled ${all.size} run(s) in progress")
    }

    /**
     * Cancels the runs whose rule is no longer the one in [enabled] that started them. A one-shot
     * rule switches itself off as it fires, so its run ends only once [stored] says that the rule
     * was edited or deleted.
     */
    suspend fun cancelStale(enabled: List<RuleEntity>, stored: suspend (Long) -> RuleEntity?) {
        for ((ruleId, list) in runs) {
            val active = enabled.firstOrNull { it.id == ruleId }?.let(::signatureOf)
            for (run in list) {
                val current = active ?: if (run.oneShot) stored(ruleId)?.let(::signatureOf) else null
                if (current == run.signature) continue
                Log.i(TAG, "rule $ruleId: run cancelled, the rule was edited, switched off or deleted")
                run.job.cancel()
            }
        }
    }

    /** What a run depends on: a new name, cooldown or trigger count does not stop it. */
    private fun signatureOf(rule: RuleEntity): Int = listOf(
        rule.triggers, rule.triggerLogic, rule.constraints, rule.constraintLogic, rule.actions, rule.requirePark,
    ).hashCode()

    private companion object {
        const val TAG = "AutomationEngine"
    }
}
