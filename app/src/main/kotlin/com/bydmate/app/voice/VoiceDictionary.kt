package com.bydmate.app.voice

/**
 * Built-in offline command dictionary: a closed list of phrase templates compiled into a compact
 * word-level AST with a first-token dispatch index. A phrase runs offline only when it equals a
 * dictionary phrase word for word after [words]; the resource header documents the format. Pure.
 */
class VoiceDictionary internal constructor(
    internal val byFirstWord: Map<String, Array<CompiledOption>>,
    internal val numStartOptions: Array<CompiledOption>,
    internal val templates: Array<CompiledTemplate>,
    internal val rules: Array<CompiledRule>,
    internal val slots: Array<CompiledSlot>,
) {

    /** Template lines in the file. */
    val templateCount: Int get() = templates.size

    /** Distinct first-token dispatch keys indexed by this dictionary. */
    val keyCount: Int get() = byFirstWord.size + if (numStartOptions.isNotEmpty()) 1 else 0

    /**
     * What [words] (already normalized by [words]) runs, or null when no phrase equals them or two
     * phrases disagree. [inCompound]: the words are one part of "A и B", where a `solo` template
     * (a phrase without its own verb) never matches.
     */
    fun match(words: List<String>, inCompound: Boolean = false): ParseResult? {
        if (words.isEmpty()) return null
        val firstNum = VoiceNormalizer.number(words[0])
        val candidates = if (firstNum != null) numStartOptions else byFirstWord[words[0]] ?: return null
        if (candidates.isEmpty()) return null
        val len = words.size
        val anyEligible = candidates.any { (!inCompound || !it.template.solo) && len in it.seq.minLen..it.seq.maxLen }
        if (!anyEligible) return null
        return VoiceDictionaryMatcher(words, rules, slots).match(candidates, inCompound)
    }

    /** Every phrase the dictionary accepts with what it runs; a phrase two templates share is
     *  listed once per template. Enumerated lazily from the AST without materializing phrases. */
    fun phrases(): Sequence<Pair<String, ParseResult>> = VoiceDictionaryEnumerator(this).phrases()

    /** Phrases two templates accept with different results, one line each; empty when none. */
    fun conflicts(): List<String> = VoiceDictionaryEnumerator(this).conflicts()

    companion object {
        const val RESOURCE = "voice/ru_commands.txt"
        internal const val NUM = "#"

        /** Politeness and address words: dropped from the utterance anywhere, never in a template. */
        val FILLERS: Set<String> = VoicePhrase.FILLERS + setOf("спасибо", "хочу", "я")

        fun load(pack: VoiceLangPack = VoiceLangPack.RU): VoiceDictionary {
            val stream = requireNotNull(VoiceDictionary::class.java.classLoader?.getResourceAsStream(pack.resource)) {
                "${pack.resource} is missing"
            }
            return parse(stream.bufferedReader(Charsets.UTF_8).use { it.readText() }, pack)
        }

        /** Throws [IllegalArgumentException] naming the line on any error in [text]. */
        fun parse(text: String, pack: VoiceLangPack = VoiceLangPack.RU): VoiceDictionary =
            VoiceDictionaryLoader(text, pack).build()

        /** The words matching reads: [pack] tokens without fillers, numbers as digits. */
        fun words(text: String, pack: VoiceLangPack = VoiceLangPack.RU): List<String> =
            pack.words(text)
    }
}

private class ContinuationStack {
    private var seqs = arrayOfNulls<CompiledSeq>(INITIAL_FRAMES)
    private var idxs = IntArray(INITIAL_FRAMES)
    var depth = 0
        private set
    var outerMin = 0
        private set
    var outerMax = 0
        private set

    fun push(seq: CompiledSeq, idx: Int) {
        if (depth == seqs.size) {
            seqs = seqs.copyOf(seqs.size * 2)
            idxs = idxs.copyOf(idxs.size * 2)
        }
        seqs[depth] = seq
        idxs[depth] = idx
        depth++
        outerMin += seq.suffixMin[idx]
        outerMax += seq.suffixMax[idx]
    }

    fun popSeq(): CompiledSeq {
        depth--
        val seq = seqs[depth]!!
        val idx = idxs[depth]
        seqs[depth] = null
        outerMin -= seq.suffixMin[idx]
        outerMax -= seq.suffixMax[idx]
        return seq
    }

    fun lastIdx(): Int = idxs[depth]

    private companion object {
        const val INITIAL_FRAMES = 8
    }
}

/** Per-query matcher state; created only when at least one first-token candidate is length-eligible. */
private class VoiceDictionaryMatcher(
    private val words: List<String>,
    private val rules: Array<CompiledRule>,
    private val slots: Array<CompiledSlot>,
) {
    private val len = words.size
    private val nums = IntArray(len) { VoiceNormalizer.number(words[it]) ?: NO_NUM }
    private val slotValues = if (slots.isEmpty()) EMPTY_STRINGS else arrayOfNulls(slots.size)
    private val frames = ContinuationStack()

    private var currentTemplate: CompiledTemplate? = null
    private var foundResult: ParseResult? = null
    private var ambiguous = false
    private var templateDone = false

    private val stop: Boolean get() = ambiguous || templateDone

    fun match(candidates: Array<CompiledOption>, inCompound: Boolean): ParseResult? {
        for (opt in candidates) {
            if (!shouldTry(opt, inCompound)) continue
            currentTemplate = opt.template
            templateDone = false
            run(opt.seq, 0, 0)
            if (ambiguous) return null
        }
        return foundResult
    }

    private fun shouldTry(opt: CompiledOption, inCompound: Boolean): Boolean {
        val template = opt.template
        if (inCompound && template.solo) return false
        if (len < opt.seq.minLen || len > opt.seq.maxLen) return false
        val constant = template.output.constantResult
        return foundResult == null || constant == null || constant != foundResult
    }

    private fun run(seq: CompiledSeq, startIdx: Int, startPos: Int) {
        var idx = startIdx
        var pos = startPos
        val nodes = seq.nodes
        while (idx < nodes.size) {
            val rem = len - pos
            if (rem < seq.suffixMin[idx] + frames.outerMin || rem > seq.suffixMax[idx] + frames.outerMax) return
            val nextPos = nodes[idx].stepSingle(words, nums, pos, rules)
            if (nextPos >= 0) {
                pos = nextPos
                idx++
            } else if (nextPos == STEP_FAIL) {
                return
            } else {
                stepComplex(nodes[idx], seq, idx + 1, pos)
                return
            }
        }
        onSeqComplete(pos)
    }

    private fun stepComplex(node: CompiledNode, seq: CompiledSeq, nextIdx: Int, pos: Int) {
        when (node) {
            is CompiledNode.Num -> {
                if (pos >= len || nums[pos] !in node.min..node.max) return
                slotValues[node.slotId] = nums[pos].toString()
                run(seq, nextIdx, pos + 1)
                slotValues[node.slotId] = null
            }
            is CompiledNode.WordSet -> {
                if (pos < len && words[pos] in node.words) run(seq, nextIdx, pos + 1)
                if (!stop) run(seq, nextIdx, pos)
            }
            is CompiledNode.Choice -> {
                runIndexedSeqs(node.index, seq, nextIdx, pos)
                if (!stop && node.optional) run(seq, nextIdx, pos)
            }
            is CompiledNode.RuleRef -> runIndexedSeqs(rules[node.ruleId].index!!, seq, nextIdx, pos)
            is CompiledNode.SlotRef -> runSlot(slots[node.slotId], seq, nextIdx, pos)
            is CompiledNode.Word -> Unit
        }
    }

    private fun onSeqComplete(pos: Int) {
        if (frames.depth == 0) {
            if (pos == len) recordMatch()
            return
        }
        val parentSeq = frames.popSeq()
        val parentIdx = frames.lastIdx()
        run(parentSeq, parentIdx, pos)
        frames.push(parentSeq, parentIdx)
    }

    private fun recordMatch() {
        val template = currentTemplate!!
        val res = template.output.resolve(slotValues)
        if (foundResult == null) {
            foundResult = res
            if (template.output.constantResult != null) templateDone = true
        } else if (foundResult != res) {
            ambiguous = true
        } else if (template.output.constantResult != null) {
            templateDone = true
        }
    }

    private fun runIndexedSeqs(index: DispatchIndex<CompiledSeq>, nextSeq: CompiledSeq, nextIdx: Int, pos: Int) {
        frames.push(nextSeq, nextIdx)
        forEachCandidate(index, pos) { branch -> run(branch, 0, pos) }
        frames.popSeq()
    }

    private fun runSlot(slot: CompiledSlot, nextSeq: CompiledSeq, nextIdx: Int, pos: Int) {
        val single = slot.singleRange
        if (single != null) {
            if (pos < len && nums[pos] in single) {
                slotValues[slot.slotId] = nums[pos].toString()
                run(nextSeq, nextIdx, pos + 1)
                slotValues[slot.slotId] = null
            }
            return
        }
        if (pos < len && nums[pos] != NO_NUM && slot.rangeBranches.isNotEmpty()) {
            runSlotRanges(slot, nextSeq, nextIdx, pos)
        }
        if (stop || slot.phrases.all.isEmpty()) return
        frames.push(nextSeq, nextIdx)
        forEachCandidate(slot.phrases, pos) { pb ->
            slotValues[slot.slotId] = pb.value
            run(pb.seq, 0, pos)
            slotValues[slot.slotId] = null
        }
        frames.popSeq()
    }

    private fun runSlotRanges(slot: CompiledSlot, nextSeq: CompiledSeq, nextIdx: Int, pos: Int) {
        val n = nums[pos]
        for (rb in slot.rangeBranches) {
            if (n !in rb.min..rb.max) continue
            slotValues[slot.slotId] = rb.value ?: n.toString()
            run(nextSeq, nextIdx, pos + 1)
            slotValues[slot.slotId] = null
            if (stop) return
        }
    }

    private inline fun <T> forEachCandidate(index: DispatchIndex<T>, pos: Int, action: (T) -> Unit) {
        for (item in index.candidatesAt(words, nums, pos)) {
            action(item)
            if (stop) return
        }
        for (item in index.nullable) {
            action(item)
            if (stop) return
        }
    }

    private companion object {
        val EMPTY_STRINGS = emptyArray<String?>()
    }
}

/** The command side of a template line (parsed form before slot-id compilation). */
internal sealed interface CommandExpr {
    class Temp(val sign: Int) : CommandExpr
    class Vol(val payload: String) : CommandExpr
    class Ask(val question: VehicleQuestion) : CommandExpr
    object Music : CommandExpr
    class Navigate(val shortcut: String, val go: Boolean) : CommandExpr
    object OpenNavigator : CommandExpr
    class Commands(val terms: List<String>) : CommandExpr

    companion object {
        fun parse(text: String): CommandExpr = when {
            text == "TEMP +1" -> Temp(1)
            text == "TEMP -1" -> Temp(-1)
            text == "MUSIC" -> Music
            text == "OPEN_NAVIGATOR" -> OpenNavigator
            text.startsWith("NAVIGATE ") -> Navigate(text.removePrefix("NAVIGATE ").trim(), go = true)
            text.startsWith("ROUTE ") -> Navigate(text.removePrefix("ROUTE ").trim(), go = false)
            text.startsWith("VOL ") -> Vol(text.removePrefix("VOL ").trim())
            text.startsWith("ASK ") -> text.removePrefix("ASK ").trim().let { id ->
                Ask(requireNotNull(VehicleQuestion.of(id)) { "unknown question \"$id\" in \"$text\"" })
            }
            else -> Commands(text.split(" + ").map { it.trim() }.onEach {
                require(it.isNotEmpty() && it.none(Char::isWhitespace)) { "bad command \"$it\" in \"$text\"" }
            })
        }
    }
}
