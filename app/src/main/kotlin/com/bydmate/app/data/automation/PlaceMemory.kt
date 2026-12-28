package com.bydmate.app.data.automation

import android.content.Context
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * What the place conditions of each rule answered at the last GPS point (#418).
 *
 * Place triggers need a GPS point, and after a cold start there is none for a while. Until it
 * comes each place trigger keeps its saved answer (false when nothing is saved), so the other
 * conditions of the rule go on working. The answers are kept on disk: the car does not move
 * while it is off, so after a restart a late first point is compared with where the car stood
 * instead of being taken as the starting state. Rules driven by an event trigger are left
 * out: they work without this memory, as before. A rule that is switched off or deleted loses
 * its saved answers: the car may go anywhere while nobody watches the place.
 */
internal class PlaceMemory(context: Context) {

    private data class Memo(val triggersHash: Int, val results: List<Boolean>) {
        fun encode(): String = "$triggersHash:" + results.joinToString("") { if (it) "1" else "0" }

        fun matchesPlaceResults(perTrigger: List<Boolean>, isPlace: BooleanArray): Boolean {
            if (results.size != perTrigger.size) return false
            for (i in perTrigger.indices) {
                if (results[i] != (perTrigger[i] && isPlace[i])) return false
            }
            return true
        }
    }

    /**
     * [perTrigger]: the answers to use on this tick. [firstPointOnly]: the rule matches only because
     * of its first GPS point: the car did not enter or leave anything, it was started there.
     * [seededPlaceIndexes]: the place triggers whose first GPS point ever came on this tick.
     * [restoredPlaceIndexes]: the place triggers that answer from memory, there is no GPS point now.
     */
    data class Resolution(
        val perTrigger: List<Boolean>,
        val firstPointOnly: Boolean,
        val seededPlaceIndexes: Set<Int> = emptySet(),
        val restoredPlaceIndexes: Set<Int> = emptySet(),
    )

    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val memos = ConcurrentHashMap<Long, Memo>()
    private var loaded = false

    /** Keeps the state of the rules in [activeIds] only; the first call reads what was saved. */
    fun retain(activeIds: Set<Long>) {
        if (!loaded) {
            loaded = true
            val saved = prefs.all
            val stale = prefs.edit()
            for ((key, value) in saved) {
                val id = key.toLongOrNull()
                val memo = (value as? String)?.let { decode(it) }
                if (id != null && id in activeIds && memo != null) memos[id] = memo else stale.remove(key)
            }
            stale.apply()
            Log.i(TAG, "place state: read ${memos.size} rule(s), dropped ${saved.size - memos.size}")
        }
        val gone = memos.keys.filter { it !in activeIds }
        if (gone.isEmpty()) return
        val edit = prefs.edit()
        for (id in gone) {
            memos.remove(id)
            edit.remove(id.toString())
        }
        edit.apply()
        Log.i(TAG, "place state: forgot rule(s) $gone, no longer active")
    }

    /**
     * The answers of [compiled] on this tick. Returns `null` on the hot steady-state path when
     * [perTrigger] is unchanged, [Resolution.firstPointOnly] is false, and no place slots were
     * seeded or restored — avoiding per-tick allocations.
     */
    fun resolve(
        compiled: CompiledRule,
        hasFix: Boolean,
        perTrigger: List<Boolean>,
    ): Resolution? {
        if (!compiled.hasPlaceTrigger || compiled.hasEventTrigger) return null
        val isPlace = compiled.placeTriggerMask ?: return null
        val ruleId = compiled.rule.id
        // An edited rule starts over: its saved answers belong to other conditions.
        val triggersHash = compiled.triggersHash
        val memo = memos[ruleId]?.takeIf { it.triggersHash == triggersHash }
        if (!hasFix) return resolveWithoutFix(compiled, isPlace, perTrigger, memo)
        if (memo != null && memo.matchesPlaceResults(perTrigger, isPlace)) return null
        // Only the place slots are kept, so a speed or SOC condition changing does not rewrite the file.
        val now = Memo(triggersHash, List(perTrigger.size) { i -> perTrigger[i] && isPlace[i] })
        memos[ruleId] = now
        if (now != memo) {
            prefs.edit().putString(ruleId.toString(), now.encode()).apply()
            Log.i(TAG, "place state: rule $ruleId ${memo?.encode() ?: "none"} -> ${now.encode()}")
        }
        if (memo != null) return null
        val withoutPlaces = List(perTrigger.size) { i -> perTrigger[i] && !isPlace[i] }
        return Resolution(
            perTrigger,
            firstPointOnly = compiled.combineByLogic(perTrigger) && !compiled.combineByLogic(withoutPlaces),
            seededPlaceIndexes = compiled.placeTriggerIndexes,
        )
    }

    private fun resolveWithoutFix(
        compiled: CompiledRule,
        isPlace: BooleanArray,
        perTrigger: List<Boolean>,
        memo: Memo?,
    ): Resolution? {
        if (memo == null) return null
        val saved = List(perTrigger.size) { i ->
            if (isPlace[i]) memo.results.getOrElse(i) { false } else perTrigger[i]
        }
        return Resolution(
            saved,
            firstPointOnly = false,
            restoredPlaceIndexes = compiled.placeTriggerIndexes,
        )
    }

    private fun decode(text: String): Memo? {
        val hash = text.substringBefore(':').toIntOrNull() ?: return null
        return Memo(hash, text.substringAfter(':', "").map { it == '1' })
    }

    private companion object {
        const val PREFS = "automation_place_state"
        const val TAG = "AutomationEngine"
    }
}
