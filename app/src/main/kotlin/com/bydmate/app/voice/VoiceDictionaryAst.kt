package com.bydmate.app.voice

internal const val NO_NUM = Int.MIN_VALUE
internal const val MAX_LEN_CAP = 1_000_000
internal const val STEP_FAIL = -1
internal const val STEP_COMPLEX = -2
private const val INDEX_THRESHOLD = 4

/** First-token summary of a compiled node, sequence, rule, or slot. */
internal class FirstSet(
    val words: Set<String>,
    val matchesNum: Boolean,
    val canBeEmpty: Boolean,
)

/** Compact compiled AST node for word-level matching without Cartesian expansion. */
internal sealed interface CompiledNode {
    val minLen: Int
    val maxLen: Int
    val hasSlots: Boolean

    /** Fast non-branching single-token step: returns next pos, [STEP_FAIL], or [STEP_COMPLEX]. */
    fun stepSingle(words: List<String>, nums: IntArray, pos: Int, rules: Array<CompiledRule>): Int = STEP_COMPLEX

    class Word(val text: String) : CompiledNode {
        override val minLen: Int get() = 1
        override val maxLen: Int get() = 1
        override val hasSlots: Boolean get() = false

        override fun stepSingle(words: List<String>, nums: IntArray, pos: Int, rules: Array<CompiledRule>): Int =
            if (pos < words.size && words[pos] == text) pos + 1 else STEP_FAIL
    }

    /** Matches a numeric token in [min]..[max]; writes to [slotId] when >= 0. */
    class Num(val min: Int, val max: Int, val slotId: Int) : CompiledNode {
        override val minLen: Int get() = 1
        override val maxLen: Int get() = 1
        override val hasSlots: Boolean get() = slotId >= 0

        override fun stepSingle(words: List<String>, nums: IntArray, pos: Int, rules: Array<CompiledRule>): Int = when {
            slotId >= 0 -> STEP_COMPLEX
            pos < words.size && nums[pos] in min..max -> pos + 1
            else -> STEP_FAIL
        }
    }

    /** Fast path for a choice of single non-numeric words (e.g. verb lists, prepositions). */
    class WordSet(val words: Set<String>, val optional: Boolean) : CompiledNode {
        override val minLen: Int get() = if (optional) 0 else 1
        override val maxLen: Int get() = 1
        override val hasSlots: Boolean get() = false

        override fun stepSingle(words: List<String>, nums: IntArray, pos: Int, rules: Array<CompiledRule>): Int = when {
            optional -> STEP_COMPLEX
            pos < words.size && words[pos] in this.words -> pos + 1
            else -> STEP_FAIL
        }
    }

    class Choice(
        val index: DispatchIndex<CompiledSeq>,
        val optional: Boolean,
        override val minLen: Int,
        override val maxLen: Int,
        override val hasSlots: Boolean,
    ) : CompiledNode

    class RuleRef(
        val ruleId: Int,
        override val minLen: Int,
        override val maxLen: Int,
        override val hasSlots: Boolean,
    ) : CompiledNode {
        override fun stepSingle(words: List<String>, nums: IntArray, pos: Int, rules: Array<CompiledRule>): Int {
            val ws = rules[ruleId].wordSet ?: return STEP_COMPLEX
            return if (pos < words.size && words[pos] in ws) pos + 1 else STEP_FAIL
        }
    }

    class SlotRef(
        val slotId: Int,
        override val minLen: Int,
        override val maxLen: Int,
    ) : CompiledNode {
        override val hasSlots: Boolean get() = true
    }
}

/** A sequence of compiled nodes with precomputed suffix length bounds for early pruning. */
internal class CompiledSeq(
    val nodes: Array<CompiledNode>,
    val suffixMin: IntArray,
    val suffixMax: IntArray,
    val hasSlots: Boolean,
) {
    val minLen: Int get() = suffixMin[0]
    val maxLen: Int get() = suffixMax[0]

    companion object {
        fun of(nodes: Array<CompiledNode>): CompiledSeq {
            val n = nodes.size
            val sMin = IntArray(n + 1)
            val sMax = IntArray(n + 1)
            var hasSlots = false
            for (i in n - 1 downTo 0) {
                val node = nodes[i]
                if (node.hasSlots) hasSlots = true
                sMin[i] = (sMin[i + 1] + node.minLen).coerceAtMost(MAX_LEN_CAP)
                sMax[i] = (sMax[i + 1] + node.maxLen).coerceAtMost(MAX_LEN_CAP)
            }
            return CompiledSeq(nodes, sMin, sMax, hasSlots)
        }
    }
}

/** First-token index over branch alternatives for a choice, rule, or slot phrase list. */
internal class DispatchIndex<T>(
    val all: List<T>,
    val byWord: Map<String, List<T>>?,
    val byNum: List<T>,
    val nullable: List<T>,
) {
    fun candidatesAt(words: List<String>, nums: IntArray, pos: Int): List<T> {
        val map = byWord ?: return all
        if (pos >= words.size) return emptyList()
        return if (nums[pos] != NO_NUM) byNum else map[words[pos]].orEmpty()
    }

    companion object {
        fun <T> empty(): DispatchIndex<T> = DispatchIndex(emptyList(), null, emptyList(), emptyList())

        fun <T> build(branches: List<Pair<T, FirstSet>>): DispatchIndex<T> {
            val all = branches.map { it.first }
            if (branches.size < INDEX_THRESHOLD) {
                return DispatchIndex(all, null, emptyList(), emptyList())
            }
            val wordMap = HashMap<String, ArrayList<T>>()
            val numList = ArrayList<T>()
            val nullList = ArrayList<T>()
            for ((item, fs) in branches) {
                if (fs.canBeEmpty) {
                    nullList.add(item)
                } else {
                    for (w in fs.words) wordMap.getOrPut(w) { ArrayList() }.add(item)
                    if (fs.matchesNum) numList.add(item)
                }
            }
            return DispatchIndex(all, wordMap, numList, nullList)
        }
    }
}

internal class CompiledRule(
    val wordSet: Set<String>?,
    val index: DispatchIndex<CompiledSeq>?,
)

internal sealed interface CompiledSlotBranch {
    val value: String?

    /** Numeric range branch; [value] is null for `range` slots (meaning use the spoken number). */
    class Range(val min: Int, val max: Int, override val value: String?) : CompiledSlotBranch

    /** Phrase branch inside a `list` slot. */
    class Phrase(val seq: CompiledSeq, override val value: String) : CompiledSlotBranch
}

internal class CompiledSlot(
    val slotId: Int,
    val singleRange: IntRange?,
    val rangeBranches: Array<CompiledSlotBranch.Range>,
    val phrases: DispatchIndex<CompiledSlotBranch.Phrase>,
) {
    companion object {
        private val EMPTY_RANGES = emptyArray<CompiledSlotBranch.Range>()

        fun build(
            slotId: Int,
            ranges: List<CompiledSlotBranch.Range>,
            phrases: List<Pair<CompiledSlotBranch.Phrase, FirstSet>>,
        ): CompiledSlot {
            val single = if (phrases.isEmpty() && ranges.size == 1 && ranges[0].value == null) {
                ranges[0].min..ranges[0].max
            } else {
                null
            }
            val rangeArr = if (ranges.isEmpty()) EMPTY_RANGES else ranges.toTypedArray()
            val phraseIndex = if (phrases.isEmpty()) DispatchIndex.empty() else DispatchIndex.build(phrases)
            return CompiledSlot(slotId, single, rangeArr, phraseIndex)
        }
    }
}

internal class CompiledTemplate(
    val line: Int,
    val solo: Boolean,
    val options: Array<CompiledSeq>,
    val output: CompiledCommand,
)

/** One top-level alternative of a template, stored in the first-token dispatch index. */
internal class CompiledOption(
    val seq: CompiledSeq,
    val template: CompiledTemplate,
)

/** Precompiled substitution term with zero regex usage during [VoiceDictionary.match]. */
internal class CompiledTerm(
    private val literals: Array<String>,
    private val slotIds: IntArray,
    private val distinctSlotIds: IntArray,
) {
    fun fill(slotValues: Array<String?>): List<String> {
        if (slotIds.isEmpty()) return listOf(literals[0])
        var multiSlotId = -1
        var multiParts: List<String>? = null
        for (id in distinctSlotIds) {
            val value = requireNotNull(slotValues[id]) { "missing slot value for id $id" }
            if (',' in value) {
                multiSlotId = id
                multiParts = value.split(',').map { it.trim() }
                break
            }
        }
        if (multiParts == null) {
            return listOf(buildSingle(slotValues, -1, ""))
        }
        return multiParts.map { part -> buildSingle(slotValues, multiSlotId, part) }
    }

    private fun buildSingle(slotValues: Array<String?>, overrideId: Int, overrideVal: String): String {
        val sb = StringBuilder()
        sb.append(literals[0])
        for (i in slotIds.indices) {
            val id = slotIds[i]
            sb.append(if (id == overrideId) overrideVal else slotValues[id]!!)
            sb.append(literals[i + 1])
        }
        return sb.toString()
    }

    companion object {
        private val SLOT_REF = Regex("\\{([a-z0-9_]+)\\}")

        fun slotRefs(term: String): Set<String> =
            if ('{' !in term) emptySet() else SLOT_REF.findAll(term).map { it.groupValues[1] }.toSet()

        fun compile(term: String, slotIdsByName: Map<String, Int>): CompiledTerm {
            val literals = ArrayList<String>()
            val ids = ArrayList<Int>()
            val distinct = LinkedHashSet<Int>()
            var last = 0
            for (m in SLOT_REF.findAll(term)) {
                literals.add(term.substring(last, m.range.first))
                val id = slotIdsByName.getValue(m.groupValues[1])
                ids.add(id)
                distinct.add(id)
                last = m.range.last + 1
            }
            literals.add(term.substring(last))
            return CompiledTerm(
                literals = literals.toTypedArray(),
                slotIds = ids.toIntArray(),
                distinctSlotIds = distinct.toIntArray(),
            )
        }
    }
}

/** Compiled command side of a template line; precomputes [constantResult] when slot-free. */
internal sealed interface CompiledCommand {
    val constantResult: ParseResult?
    fun resolve(slotValues: Array<String?>): ParseResult

    class Constant(override val constantResult: ParseResult) : CompiledCommand {
        override fun resolve(slotValues: Array<String?>): ParseResult = constantResult
    }

    class Vol(private val payload: CompiledTerm) : CompiledCommand {
        override val constantResult: ParseResult? get() = null
        override fun resolve(slotValues: Array<String?>): ParseResult =
            ParseResult.Volume(payload.fill(slotValues).single())
    }

    class Navigate(private val shortcut: CompiledTerm, private val go: Boolean) : CompiledCommand {
        override val constantResult: ParseResult? get() = null
        override fun resolve(slotValues: Array<String?>): ParseResult =
            ParseResult.Navigate(shortcut.fill(slotValues).single(), go)
    }

    class Commands(private val terms: Array<CompiledTerm>) : CompiledCommand {
        override val constantResult: ParseResult? get() = null
        override fun resolve(slotValues: Array<String?>): ParseResult {
            if (terms.size == 1) return ParseResult.Command(terms[0].fill(slotValues))
            val out = ArrayList<String>(terms.size)
            for (term in terms) out.addAll(term.fill(slotValues))
            return ParseResult.Command(out)
        }
    }
}
