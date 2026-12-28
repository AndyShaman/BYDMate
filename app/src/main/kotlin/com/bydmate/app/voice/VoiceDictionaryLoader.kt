package com.bydmate.app.voice

/** One element of template syntax. */
internal sealed interface Node {
    data class Word(val text: String) : Node
    data class Rule(val name: String) : Node
    data class Slot(val name: String) : Node
    data class Choice(val options: List<List<Node>>, val optional: Boolean) : Node
}

/** One way a `list` or `range` slot is filled: its phrases and number ranges, and the value they
 *  give the slot (null for a `range`, whose value is the number said). */
private class SlotGroup(val value: String?, val phrases: List<List<Node>>, val ranges: List<IntRange>)

private val NAME = Regex("[a-z0-9_]+")

private class TemplateLine(
    val options: List<List<Node>>,
    val line: Int,
    val solo: Boolean,
    val output: CommandExpr,
)

private class SlotSummary(val may: Set<String>, val must: Set<String>) {
    companion object {
        val EMPTY = SlotSummary(emptySet(), emptySet())
    }
}

private class NodeMeta(val node: CompiledNode, val first: FirstSet, val slots: SlotSummary)

private class SeqMeta(val seq: CompiledSeq, val first: FirstSet, val slots: SlotSummary)

private class RuleMeta(
    val ruleId: Int,
    val minLen: Int,
    val maxLen: Int,
    val hasSlots: Boolean,
    val first: FirstSet,
    val slots: SlotSummary,
)

private class SlotMeta(
    val slotId: Int,
    val minLen: Int,
    val maxLen: Int,
    val first: FirstSet,
    val slots: SlotSummary,
)

/** Reads the dictionary text (format in the resource header) and compiles it into a compact AST
 *  plus first-token dispatch index without Cartesian phrase expansion. */
internal class VoiceDictionaryLoader(
    text: String,
    private val pack: VoiceLangPack = VoiceLangPack.RU,
) {

    private val rules = HashMap<String, List<List<Node>>>()
    private val slots = HashMap<String, List<SlotGroup>>()
    private val templates = ArrayList<TemplateLine>()

    init {
        logicalLines(text).forEach { (line, body) -> readLine(body, "line $line", line) }
    }

    fun build(): VoiceDictionary = AstCompiler(rules, slots, templates).build()

    private fun readLine(body: String, where: String, line: Int) {
        val head = body.substringBefore(' ')
        if (head !in DEFINITION_HEADS) {
            val solo = head == "solo"
            val template = if (solo) body.substringAfter(' ') else body
            val arrow = template.indexOf("=>")
            require(arrow > 0) { "$where: no \"=>\" in \"$body\"" }
            val output = CommandExpr.parse(template.substring(arrow + 2).trim())
            val options = SyntaxReader(template.substring(0, arrow), where, pack).read()
            templates.add(TemplateLine(options, line, solo, output))
            return
        }
        val name = body.substringAfter(' ').substringBefore(':').trim()
        require(NAME.matches(name) && ':' in body) { "$where: bad definition \"$body\"" }
        require(name !in rules && name !in slots) { "$where: \"$name\" defined twice" }
        val rest = body.substringAfter(':').trim()
        when (head) {
            "rule" -> rules[name] = SyntaxReader(rest, where, pack).read()
            "range" -> slots[name] = listOf(SlotGroup(null, emptyList(), listOf(range(rest, where))))
            else -> slots[name] = splitTop(rest, ';').map { readGroup(it, where) }
        }
    }

    private fun readGroup(group: String, where: String): SlotGroup {
        val arrow = group.indexOf("=>")
        require(arrow > 0) { "$where: no \"=>\" in list group \"$group\"" }
        val value = group.substring(arrow + 2).trim()
        require(value.isNotEmpty() && value.none(Char::isWhitespace)) { "$where: bad list value \"$value\"" }
        val forms = splitTop(group.substring(0, arrow), '|').map { it.trim() }
        val (ranges, phrases) = forms.partition { ".." in it && RANGE.matches(it) }
        return SlotGroup(value, phrases.flatMap { SyntaxReader(it, where, pack).read() }, ranges.map { range(it, where) })
    }

    private companion object {
        val DEFINITION_HEADS = setOf("rule", "list", "range")
        val RANGE = Regex("(\\d+)\\.\\.(\\d+)")

        fun range(text: String, where: String): IntRange {
            val m = requireNotNull(RANGE.matchEntire(text.trim())) { "$where: bad range \"$text\"" }
            val lo = m.groupValues[1].toInt()
            val hi = m.groupValues[2].toInt()
            require(lo <= hi) { "$where: reversed range \"$text\"" }
            return lo..hi
        }

        /** [text] split at [sep] outside (), [] and {}; "=>" and <rule> never hold a separator. */
        fun splitTop(text: String, sep: Char): List<String> {
            val out = ArrayList<String>()
            var depth = 0
            var start = 0
            text.forEachIndexed { i, c ->
                when (c) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> depth--
                    sep -> if (depth == 0) { out.add(text.substring(start, i)); start = i + 1 }
                }
            }
            out.add(text.substring(start))
            return out
        }

        /** Lines without comments; a line starting with whitespace continues the previous one. */
        fun logicalLines(text: String): List<Pair<Int, String>> {
            val out = ArrayList<Pair<Int, String>>()
            text.lines().forEachIndexed { i, raw ->
                val line = raw.substringBefore('#')
                when {
                    line.isBlank() -> Unit
                    line.first().isWhitespace() && out.isNotEmpty() ->
                        out[out.lastIndex] = out.last().let { it.first to it.second + " " + line.trim() }
                    else -> out.add(i + 1 to line.trim())
                }
            }
            return out
        }
    }
}

/** Compiles parsed template/rule/slot syntax into indexed AST nodes with O(AST) static validation. */
private class AstCompiler(
    private val rules: Map<String, List<List<Node>>>,
    private val slots: Map<String, List<SlotGroup>>,
    private val templates: List<TemplateLine>,
) {
    private val compiledRulesMeta = HashMap<String, RuleMeta>()
    private val compiledSlotsMeta = HashMap<String, SlotMeta>()
    private val compiledRules = ArrayList<CompiledRule>()
    private val compiledSlots = ArrayList<CompiledSlot>()
    private val slotIdsByName = HashMap<String, Int>()
    private val visiting = HashSet<String>()
    private val validator = CommandValidator(rules, slots)

    fun build(): VoiceDictionary {
        val compiledTemplates = ArrayList<CompiledTemplate>(templates.size)
        val wordIndex = HashMap<String, ArrayList<CompiledOption>>()
        val numOptions = ArrayList<CompiledOption>()

        for (t in templates) {
            val where = "line ${t.line}"
            val seqMetas = t.options.map { compileSeq(it) }
            for (i in seqMetas.indices) {
                val meta = seqMetas[i]
                require(!meta.first.canBeEmpty) { "$where: a phrase with no words" }
                validator.validate(t.output, t.options[i], meta.slots.must, where)
            }
            val compiledTemplate = CompiledTemplate(
                line = t.line,
                solo = t.solo,
                options = Array(seqMetas.size) { seqMetas[it].seq },
                output = validator.compile(t.output, slotIdsByName),
            )
            compiledTemplates.add(compiledTemplate)
            indexTemplateOptions(seqMetas, compiledTemplate, wordIndex, numOptions)
        }

        val unused = rules.keys.filterNot { it in compiledRulesMeta } +
            slots.keys.filterNot { it in compiledSlotsMeta }
        require(unused.isEmpty()) { "defined but never used: $unused" }

        val byFirstWord = HashMap<String, Array<CompiledOption>>(wordIndex.size * 2)
        for ((w, list) in wordIndex) byFirstWord[w] = list.toTypedArray()

        return VoiceDictionary(
            byFirstWord = byFirstWord,
            numStartOptions = numOptions.toTypedArray(),
            templates = compiledTemplates.toTypedArray(),
            rules = compiledRules.toTypedArray(),
            slots = compiledSlots.toTypedArray(),
        )
    }

    private fun indexTemplateOptions(
        seqMetas: List<SeqMeta>,
        template: CompiledTemplate,
        wordIndex: HashMap<String, ArrayList<CompiledOption>>,
        numOptions: ArrayList<CompiledOption>,
    ) {
        for (meta in seqMetas) {
            val opt = CompiledOption(meta.seq, template)
            for (w in meta.first.words) wordIndex.getOrPut(w) { ArrayList() }.add(opt)
            if (meta.first.matchesNum) numOptions.add(opt)
        }
    }

    private fun compileSeq(nodes: List<Node>): SeqMeta {
        val metas = nodes.map { compileNode(it) }
        val seq = CompiledSeq.of(Array(metas.size) { metas[it].node })
        if (metas.size == 1) {
            return SeqMeta(seq, metas[0].first, metas[0].slots)
        }
        val summary = mergeSeqSlots(metas)
        val first = if (!metas[0].first.canBeEmpty) metas[0].first else concatFirstSets(metas)
        return SeqMeta(seq, first, summary)
    }

    private fun compileNode(node: Node): NodeMeta = when (node) {
        is Node.Word -> compileWord(node.text)
        is Node.Rule -> compileRuleRef(node.name)
        is Node.Slot -> compileSlotRef(node.name)
        is Node.Choice -> compileChoice(node)
    }

    private fun compileWord(text: String): NodeMeta {
        val n = VoiceNormalizer.number(text)
        return if (n != null) {
            NodeMeta(
                node = CompiledNode.Num(n, n, slotId = -1),
                first = FirstSet(emptySet(), matchesNum = true, canBeEmpty = false),
                slots = SlotSummary.EMPTY,
            )
        } else {
            NodeMeta(
                node = CompiledNode.Word(text),
                first = FirstSet(setOf(text), matchesNum = false, canBeEmpty = false),
                slots = SlotSummary.EMPTY,
            )
        }
    }

    private fun compileChoice(choice: Node.Choice): NodeMeta {
        val seqMetas = choice.options.map { compileSeq(it) }
        val wordSet = extractSingleWordSet(seqMetas)
        val first = unionFirstSets(seqMetas, choice.optional)
        val summary = SlotSummary(
            may = unionSets(seqMetas.map { it.slots.may }),
            must = if (choice.optional) emptySet() else intersectSets(seqMetas.map { it.slots.must }),
        )
        if (wordSet != null) {
            return NodeMeta(CompiledNode.WordSet(wordSet, choice.optional), first, summary)
        }
        val minLen = if (choice.optional) 0 else seqMetas.minOf { it.seq.minLen }
        val maxLen = seqMetas.maxOf { it.seq.maxLen }
        val hasSlots = seqMetas.any { it.seq.hasSlots }
        val index = DispatchIndex.build(seqMetas.map { it.seq to it.first })
        return NodeMeta(CompiledNode.Choice(index, choice.optional, minLen, maxLen, hasSlots), first, summary)
    }

    private fun compileRuleRef(name: String): NodeMeta {
        val meta = compiledRulesMeta[name] ?: buildRule(name)
        return NodeMeta(
            node = CompiledNode.RuleRef(meta.ruleId, meta.minLen, meta.maxLen, meta.hasSlots),
            first = meta.first,
            slots = meta.slots,
        )
    }

    private fun buildRule(name: String): RuleMeta {
        val raw = requireNotNull(rules[name]) { "unknown rule <$name>" }
        val key = "rule:$name"
        require(visiting.add(key)) { "\"$name\" refers to itself" }
        val seqMetas = raw.map { compileSeq(it) }
        visiting.remove(key)

        val wordSet = extractSingleWordSet(seqMetas)
        val ruleId = compiledRules.size
        val compiled = if (wordSet != null) {
            CompiledRule(wordSet = wordSet, index = null)
        } else {
            CompiledRule(wordSet = null, index = DispatchIndex.build(seqMetas.map { it.seq to it.first }))
        }
        compiledRules.add(compiled)

        val meta = RuleMeta(
            ruleId = ruleId,
            minLen = seqMetas.minOf { it.seq.minLen },
            maxLen = seqMetas.maxOf { it.seq.maxLen },
            hasSlots = seqMetas.any { it.seq.hasSlots },
            first = unionFirstSets(seqMetas, optional = false),
            slots = SlotSummary(
                may = unionSets(seqMetas.map { it.slots.may }),
                must = intersectSets(seqMetas.map { it.slots.must }),
            ),
        )
        compiledRulesMeta[name] = meta
        return meta
    }

    private fun compileSlotRef(name: String): NodeMeta {
        val meta = compiledSlotsMeta[name] ?: buildSlot(name)
        return NodeMeta(
            node = CompiledNode.SlotRef(meta.slotId, meta.minLen, meta.maxLen),
            first = meta.first,
            slots = meta.slots,
        )
    }

    private fun buildSlot(name: String): SlotMeta {
        val groups = requireNotNull(slots[name]) { "unknown slot {$name}" }
        val key = "slot:$name"
        require(visiting.add(key)) { "\"$name\" refers to itself" }
        val acc = SlotBuildAcc(name)
        for (g in groups) {
            for (r in g.ranges) acc.addRange(r, g.value)
            for (rawPhrase in g.phrases) acc.addPhrase(compileSeq(rawPhrase), g.value!!)
        }
        visiting.remove(key)

        val slotId = compiledSlots.size
        slotIdsByName[name] = slotId
        compiledSlots.add(CompiledSlot.build(slotId, acc.rangeBranches, acc.phraseBranches))
        val meta = acc.toMeta(slotId)
        compiledSlotsMeta[name] = meta
        return meta
    }

    private companion object {
        fun mergeSeqSlots(metas: List<NodeMeta>): SlotSummary {
            if (metas.all { it.slots === SlotSummary.EMPTY }) return SlotSummary.EMPTY
            val may = HashSet<String>()
            val must = HashSet<String>()
            for (m in metas) {
                for (s in m.slots.may) require(may.add(s)) { "slot {$s} used twice in one phrase" }
                must.addAll(m.slots.must)
            }
            return SlotSummary(may, must)
        }

        fun concatFirstSets(metas: List<NodeMeta>): FirstSet {
            val words = HashSet<String>()
            var matchesNum = false
            var allEmpty = true
            for (m in metas) {
                words.addAll(m.first.words)
                if (m.first.matchesNum) matchesNum = true
                if (!m.first.canBeEmpty) {
                    allEmpty = false
                    break
                }
            }
            return FirstSet(words, matchesNum, allEmpty)
        }

        fun extractSingleWordSet(seqMetas: List<SeqMeta>): Set<String>? {
            val words = HashSet<String>(seqMetas.size * 2)
            for (sm in seqMetas) {
                if (sm.seq.nodes.size != 1) return null
                val w = sm.seq.nodes[0] as? CompiledNode.Word ?: return null
                words.add(w.text)
            }
            return words
        }

        fun unionFirstSets(seqMetas: List<SeqMeta>, optional: Boolean): FirstSet {
            val words = HashSet<String>()
            var matchesNum = false
            var canBeEmpty = optional
            for (sm in seqMetas) {
                words.addAll(sm.first.words)
                if (sm.first.matchesNum) matchesNum = true
                if (sm.first.canBeEmpty) canBeEmpty = true
            }
            return FirstSet(words, matchesNum, canBeEmpty)
        }

        fun unionSets(sets: List<Set<String>>): Set<String> {
            val out = HashSet<String>()
            for (s in sets) out.addAll(s)
            return out
        }

        fun intersectSets(sets: List<Set<String>>): Set<String> {
            if (sets.isEmpty()) return emptySet()
            var acc = sets[0]
            for (i in 1 until sets.size) {
                if (acc.isEmpty()) return emptySet()
                acc = acc.intersect(sets[i])
            }
            return acc
        }
    }
}

private class SlotBuildAcc(private val name: String) {
    val rangeBranches = ArrayList<CompiledSlotBranch.Range>()
    val phraseBranches = ArrayList<Pair<CompiledSlotBranch.Phrase, FirstSet>>()
    private val words = HashSet<String>()
    private var matchesNum = false
    private var canBeEmpty = false
    private var minLen = MAX_LEN_CAP
    private var maxLen = 0
    private val may = HashSet<String>().apply { add(name) }
    private var nestedMust: Set<String>? = null

    fun addRange(r: IntRange, value: String?) {
        rangeBranches.add(CompiledSlotBranch.Range(r.first, r.last, value))
        matchesNum = true
        minLen = minOf(minLen, 1)
        maxLen = maxOf(maxLen, 1)
        nestedMust = emptySet()
    }

    fun addPhrase(sm: SeqMeta, value: String) {
        val singleNum = singlePlainNum(sm.seq)
        if (singleNum != null) {
            rangeBranches.add(CompiledSlotBranch.Range(singleNum.min, singleNum.max, value))
        } else {
            phraseBranches.add(CompiledSlotBranch.Phrase(sm.seq, value) to sm.first)
        }
        words.addAll(sm.first.words)
        matchesNum = matchesNum || sm.first.matchesNum
        canBeEmpty = canBeEmpty || sm.first.canBeEmpty
        minLen = minOf(minLen, sm.seq.minLen)
        maxLen = maxOf(maxLen, sm.seq.maxLen)
        may.addAll(sm.slots.may)
        nestedMust = nestedMust?.intersect(sm.slots.must) ?: sm.slots.must
    }

    fun toMeta(slotId: Int): SlotMeta {
        val must = HashSet<String>().apply {
            add(name)
            nestedMust?.let(::addAll)
        }
        return SlotMeta(slotId, minLen, maxLen, FirstSet(words, matchesNum, canBeEmpty), SlotSummary(may, must))
    }

    private fun singlePlainNum(seq: CompiledSeq): CompiledNode.Num? {
        if (seq.nodes.size != 1) return null
        val node = seq.nodes[0] as? CompiledNode.Num ?: return null
        return if (node.slotId < 0) node else null
    }
}

/** Validates command-side slot references and multi-valued fan-out rules in O(AST). */
private class CommandValidator(
    private val rules: Map<String, List<List<Node>>>,
    private val slots: Map<String, List<SlotGroup>>,
) {
    fun validate(output: CommandExpr, optionNodes: List<Node>, mustSlots: Set<String>, where: String) {
        when (output) {
            is CommandExpr.Vol -> validateSingleTerm(output.payload, optionNodes, mustSlots, where)
            is CommandExpr.Navigate -> validateSingleTerm(output.shortcut, optionNodes, mustSlots, where)
            is CommandExpr.Commands -> {
                for (term in output.terms) {
                    val refs = CompiledTerm.slotRefs(term)
                    for (ref in refs) require(ref in mustSlots) { "$where: {$ref} has no value in \"$term\"" }
                    if (refs.size > 1) {
                        require(maxMultiInSeq(optionNodes, refs) <= 1) {
                            "$where: more than one multi-valued slot in \"$term\""
                        }
                    }
                }
            }
            is CommandExpr.Temp, is CommandExpr.Ask, CommandExpr.Music, CommandExpr.OpenNavigator -> Unit
        }
    }

    fun compile(expr: CommandExpr, slotIdsByName: Map<String, Int>): CompiledCommand = when (expr) {
        is CommandExpr.Temp -> CompiledCommand.Constant(ParseResult.RelativeTemp(expr.sign))
        is CommandExpr.Ask -> CompiledCommand.Constant(ParseResult.Ask(expr.question))
        CommandExpr.Music -> CompiledCommand.Constant(ParseResult.Music)
        CommandExpr.OpenNavigator -> CompiledCommand.Constant(ParseResult.OpenNavigator)
        is CommandExpr.Vol -> compileVol(expr.payload, slotIdsByName)
        is CommandExpr.Navigate -> compileNavigate(expr.shortcut, expr.go, slotIdsByName)
        is CommandExpr.Commands -> compileCommands(expr.terms, slotIdsByName)
    }

    private fun compileVol(payload: String, slotIds: Map<String, Int>): CompiledCommand =
        if (CompiledTerm.slotRefs(payload).isEmpty()) {
            CompiledCommand.Constant(ParseResult.Volume(payload))
        } else {
            CompiledCommand.Vol(CompiledTerm.compile(payload, slotIds))
        }

    private fun compileNavigate(shortcut: String, go: Boolean, slotIds: Map<String, Int>): CompiledCommand =
        if (CompiledTerm.slotRefs(shortcut).isEmpty()) {
            CompiledCommand.Constant(ParseResult.Navigate(shortcut, go))
        } else {
            CompiledCommand.Navigate(CompiledTerm.compile(shortcut, slotIds), go)
        }

    private fun compileCommands(terms: List<String>, slotIds: Map<String, Int>): CompiledCommand =
        if (terms.all { CompiledTerm.slotRefs(it).isEmpty() }) {
            CompiledCommand.Constant(ParseResult.Command(terms))
        } else {
            CompiledCommand.Commands(Array(terms.size) { CompiledTerm.compile(terms[it], slotIds) })
        }

    private fun validateSingleTerm(term: String, optionNodes: List<Node>, mustSlots: Set<String>, where: String) {
        val refs = CompiledTerm.slotRefs(term)
        for (ref in refs) require(ref in mustSlots) { "$where: {$ref} has no value in \"$term\"" }
        if (refs.isNotEmpty()) {
            require(maxMultiInSeq(optionNodes, refs) == 0) { "$where: multi-valued slot in \"$term\"" }
        }
    }

    private fun maxMultiInSeq(nodes: List<Node>, refs: Set<String>): Int =
        nodes.sumOf { maxMultiInNode(it, refs) }

    private fun maxMultiInNode(node: Node, refs: Set<String>): Int = when (node) {
        is Node.Word -> 0
        is Node.Choice -> node.options.maxOfOrNull { maxMultiInSeq(it, refs) } ?: 0
        is Node.Rule -> rules.getValue(node.name).maxOfOrNull { maxMultiInSeq(it, refs) } ?: 0
        is Node.Slot -> slots.getValue(node.name).maxOfOrNull { g ->
            val selfMulti = if (node.name in refs && g.value != null && ',' in g.value) 1 else 0
            val nested = g.phrases.maxOfOrNull { maxMultiInSeq(it, refs) } ?: 0
            selfMulti + nested
        } ?: 0
    }
}

/** Reads template syntax: words, <rule>, {slot}, [optional part], (a|b) choice, top-level a|b. */
private class SyntaxReader(
    private val text: String,
    private val where: String,
    private val pack: VoiceLangPack,
) {
    private var i = 0

    fun read(): List<List<Node>> = alternatives(null)

    private fun alternatives(close: Char?): List<List<Node>> {
        val options = ArrayList<List<Node>>()
        var seq = ArrayList<Node>()
        val words = StringBuilder()
        while (true) {
            val c = text.getOrNull(i)
            // A bare "}" or ">" here (one <rule>/{slot} already consumes its own closer via
            // name()) is as unbalanced as a stray ")" or "]": every one of the four must fail
            // to load, never get silently stripped by punctuation normalization later.
            if (c == null || c in "|)]}>") {
                seq.addAll(literal(words))
                words.clear()
                require(seq.isNotEmpty()) { "$where: empty choice in \"$text\"" }
                options.add(seq)
                i++
                if (c != '|') {
                    require(c == close) { "$where: unbalanced brackets in \"$text\"" }
                    return options
                }
                seq = ArrayList()
            } else if (c in "([<{") {
                seq.addAll(literal(words))
                words.clear()
                i++
                seq.add(element(c))
            } else {
                words.append(c)
                i++
            }
        }
    }

    private fun element(open: Char): Node = when (open) {
        '(' -> Node.Choice(alternatives(')'), optional = false)
        '[' -> Node.Choice(alternatives(']'), optional = true)
        '<' -> Node.Rule(name('>'))
        else -> Node.Slot(name('}'))
    }

    private fun name(close: Char): String {
        val end = text.indexOf(close, i)
        require(end > i) { "$where: unclosed name in \"$text\"" }
        val name = text.substring(i, end)
        require(NAME.matches(name)) { "$where: bad name \"$name\"" }
        i = end + 1
        return name
    }

    /** Template words normalized like the utterance; a filler could never match, so it is an error. */
    private fun literal(words: CharSequence): List<Node> {
        if (words.isBlank()) return emptyList()
        val tokens = pack.tokens(words.toString())
        require(pack.dropFillers(tokens).size == tokens.size) { "$where: filler word in \"$words\"" }
        return pack.digits(tokens).map { Node.Word(it) }
    }
}
