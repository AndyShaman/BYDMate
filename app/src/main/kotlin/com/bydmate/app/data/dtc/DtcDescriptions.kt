package com.bydmate.app.data.dtc

import java.io.BufferedReader
import java.io.Reader

/** What drives the car, as the manuals tell their series apart: EV, DM (plug-in hybrid) or not known. */
enum class DtcEnergy { EV, DM, UNKNOWN }

/** EXACT = the BYD manual of this model; SIMILAR = the same text in every manual that has the block and code. */
enum class DtcDescLevel { EXACT, SIMILAR }

/** [manual] = the manual id the text came from (the first one for SIMILAR), for the log. */
data class DtcDescription(val en: String, val zh: String, val level: DtcDescLevel, val manual: String? = null)

/** One `rows.tsv` line: [blockClass] null when the manual does not say which block. */
class DtcTableRow(val manual: String, val blockClass: String?, val text: DtcText)

class DtcText(val zh: String, val en: String)

/** The four tables, indexed: rows by SAE code without dash, manuals by model code in preference order. */
class DtcTables(
    val rowsByCode: Map<String, List<DtcTableRow>>,
    val manualEnergy: Map<String, String>,
    val manualsByModel: Map<Int, List<String>>,
) {
    val rowCount: Int get() = rowsByCode.values.sumOf { it.size }

    companion object {
        val EMPTY = DtcTables(emptyMap(), emptyMap(), emptyMap())
    }
}

/** Small metadata tables (`manuals.tsv`, `models.tsv` — a few KB total), safe to cache permanently. */
class DtcMetadata(
    val manualEnergy: Map<String, String>,
    val manualsByModel: Map<Int, List<String>>,
) {
    companion object {
        val EMPTY = DtcMetadata(emptyMap(), emptyMap())
    }
}

/**
 * Plain UTF-8 TSV without header, as `build_asset.py` writes them: `texts` (id, zh, en),
 * `manuals` (id, energy, series), `rows` (manual, class, code7, text id), `models` (autotype,
 * manual ids). A line that does not fit (fields missing, unknown text id, not a number) is skipped.
 */
object DtcTablesLoader {
    private const val TEXT_FIELDS = 3
    private const val MANUAL_FIELDS = 2
    private const val ROW_FIELDS = 4
    private const val MODEL_FIELDS = 2
    private const val STREAM_BUF_CHARS = 65_536
    private const val META_BUF_CHARS = 4_096

    fun parse(texts: Reader, manuals: Reader, rows: Reader, models: Reader): DtcTables {
        val textById = HashMap<String, DtcText>()
        lines(texts) { f -> if (f.size >= TEXT_FIELDS) textById[f[0]] = DtcText(f[1], f[2]) }

        val energy = HashMap<String, String>()
        lines(manuals) { f -> if (f.size >= MANUAL_FIELDS) energy[f[0]] = f[1] }

        // Manual ids and classes repeat over 100k rows: one String instance each.
        val names = HashMap<String, String>()
        val byCode = HashMap<String, MutableList<DtcTableRow>>()
        lines(rows) { f ->
            if (f.size < ROW_FIELDS || f[2].isEmpty()) return@lines
            val text = textById[f[3]] ?: return@lines
            val manual = names.getOrPut(f[0]) { f[0] }
            val cls = f[1].ifEmpty { null }?.let { names.getOrPut(it) { it } }
            byCode.getOrPut(f[2]) { ArrayList(1) } += DtcTableRow(manual, cls, text)
        }

        val byModel = HashMap<Int, List<String>>()
        lines(models) { f ->
            if (f.size < MODEL_FIELDS) return@lines
            val model = f[0].toIntOrNull() ?: return@lines
            byModel[model] = f[1].split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
        return DtcTables(byCode, energy, byModel)
    }

    /** Parses only the small `manuals.tsv` and `models.tsv` metadata tables using zero-split scanning. */
    fun parseMetadata(manuals: Reader, models: Reader): DtcMetadata {
        val energy = HashMap<String, String>()
        val buf = CharArray(META_BUF_CHARS)
        scanTsvLines(manuals, buf) { b, start, end ->
            val t1 = indexOfTab(b, start, end)
            if (t1 < 0) return@scanTsvLines
            val t2 = indexOfTab(b, t1 + 1, end)
            val id = String(b, start, t1 - start)
            val kindEnd = if (t2 >= 0) t2 else end
            energy[id] = String(b, t1 + 1, kindEnd - (t1 + 1))
        }

        val byModel = HashMap<Int, List<String>>()
        scanTsvLines(models, buf) { b, start, end ->
            val t1 = indexOfTab(b, start, end)
            if (t1 < 0) return@scanTsvLines
            val t2 = indexOfTab(b, t1 + 1, end)
            val model = parseIntSlice(b, start, t1) ?: return@scanTsvLines
            val listEnd = if (t2 >= 0) t2 else end
            byModel[model] = splitCsvTrimmed(b, t1 + 1, listEnd)
        }
        return DtcMetadata(energy, byModel)
    }

    /**
     * Streams `rows.tsv` and (only when rows match) `texts.tsv` using a reusable char buffer and
     * zero-split tab scanning, materializing only rows whose `code7` is in [wantedCodes] and only
     * the `DtcText` entries those rows reference.
     */
    fun parseFiltered(
        metadata: DtcMetadata,
        rows: Reader,
        openTexts: () -> Reader,
        wantedCodes: Set<String>,
    ): DtcTables {
        if (wantedCodes.isEmpty()) return DtcTables(emptyMap(), metadata.manualEnergy, metadata.manualsByModel)

        val codeMatcher = FastStringMatcher(wantedCodes)
        val names = HashMap<String, String>()
        val pending = ArrayList<PendingRow>()
        val wantedTextIds = HashSet<String>()
        val buf = CharArray(STREAM_BUF_CHARS)

        scanTsvLines(rows, buf) { b, start, end ->
            val t1 = indexOfTab(b, start, end)
            if (t1 < 0) return@scanTsvLines
            val t2 = indexOfTab(b, t1 + 1, end)
            if (t2 < 0) return@scanTsvLines
            val t3 = indexOfTab(b, t2 + 1, end)
            if (t3 < 0) return@scanTsvLines
            val code7 = codeMatcher.match(b, t2 + 1, t3) ?: return@scanTsvLines
            recordMatchedRow(b, start, t1, t2, t3, end, code7, names, wantedTextIds, pending)
        }

        if (pending.isEmpty()) return DtcTables(emptyMap(), metadata.manualEnergy, metadata.manualsByModel)

        val textById = parseFilteredTexts(openTexts, wantedTextIds, buf)
        val byCode = HashMap<String, MutableList<DtcTableRow>>(wantedCodes.size * 2)
        for (row in pending) {
            val text = textById[row.textId] ?: continue
            byCode.getOrPut(row.code7) { ArrayList(1) } += DtcTableRow(row.manual, row.blockClass, text)
        }
        return DtcTables(byCode, metadata.manualEnergy, metadata.manualsByModel)
    }

    private fun parseFilteredTexts(
        openTexts: () -> Reader,
        wantedTextIds: Set<String>,
        buf: CharArray,
    ): Map<String, DtcText> {
        val idMatcher = FastStringMatcher(wantedTextIds)
        val textById = HashMap<String, DtcText>(wantedTextIds.size * 2)
        openTexts().use { reader ->
            scanTsvLines(reader, buf) { b, start, end ->
                val t1 = indexOfTab(b, start, end)
                if (t1 < 0) return@scanTsvLines
                val id = idMatcher.match(b, start, t1) ?: return@scanTsvLines
                recordMatchedText(b, t1, end, id, textById)
            }
        }
        return textById
    }

    private inline fun lines(reader: Reader, each: (List<String>) -> Unit) {
        BufferedReader(reader).useLines { seq ->
            seq.forEach { line -> if (line.isNotBlank()) each(line.trimEnd('\r').split('\t')) }
        }
    }
}

private class PendingRow(
    val manual: String,
    val blockClass: String?,
    val code7: String,
    val textId: String,
)

@Suppress("LongParameterList") // cold match-recording helper kept out of the hot scan loop
private fun recordMatchedRow(
    b: CharArray,
    start: Int,
    t1: Int,
    t2: Int,
    t3: Int,
    end: Int,
    code7: String,
    names: HashMap<String, String>,
    wantedTextIds: HashSet<String>,
    pending: ArrayList<PendingRow>,
) {
    val t4 = indexOfTab(b, t3 + 1, end)
    val textIdEnd = if (t4 >= 0) t4 else end
    val rawManual = String(b, start, t1 - start)
    val manual = names.getOrPut(rawManual) { rawManual }
    val cls = if (t2 > t1 + 1) {
        val rawCls = String(b, t1 + 1, t2 - (t1 + 1))
        names.getOrPut(rawCls) { rawCls }
    } else {
        null
    }
    val rawTextId = String(b, t3 + 1, textIdEnd - (t3 + 1))
    val textId = names.getOrPut(rawTextId) { rawTextId }
    wantedTextIds.add(textId)
    pending.add(PendingRow(manual, cls, code7, textId))
}

private fun recordMatchedText(
    b: CharArray,
    t1: Int,
    end: Int,
    id: String,
    textById: HashMap<String, DtcText>,
) {
    val t2 = indexOfTab(b, t1 + 1, end)
    if (t2 < 0) return
    val t3 = indexOfTab(b, t2 + 1, end)
    val enEnd = if (t3 >= 0) t3 else end
    val zh = String(b, t1 + 1, t2 - (t1 + 1))
    val en = String(b, t2 + 1, enEnd - (t2 + 1))
    textById[id] = DtcText(zh, en)
}

private fun indexOfTab(buf: CharArray, from: Int, end: Int): Int {
    var i = from
    while (i < end) {
        if (buf[i] == '\t') return i
        i++
    }
    return -1
}

private fun isNotBlankSlice(buf: CharArray, start: Int, end: Int): Boolean {
    if (start >= end) return false
    if (buf[start] > ' ') return true
    var i = start
    while (i < end) {
        if (!buf[i].isWhitespace()) return true
        i++
    }
    return false
}

private fun parseIntSlice(buf: CharArray, start: Int, end: Int): Int? {
    if (start >= end) return null
    return String(buf, start, end - start).toIntOrNull()
}

private fun splitCsvTrimmed(buf: CharArray, start: Int, end: Int): List<String> {
    val out = ArrayList<String>(4)
    var segStart = start
    var i = start
    while (i <= end) {
        if (i == end || buf[i] == ',') {
            var a = segStart
            var b = i
            while (a < b && buf[a].isWhitespace()) a++
            while (b > a && buf[b - 1].isWhitespace()) b--
            if (b > a) out.add(String(buf, a, b - a))
            segStart = i + 1
        }
        i++
    }
    return out
}

private fun interface TsvLineConsumer {
    fun onLine(buf: CharArray, start: Int, end: Int)
}

/**
 * Single non-inlined streaming line scanner shared by metadata, rows, and texts: avoids duplicating
 * bytecode across call sites so HotSpot C1/C2 compiles the hot char loop immediately.
 */
private fun scanTsvLines(
    reader: Reader,
    initialBuf: CharArray,
    consumer: TsvLineConsumer,
) {
    var buf = initialBuf
    var limit = 0
    var prevWasCr = false
    while (true) {
        val read = reader.read(buf, limit, buf.size - limit)
        if (read < 0) break
        limit += read
        val packed = drainChunkLines(buf, limit, prevWasCr, consumer)
        val lineStart = packed and 0x7FFF_FFFF
        prevWasCr = packed < 0
        val remaining = limit - lineStart
        if (remaining == buf.size) {
            buf = buf.copyOf(buf.size * 2)
        } else if (remaining > 0 && lineStart > 0) {
            System.arraycopy(buf, lineStart, buf, 0, remaining)
        }
        limit = remaining
    }
    if (limit > 0 && isNotBlankSlice(buf, 0, limit)) {
        consumer.onLine(buf, 0, limit)
    }
}

/** Scans [buf] in `0 until limit`, returning `lineStart` with sign bit set when ending on `\r`. */
private fun drainChunkLines(
    buf: CharArray,
    limit: Int,
    initialPrevWasCr: Boolean,
    consumer: TsvLineConsumer,
): Int {
    var lineStart = 0
    var pos = 0
    var prevWasCr = initialPrevWasCr
    while (pos < limit) {
        val c = buf[pos]
        if (c > '\r') {
            prevWasCr = false
            pos++
            continue
        }
        if (c == '\n' || c == '\r') {
            val skipLfAfterCr = c == '\n' && prevWasCr
            if (!skipLfAfterCr && isNotBlankSlice(buf, lineStart, pos)) {
                consumer.onLine(buf, lineStart, pos)
            }
            prevWasCr = c == '\r'
            lineStart = pos + 1
        } else {
            prevWasCr = false
        }
        pos++
    }
    return if (prevWasCr) lineStart or Int.MIN_VALUE else lineStart
}

/** Zero-allocation hash matcher for testing a `CharArray` slice against a target `Set<String>`. */
private class FastStringMatcher(targets: Set<String>) {
    private val mask: Int
    private val buckets: Array<Any?>
    private val minLen: Int
    private val maxLen: Int
    private val firstLoMask: Long
    private val firstHiMask: Long
    private val hasNonAsciiFirst: Boolean

    init {
        var cap = 16
        while (cap < targets.size * 2) cap = cap shl 1
        mask = cap - 1
        buckets = arrayOfNulls(cap)
        var min = Int.MAX_VALUE
        var max = 0
        var lo = 0L
        var hi = 0L
        var nonAscii = false
        for (s in targets) {
            if (s.length < min) min = s.length
            if (s.length > max) max = s.length
            if (s.isNotEmpty()) {
                val c = s[0].code
                when {
                    c < 64 -> lo = lo or (1L shl c)
                    c < 128 -> hi = hi or (1L shl (c - 64))
                    else -> nonAscii = true
                }
            }
            val slot = mix(s.hashCode()) and mask
            val cur = buckets[slot]
            @Suppress("UNCHECKED_CAST")
            buckets[slot] = when (cur) {
                null -> s
                is String -> arrayOf(cur, s)
                else -> (cur as Array<String>) + s
            }
        }
        minLen = min
        maxLen = max
        firstLoMask = lo
        firstHiMask = hi
        hasNonAsciiFirst = nonAscii
    }

    fun match(buf: CharArray, start: Int, end: Int): String? {
        val len = end - start
        if (len < minLen || len > maxLen || len == 0) return null
        val first = buf[start].code
        if (!matchesFirstChar(first)) return null
        var h = 0
        var i = start
        while (i < end) {
            h = 31 * h + buf[i].code
            i++
        }
        val entry = buckets[mix(h) and mask] ?: return null
        if (entry is String) {
            return if (equalsSlice(entry, buf, start, len)) entry else null
        }
        @Suppress("UNCHECKED_CAST")
        val arr = entry as Array<String>
        for (candidate in arr) {
            if (equalsSlice(candidate, buf, start, len)) return candidate
        }
        return null
    }

    private fun matchesFirstChar(first: Int): Boolean = when {
        first < 64 -> (firstLoMask and (1L shl first)) != 0L
        first < 128 -> (firstHiMask and (1L shl (first - 64))) != 0L
        else -> hasNonAsciiFirst
    }

    private fun equalsSlice(s: String, buf: CharArray, start: Int, len: Int): Boolean {
        if (s.length != len) return false
        var i = 0
        while (i < len) {
            if (s[i] != buf[start + i]) return false
            i++
        }
        return true
    }

    private fun mix(h: Int): Int = h xor (h ushr 16)
}

/**
 * Description of a found code by (car model + block class + code). EXACT: the first manual of
 * the model (after the energy filter) that has the code in this block class (any block when the
 * class is unknown); one distinct text or nothing. SIMILAR: a known class only, all
 * manuals, every English text the same. Never picks one of two differing texts.
 */
class DtcDescriptions(private val tables: DtcTables) {

    fun lookup(autoType: Int?, energy: DtcEnergy, blockClass: String?, code7: String): DtcDescription? {
        val rows = tables.rowsByCode[code7] ?: return null
        exact(autoType, energy, blockClass, rows)?.let { return it }
        return similar(blockClass, rows)
    }

    private fun exact(autoType: Int?, energy: DtcEnergy, blockClass: String?, rows: List<DtcTableRow>): DtcDescription? {
        val manuals = autoType?.let { tables.manualsByModel[it] } ?: return null
        val inBlock = rows.filter { blockClass == null || it.blockClass == blockClass }
        val manual = manuals.filter { fits(it, energy) }.firstOrNull { m -> inBlock.any { it.manual == m } } ?: return null
        val texts = inBlock.filter { it.manual == manual }.map { it.text }.distinct()
        val text = texts.singleOrNull() ?: return null
        return DtcDescription(text.en.trim(), text.zh.trim(), DtcDescLevel.EXACT, manual)
    }

    private fun similar(blockClass: String?, rows: List<DtcTableRow>): DtcDescription? {
        if (blockClass == null) return null
        val same = rows.filter { it.blockClass == blockClass }
        val first = same.firstOrNull() ?: return null
        val en = first.text.en.trim()
        if (same.any { !it.text.en.trim().equals(en, ignoreCase = true) }) return null
        return DtcDescription(en, first.text.zh.trim(), DtcDescLevel.SIMILAR, first.manual)
    }

    /** A manual of the other energy is dropped; `?` and an unknown car keep everything. */
    private fun fits(manual: String, energy: DtcEnergy): Boolean {
        val of = tables.manualEnergy[manual] ?: return true
        return when (energy) {
            DtcEnergy.UNKNOWN -> true
            DtcEnergy.EV -> of == "EV" || of == "?"
            DtcEnergy.DM -> of == "DM" || of == "?"
        }
    }
}
