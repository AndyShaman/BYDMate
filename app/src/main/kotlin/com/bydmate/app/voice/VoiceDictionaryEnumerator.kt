package com.bydmate.app.voice

/** On-demand lazy phrase enumeration and conflict detection for tests (never held in memory). */
internal class VoiceDictionaryEnumerator(private val dict: VoiceDictionary) {

    fun phrases(): Sequence<Pair<String, ParseResult>> = sequence {
        val emitter = PhraseEmitter(dict)
        for (template in dict.templates) {
            emitter.template = template
            for (opt in template.options) {
                with(emitter) { emitSeq(opt, 0) }
            }
        }
    }

    fun conflicts(): List<String> {
        val out = ArrayList<String>()
        for ((firstWord, options) in dict.byFirstWord) {
            collectBucketConflicts(firstWord, options, out)
        }
        if (dict.numStartOptions.isNotEmpty()) {
            collectBucketConflicts(VoiceDictionary.NUM, dict.numStartOptions, out)
        }
        return out
    }

    private fun collectBucketConflicts(
        firstToken: String,
        options: Array<CompiledOption>,
        out: MutableList<String>,
    ) {
        val byKey = HashMap<String, MutableList<SymbolicPhrase>>()
        val collector = SymbolicCollector(dict, firstToken, byKey)
        for (opt in options) collector.collect(opt.seq, opt.template)
        for ((key, list) in byKey) {
            if (list.size < 2) continue
            for (i in list.indices) {
                for (j in i + 1 until list.size) {
                    findConflict(ConflictPair(key, list[i], list[j]))?.let(out::add)
                }
            }
        }
    }

    private fun findConflict(pair: ConflictPair): String? {
        val count = pair.a.nums.size
        val overlaps = Array(count) { i ->
            val lo = maxOf(pair.a.nums[i].min, pair.b.nums[i].min)
            val hi = minOf(pair.a.nums[i].max, pair.b.nums[i].max)
            if (lo > hi) return null
            lo..hi
        }
        val tuple = IntArray(count) { overlaps[it].first }
        if (!pair.a.hasDynamicNum && !pair.b.hasDynamicNum) {
            return compareAt(pair, tuple)
        }
        return searchConflictTuple(pair, overlaps, tuple, 0)
    }

    private fun searchConflictTuple(
        pair: ConflictPair,
        overlaps: Array<IntRange>,
        tuple: IntArray,
        pos: Int,
    ): String? {
        if (pos == overlaps.size) return compareAt(pair, tuple)
        for (v in overlaps[pos]) {
            tuple[pos] = v
            searchConflictTuple(pair, overlaps, tuple, pos + 1)?.let { return it }
        }
        return null
    }

    private fun compareAt(pair: ConflictPair, tuple: IntArray): String? {
        val resA = pair.a.resolve(tuple)
        val resB = pair.b.resolve(tuple)
        return if (resA != resB) {
            "\"${spell(pair.key, tuple)}\": line ${pair.a.template.line} => $resA, line ${pair.b.template.line} => $resB"
        } else {
            null
        }
    }

    private fun spell(key: String, numbers: IntArray): String {
        var idx = 0
        return key.split(' ').joinToString(" ") { if (it == VoiceDictionary.NUM) numbers[idx++].toString() else it }
    }
}

private class ConflictPair(val key: String, val a: SymbolicPhrase, val b: SymbolicPhrase)

private class PhraseEmitter(private val dict: VoiceDictionary) {
    private val words = ArrayList<String>(16)
    private val slotValues = arrayOfNulls<String>(dict.slots.size)
    private val stack = ArrayList<Pair<CompiledSeq, Int>>(8)
    lateinit var template: CompiledTemplate

    suspend fun SequenceScope<Pair<String, ParseResult>>.emitSeq(seq: CompiledSeq, idx: Int) {
        if (idx == seq.nodes.size) {
            emitComplete()
            return
        }
        when (val node = seq.nodes[idx]) {
            is CompiledNode.Word -> emitWord(node.text, seq, idx + 1)
            is CompiledNode.Num -> emitNum(node, seq, idx + 1)
            is CompiledNode.WordSet -> emitWordSet(node, seq, idx + 1)
            is CompiledNode.Choice -> emitChoice(node, seq, idx + 1)
            is CompiledNode.RuleRef -> emitRule(dict.rules[node.ruleId], seq, idx + 1)
            is CompiledNode.SlotRef -> emitSlot(dict.slots[node.slotId], seq, idx + 1)
        }
    }

    private suspend fun SequenceScope<Pair<String, ParseResult>>.emitComplete() {
        if (stack.isEmpty()) {
            yield(words.joinToString(" ") to template.output.resolve(slotValues))
            return
        }
        val parent = stack.removeAt(stack.lastIndex)
        emitSeq(parent.first, parent.second)
        stack.add(parent)
    }

    private suspend fun SequenceScope<Pair<String, ParseResult>>.emitWord(
        text: String,
        seq: CompiledSeq,
        nextIdx: Int,
    ) {
        words.add(text)
        emitSeq(seq, nextIdx)
        words.removeAt(words.lastIndex)
    }

    private suspend fun SequenceScope<Pair<String, ParseResult>>.emitNum(
        node: CompiledNode.Num,
        seq: CompiledSeq,
        nextIdx: Int,
    ) {
        for (n in node.min..node.max) {
            val s = n.toString()
            words.add(s)
            if (node.slotId >= 0) slotValues[node.slotId] = s
            emitSeq(seq, nextIdx)
            if (node.slotId >= 0) slotValues[node.slotId] = null
            words.removeAt(words.lastIndex)
        }
    }

    private suspend fun SequenceScope<Pair<String, ParseResult>>.emitWordSet(
        node: CompiledNode.WordSet,
        seq: CompiledSeq,
        nextIdx: Int,
    ) {
        for (w in node.words) emitWord(w, seq, nextIdx)
        if (node.optional) emitSeq(seq, nextIdx)
    }

    private suspend fun SequenceScope<Pair<String, ParseResult>>.emitChoice(
        node: CompiledNode.Choice,
        seq: CompiledSeq,
        nextIdx: Int,
    ) {
        stack.add(seq to nextIdx)
        for (branch in node.index.all) emitSeq(branch, 0)
        stack.removeAt(stack.lastIndex)
        if (node.optional) emitSeq(seq, nextIdx)
    }

    private suspend fun SequenceScope<Pair<String, ParseResult>>.emitRule(
        rule: CompiledRule,
        nextSeq: CompiledSeq,
        nextIdx: Int,
    ) {
        val ws = rule.wordSet
        if (ws != null) {
            for (w in ws) emitWord(w, nextSeq, nextIdx)
            return
        }
        stack.add(nextSeq to nextIdx)
        for (branch in rule.index!!.all) emitSeq(branch, 0)
        stack.removeAt(stack.lastIndex)
    }

    private suspend fun SequenceScope<Pair<String, ParseResult>>.emitSlot(
        slot: CompiledSlot,
        nextSeq: CompiledSeq,
        nextIdx: Int,
    ) {
        for (rb in slot.rangeBranches) {
            for (n in rb.min..rb.max) {
                val s = n.toString()
                words.add(s)
                slotValues[slot.slotId] = rb.value ?: s
                emitSeq(nextSeq, nextIdx)
                slotValues[slot.slotId] = null
                words.removeAt(words.lastIndex)
            }
        }
        if (slot.phrases.all.isEmpty()) return
        stack.add(nextSeq to nextIdx)
        for (pb in slot.phrases.all) {
            slotValues[slot.slotId] = pb.value
            emitSeq(pb.seq, 0)
            slotValues[slot.slotId] = null
        }
        stack.removeAt(stack.lastIndex)
    }
}

private class SymNum(val min: Int, val max: Int, val slotId: Int)

private class SymbolicPhrase(
    val nums: Array<SymNum>,
    private val slotValues: Array<String?>,
    val template: CompiledTemplate,
) {
    val hasDynamicNum: Boolean = nums.any { it.slotId >= 0 }

    fun resolve(tuple: IntArray): ParseResult {
        if (!hasDynamicNum) return template.output.resolve(slotValues)
        val merged = slotValues.copyOf()
        for (i in nums.indices) {
            val id = nums[i].slotId
            if (id >= 0) merged[id] = tuple[i].toString()
        }
        return template.output.resolve(merged)
    }
}

/** Expands one first-token bucket into symbolic phrases (numbers collapsed to "#") for [conflicts]. */
private class SymbolicCollector(
    private val dict: VoiceDictionary,
    private val requiredFirst: String,
    private val byKey: HashMap<String, MutableList<SymbolicPhrase>>,
) {
    private val words = ArrayList<String>(16)
    private val nums = ArrayList<SymNum>(4)
    private val slotValues = arrayOfNulls<String>(dict.slots.size)
    private val stack = ArrayList<Pair<CompiledSeq, Int>>(8)
    private lateinit var template: CompiledTemplate

    fun collect(seq: CompiledSeq, tpl: CompiledTemplate) {
        template = tpl
        walk(seq, 0)
    }

    private fun walk(seq: CompiledSeq, idx: Int) {
        if (idx == seq.nodes.size) {
            if (stack.isEmpty()) {
                val key = words.joinToString(" ")
                val phrase = SymbolicPhrase(nums.toTypedArray(), slotValues.copyOf(), template)
                byKey.getOrPut(key) { ArrayList() }.add(phrase)
                return
            }
            val parent = stack.removeAt(stack.lastIndex)
            walk(parent.first, parent.second)
            stack.add(parent)
            return
        }
        when (val node = seq.nodes[idx]) {
            is CompiledNode.Word -> {
                if (words.isEmpty() && node.text != requiredFirst) return
                words.add(node.text)
                walk(seq, idx + 1)
                words.removeAt(words.lastIndex)
            }
            is CompiledNode.Num -> {
                if (words.isEmpty() && requiredFirst != VoiceDictionary.NUM) return
                words.add(VoiceDictionary.NUM)
                nums.add(SymNum(node.min, node.max, node.slotId))
                walk(seq, idx + 1)
                nums.removeAt(nums.lastIndex)
                words.removeAt(words.lastIndex)
            }
            is CompiledNode.WordSet -> walkWordSet(node, seq, idx + 1)
            is CompiledNode.Choice -> walkChoice(node, seq, idx + 1)
            is CompiledNode.RuleRef -> walkRule(dict.rules[node.ruleId], seq, idx + 1)
            is CompiledNode.SlotRef -> walkSlot(dict.slots[node.slotId], seq, idx + 1)
        }
    }

    private fun walkWordSet(node: CompiledNode.WordSet, seq: CompiledSeq, nextIdx: Int) {
        walkWords(node.words, seq, nextIdx)
        if (node.optional) walk(seq, nextIdx)
    }

    private fun walkWords(wordSet: Set<String>, seq: CompiledSeq, nextIdx: Int) {
        if (words.isEmpty()) {
            if (requiredFirst in wordSet) {
                words.add(requiredFirst)
                walk(seq, nextIdx)
                words.removeAt(words.lastIndex)
            }
            return
        }
        for (w in wordSet) {
            words.add(w)
            walk(seq, nextIdx)
            words.removeAt(words.lastIndex)
        }
    }

    private fun walkChoice(node: CompiledNode.Choice, seq: CompiledSeq, nextIdx: Int) {
        stack.add(seq to nextIdx)
        for (branch in node.index.all) walk(branch, 0)
        stack.removeAt(stack.lastIndex)
        if (node.optional) walk(seq, nextIdx)
    }

    private fun walkRule(rule: CompiledRule, seq: CompiledSeq, nextIdx: Int) {
        val ws = rule.wordSet
        if (ws != null) {
            walkWords(ws, seq, nextIdx)
            return
        }
        stack.add(seq to nextIdx)
        for (branch in rule.index!!.all) walk(branch, 0)
        stack.removeAt(stack.lastIndex)
    }

    private fun walkSlot(slot: CompiledSlot, seq: CompiledSeq, nextIdx: Int) {
        if (words.isNotEmpty() || requiredFirst == VoiceDictionary.NUM) {
            for (rb in slot.rangeBranches) {
                words.add(VoiceDictionary.NUM)
                val dynamicSlotId = if (rb.value == null) slot.slotId else -1
                if (rb.value != null) slotValues[slot.slotId] = rb.value
                nums.add(SymNum(rb.min, rb.max, dynamicSlotId))
                walk(seq, nextIdx)
                nums.removeAt(nums.lastIndex)
                if (rb.value != null) slotValues[slot.slotId] = null
                words.removeAt(words.lastIndex)
            }
        }
        if (slot.phrases.all.isEmpty()) return
        stack.add(seq to nextIdx)
        for (pb in slot.phrases.all) {
            slotValues[slot.slotId] = pb.value
            walk(pb.seq, 0)
            slotValues[slot.slotId] = null
        }
        stack.removeAt(stack.lastIndex)
    }
}
