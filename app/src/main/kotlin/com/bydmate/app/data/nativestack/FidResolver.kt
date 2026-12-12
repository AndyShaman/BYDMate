package com.bydmate.app.data.nativestack

import com.bydmate.app.data.autoservice.SentinelDecoder

/** autoservice READ address: which device to ask and which fid to ask for. */
data class FidAddress(val device: Int, val fid: Int)

/** What happened to one [FidEntry] when the firmware catalog was applied. */
enum class FidResolution {
    /** No catalog, no symbol, or the catalog agrees — the compiled constant is used. */
    CONST,

    /** The catalog knows the symbol under a different fid and that fid answered plausibly. */
    CATALOG,

    /** The catalog offered a different fid and it was refused — the constant stays. */
    REJECTED,
}

/** One line of the resolution, kept for the diagnostic dump. */
data class FidResolutionNote(
    val field: String,
    val symbol: String?,
    val constant: FidAddress,
    val used: FidAddress,
    /** Address the catalog pointed at, null when there was nothing to consider. */
    val candidate: FidAddress?,
    val outcome: FidResolution,
    /** Rendered probe reading, null when no probe was needed. */
    val probe: String? = null,
    /** Why a candidate was refused, null otherwise. */
    val reason: String? = null,
) {
    /** `param symbol dev const→used reason` for the dump. */
    fun render(): String = buildString {
        append(field)
        append(' ')
        append(symbol ?: "(no symbol)")
        append(" dev=${constant.device}")
        if (used.device != constant.device) append("→${used.device}")
        append(" fid=${constant.fid}")
        if (used.fid != constant.fid) append("→${used.fid}")
        if (candidate != null && candidate != used) append(" catalog=${candidate.fid}")
        if (probe != null) append(" probe=$probe")
        append(' ')
        append(
            when (outcome) {
                FidResolution.CONST -> "const"
                FidResolution.CATALOG -> "catalog"
                FidResolution.REJECTED -> "rejected (${reason ?: "?"})"
            }
        )
    }
}

/**
 * Immutable result of one resolution pass: every field's READ address plus the
 * reasoning behind the ones that were not simply the constant.
 */
class ResolvedFidTable(
    private val addresses: Map<String, FidAddress>,
    val notes: List<FidResolutionNote>,
    /** `constants` before any catalog arrived, else `daemon`/`file` + fingerprint. */
    val source: String,
    /**
     * INT_SCALED scale in force per field: [FidEntry.catalogScale] where the catalog moved
     * the address and the entry declares one, the entry's own scale everywhere else.
     * Empty for a table built without it — those fields fall back to the compiled scale.
     */
    private val scales: Map<String, Double> = emptyMap(),
) {
    /** Address for [field]; throws for a name that is not in [FidMap] (a code bug). */
    fun address(field: String): FidAddress =
        addresses[field] ?: throw IllegalArgumentException("unknown fid field: $field")

    fun fid(field: String): Int = address(field).fid

    fun device(field: String): Int = address(field).device

    /** Scale the INT_SCALED decoder must use for [field] with the address in force. */
    fun scale(field: String): Double =
        scales[field] ?: FidMap.byField[field]?.scale ?: 1.0

    val catalogCount: Int get() = notes.count { it.outcome == FidResolution.CATALOG }
    val rejectedCount: Int get() = notes.count { it.outcome == FidResolution.REJECTED }
    val constCount: Int get() = notes.count { it.outcome == FidResolution.CONST }
    val noSymbolCount: Int get() = notes.count { it.symbol == null }

    fun summary(): String =
        "resolved: $constCount const, $catalogCount catalog, $rejectedCount rejected, $noSymbolCount no-symbol"
}

/** One read the resolver wants to make before trusting a catalog fid. */
data class FidProbeRequest(val device: Int, val fid: Int, val transact: Int)

/**
 * Reads candidate addresses on the live car. Returns one raw autoservice word per
 * request, in the same order; null where the read itself failed (no answer, transport
 * down) as opposed to answering a sentinel.
 */
fun interface FidProbe {
    suspend fun read(requests: List<FidProbeRequest>): List<Int?>
}

/**
 * Picks the READ address of every [FidEntry] for the car the app is running on.
 *
 * The BYD SDK computes fid values per platform at class-init time, so our Leopard 3
 * constants are wrong on most other head units while the *symbol* behind them is the
 * same everywhere. Given the firmware's own catalog, this maps each entry's symbol back
 * to the number this car uses. An entry may also name a [FidEntry.preferredSymbol] to move
 * to a more trustworthy source on the cars that expose it; the compiled address stays the
 * fallback everywhere else. Every step is conservative: anything unclear keeps the
 * constant, which is exactly today's behaviour.
 */
object FidResolver {

    /**
     * Nested SDK class prefix → `BYDAUTO_DEVICE_*` name. Uppercasing the prefix covers
     * almost all of them; the exceptions are spelled out.
     *
     * Only consulted for an entry whose fid the catalog actually moved: on Leopard 3 two
     * entries sit on a device their symbol's prefix does not name (autoWipers is a
     * `Setting.` symbol read from dev 1046, compressorW a `Power.` symbol read from dev
     * 1000), and re-deriving their device from the prefix would break a working read.
     */
    private val PREFIX_DEVICE: Map<String, String> = mapOf(
        "Ac" to "AC",
        "Adas" to "ADAS",
        "Bodywork" to "BODYWORK",
        "Charging" to "CHARGING",
        "Door" to "DOOR_LOCK",
        "Energy" to "ENERGY",
        "Engine" to "ENGINE",
        "Gb" to "GB",
        "Gearbox" to "GEARBOX",
        "Instrument" to "INSTRUMENT",
        "Light" to "LIGHT",
        "Ota" to "OTA",
        "Power" to "POWER",
        "Safety" to "SAFETY_BELT",
        "Sensor" to "SENSOR",
        "Setting" to "SETTING",
        "Speed" to "SPEED",
        "Statistic" to "STATISTIC",
        "Tyre" to "TYRE",
        "Wiper" to "WIPER",
    )

    /**
     * Physical envelope of a decoded probe reading, for the decoders whose own decode
     * step does not already enforce one (INT_PERCENT, INT_TEMP_C and INT_TEMP_C_OFS40
     * reject out-of-range values themselves).
     */
    private val INT_RANGES: Map<Decoder, IntRange> = mapOf(
        Decoder.INT_KPA to 0..600,
    )

    /**
     * Stricter probe envelope applied only to [FidEntry.preferredSymbol] candidates:
     * `Instrument.INSTRUMENT_2IN1_*_TYRE_PRESSURE` reports decibars (`24..27`) or
     * unpopulated `0` on DiLink 5.0 while DiLink 150 (#513) reports kPa (`257..262`),
     * whereas normal `Tyre` symbols always report kPa (`0..600`, including flat tyres).
     */
    private val PREFERRED_INT_RANGES: Map<Decoder, IntRange> = mapOf(
        Decoder.INT_KPA to 100..600,
    )

    private val FLOAT_RANGES: Map<Decoder, ClosedFloatingPointRange<Double>> = mapOf(
        Decoder.FLOAT_PERCENT to 0.0..100.0,
        Decoder.FLOAT_VOLT to 0.0..60.0,
    )

    /** Table that uses the compiled constant for everything — the state before a catalog arrives. */
    fun constants(entries: List<FidEntry>): ResolvedFidTable = ResolvedFidTable(
        addresses = entries.associate { it.field to FidAddress(it.device, it.fid) },
        notes = entries.map {
            val address = FidAddress(it.device, it.fid)
            FidResolutionNote(it.field, it.symbol, address, address, null, FidResolution.CONST)
        },
        source = "constants",
        scales = entries.associate { it.field to it.scale },
    )

    /**
     * Result of one resolution pass. [probeTransportDead] is true when every probe read failed
     * (including any fallback round), so the answer says nothing about the candidates.
     * [preferredTransportSilent] is true when the primary round timed out on every probe while a
     * secondary fallback round ran.
     */
    class Outcome(
        val table: ResolvedFidTable,
        val probeTransportDead: Boolean,
        val preferredTransportSilent: Boolean = false,
    )

    /**
     * Resolves [entries] against [catalog], probing the candidates through [probe].
     *
     * Rules, in order: the preferred symbol is used when the catalog knows it, otherwise the
     * entry's own symbol. No symbol / symbol absent from the catalog / catalog value equal to
     * the constant → constant, silently. A different value becomes a candidate, which is
     * dropped when it collides with another entry's address (a fid that already means
     * something else here cannot also mean this), and otherwise has to answer the probe
     * with a value that is neither a sentinel nor outside its decoder's envelope.
     *
     * [onlyWhereConstantFails] (the DM-i hybrid set, #394): the compiled address of every
     * candidate is probed as well, and the candidate is only considered when that read fails
     * (no answer or an error sentinel). A compiled address answering anything else, the words
     * an EV gives for an absent signal included, is alive and keeps the field on it, so every
     * car that reads its hybrid fids today keeps reading exactly those.
     */
    suspend fun resolve(
        entries: List<FidEntry>,
        catalog: FidCatalog,
        probe: FidProbe,
        source: String,
        onlyWhereConstantFails: Boolean = false,
    ): Outcome {
        val constant = entries.associate { it.field to FidAddress(it.device, it.fid) }
        val symbols = entries.associateTo(HashMap()) { it.field to effectiveSymbol(it, catalog) }
        val candidates = LinkedHashMap<String, FidAddress>()
        for (entry in entries) {
            val symbol = symbols.getValue(entry.field) ?: continue
            val catalogFid = catalog.fidOf(symbol) ?: continue
            val preferred = symbol == entry.preferredSymbol
            // The device of a non-preferred symbol is only re-derived when the fid moved:
            // autoWipers and compressorW read a prefix-namespace device that is not their
            // own, and re-deriving it on an unchanged fid would break a working read.
            if (!preferred && catalogFid == entry.fid) continue
            val address = FidAddress(deviceFor(entry, symbol, catalog), catalogFid)
            if (address == constant.getValue(entry.field)) continue
            candidates[entry.field] = address
        }

        // Collision guard. An address another entry already reads means something else on
        // this car, so the candidate cannot be this entry's fid. Entries that share a symbol
        // are aliases of one address by construction and never collide with each other.
        val initialAddresses = entries.associate { it.field to (candidates[it.field] ?: constant.getValue(it.field)) }
        val rejected = findCollisions(entries, candidates, initialAddresses, symbols)

        // One probe round for everything that survived the collision guard.
        val toProbe = candidates.keys.filter { it !in rejected }.map { field -> entries.first { it.field == field } }
        val preferredFields = toProbe
            .filter { symbols[it.field] == it.preferredSymbol }
            .mapTo(HashSet()) { it.field }
        val round = probeCandidates(toProbe, candidates, probe, onlyWhereConstantFails, preferredFields)
        rejected.putAll(round.rejected)

        val state = ResolutionState(
            constant = constant,
            symbols = symbols,
            candidates = candidates,
            rejected = rejected,
            probeText = HashMap(round.probeText),
        )
        val fallbackDead = resolvePreferredFallbacks(entries, catalog, probe, onlyWhereConstantFails, state)
        val transportDead = when {
            fallbackDead == null -> round.transportDead
            toProbe.isEmpty() -> fallbackDead
            else -> round.transportDead && fallbackDead
        }
        val preferredTransportSilent = fallbackDead != null && toProbe.isNotEmpty() && round.transportDead
        return Outcome(state.toTable(entries, source), transportDead, preferredTransportSilent)
    }

    private class ResolutionState(
        val constant: Map<String, FidAddress>,
        val symbols: MutableMap<String, String?>,
        val candidates: MutableMap<String, FidAddress>,
        val rejected: MutableMap<String, String>,
        val probeText: MutableMap<String, String>,
    ) {
        fun isAdopted(field: String): Boolean = field in candidates && field !in rejected

        fun finalizedAddress(field: String): FidAddress =
            if (isAdopted(field)) candidates.getValue(field) else constant.getValue(field)

        fun finalizedSymbol(entry: FidEntry): String? =
            if (isAdopted(entry.field)) symbols[entry.field] else entry.symbol

        fun fallbackCollisions(
            entries: List<FidEntry>,
            candidates: Map<String, FidAddress>,
        ): MutableMap<String, String> {
            val addresses = entries.associate { entry ->
                entry.field to (candidates[entry.field] ?: finalizedAddress(entry.field))
            }
            val effectiveSymbols = entries.associate { entry ->
                val sym = if (entry.field in candidates) entry.symbol else finalizedSymbol(entry)
                entry.field to sym
            }
            return findCollisions(entries, candidates, addresses, effectiveSymbols)
        }

        fun adoptFallback(entry: FidEntry, address: FidAddress, probe: String?) {
            candidates[entry.field] = address
            symbols[entry.field] = entry.symbol
            rejected.remove(entry.field)
            if (probe != null) probeText[entry.field] = probe else probeText.remove(entry.field)
        }

        fun toTable(entries: List<FidEntry>, source: String): ResolvedFidTable {
            val addresses = LinkedHashMap<String, FidAddress>()
            val scales = LinkedHashMap<String, Double>()
            val notes = ArrayList<FidResolutionNote>(entries.size)
            for (entry in entries) {
                val base = constant.getValue(entry.field)
                val candidate = candidates[entry.field]
                val reason = rejected[entry.field]
                val onCatalogAddress = candidate != null && reason == null
                val used = if (onCatalogAddress) candidate else base
                addresses[entry.field] = used
                scales[entry.field] =
                    if (onCatalogAddress) entry.catalogScale ?: entry.scale else entry.scale
                notes += FidResolutionNote(
                    field = entry.field,
                    symbol = symbols.getValue(entry.field),
                    constant = base,
                    used = used,
                    candidate = candidate,
                    outcome = when {
                        candidate == null -> FidResolution.CONST
                        reason == null -> FidResolution.CATALOG
                        else -> FidResolution.REJECTED
                    },
                    probe = probeText[entry.field],
                    reason = reason,
                )
            }
            notes.filter { it.outcome != FidResolution.CONST }
                .forEach { android.util.Log.i(TAG, "fid resolve: ${it.render()}") }
            return ResolvedFidTable(addresses, notes, source, scales)
        }
    }

    private fun findCollisions(
        entries: List<FidEntry>,
        candidates: Map<String, FidAddress>,
        effectiveAddresses: Map<String, FidAddress>,
        effectiveSymbols: Map<String, String?>,
    ): MutableMap<String, String> {
        val occupied = HashMap<FidAddress, MutableSet<String?>>()
        for (entry in entries) {
            val address = effectiveAddresses.getValue(entry.field)
            occupied.getOrPut(address) { HashSet() } += effectiveSymbols[entry.field]
        }
        val rejected = HashMap<String, String>()
        for ((field, address) in candidates) {
            if (occupied[address].orEmpty().any { it != effectiveSymbols[field] }) {
                rejected[field] = "collision"
            }
        }
        return rejected
    }

    /**
     * Secondary pass for entries whose [FidEntry.preferredSymbol] candidate was rejected while
     * their primary [FidEntry.symbol] moved in [catalog]. Returns the fallback round's
     * `transportDead` flag, or `null` when no fallback probes were sent.
     */
    private suspend fun resolvePreferredFallbacks(
        entries: List<FidEntry>,
        catalog: FidCatalog,
        probe: FidProbe,
        onlyWhereConstantFails: Boolean,
        state: ResolutionState,
    ): Boolean? {
        val fallbackCandidates = LinkedHashMap<String, FidAddress>()
        for (entry in entries) {
            fallbackAddressFor(entry, catalog, state)?.let { fallbackCandidates[entry.field] = it }
        }
        if (fallbackCandidates.isEmpty()) return null

        val fallbackRejected = state.fallbackCollisions(entries, fallbackCandidates)
        val toProbe = entries.filter { it.field in fallbackCandidates && it.field !in fallbackRejected }
        if (toProbe.isEmpty()) return null

        val round = probeCandidates(toProbe, fallbackCandidates, probe, onlyWhereConstantFails)
        fallbackRejected.putAll(round.rejected)

        val surviving = toProbe
            .filter { it.field !in fallbackRejected }
            .associateTo(LinkedHashMap()) { it.field to fallbackCandidates.getValue(it.field) }
        while (surviving.isNotEmpty()) {
            val collisions = state.fallbackCollisions(entries, surviving)
            if (collisions.isEmpty()) break
            surviving.keys.removeAll(collisions.keys)
        }
        for (entry in toProbe) {
            surviving[entry.field]?.let { address ->
                state.adoptFallback(entry, address, round.probeText[entry.field])
            }
        }
        return round.transportDead
    }

    private fun fallbackAddressFor(
        entry: FidEntry,
        catalog: FidCatalog,
        state: ResolutionState,
    ): FidAddress? {
        val preferred = entry.preferredSymbol ?: return null
        if (state.symbols[entry.field] != preferred || entry.field !in state.rejected) return null
        val fallbackSymbol = entry.symbol?.takeIf { it != preferred } ?: return null
        val catalogFid = catalog.fidOf(fallbackSymbol)?.takeIf { it != entry.fid } ?: return null
        return FidAddress(deviceFor(entry, fallbackSymbol, catalog), catalogFid)
            .takeIf { it != state.constant.getValue(entry.field) }
    }

    private class ProbeRound(
        val rejected: Map<String, String>,
        val probeText: Map<String, String>,
        val transportDead: Boolean,
    )

    /**
     * Reads every candidate of [toProbe] once and judges the answer. With
     * [onlyWhereConstantFails] the compiled address of each is read in the same round, after
     * the candidates, and a compiled address that answers a value refuses its candidate.
     */
    private suspend fun probeCandidates(
        toProbe: List<FidEntry>,
        candidates: Map<String, FidAddress>,
        probe: FidProbe,
        onlyWhereConstantFails: Boolean,
        preferredFields: Set<String> = emptySet(),
    ): ProbeRound {
        val requests = toProbe.map { entry ->
            val address = candidates.getValue(entry.field)
            FidProbeRequest(address.device, address.fid, entry.transact)
        } + if (!onlyWhereConstantFails) emptyList() else toProbe.map { entry ->
            FidProbeRequest(entry.device, entry.fid, entry.transact)
        }
        val samples: List<Int?> = if (requests.isEmpty()) emptyList() else {
            val answered = runCatching { probe.read(requests) }.getOrElse { error ->
                android.util.Log.w(TAG, "fid resolve: probe failed (${error.message}), keeping constants")
                emptyList()
            }
            if (answered.size == requests.size) answered else List(requests.size) { null }
        }
        val rejected = HashMap<String, String>()
        val probeText = HashMap<String, String>()
        toProbe.forEachIndexed { index, entry ->
            val word = samples.getOrNull(index)
            if (word == null) {
                rejected[entry.field] = "no answer"
                return@forEachIndexed
            }
            val verdict = judge(entry, word, preferred = entry.field in preferredFields)
            probeText[entry.field] = verdict.rendered
            verdict.rejection?.let { rejected[entry.field] = it }
            val constantWord = if (onlyWhereConstantFails) samples.getOrNull(toProbe.size + index) else null
            if (constantWord != null && !constantFails(entry, constantWord)) {
                rejected[entry.field] = "constant alive: $constantWord"
            }
        }
        return ProbeRound(rejected, probeText, requests.isNotEmpty() && samples.all { it == null })
    }

    /**
     * Symbol this entry should be resolved through: [FidEntry.preferredSymbol] when the
     * catalog knows it (and carries its target device id for a cross-device preference),
     * otherwise the entry's own [FidEntry.symbol].
     */
    private fun effectiveSymbol(entry: FidEntry, catalog: FidCatalog): String? {
        val preferred = entry.preferredSymbol
        if (preferred == null || catalog.fidOf(preferred) == null) return entry.symbol
        val preferredPrefix = preferred.substringBefore('.')
        val deviceName = if (preferredPrefix != entry.symbol?.substringBefore('.')) {
            PREFIX_DEVICE[preferredPrefix]
        } else {
            null
        }
        return if (deviceName == null || catalog.deviceOf(deviceName) != null) preferred else entry.symbol
    }

    /**
     * Device id a moved fid should be read from: the one the catalog gives for the symbol's
     * own namespace, falling back to the entry's device for a prefix we do not map or a
     * device name this firmware does not list.
     */
    private fun deviceFor(entry: FidEntry, symbol: String, catalog: FidCatalog): Int {
        val prefix = symbol.substringBefore('.')
        val deviceName = PREFIX_DEVICE[prefix] ?: return entry.device
        return catalog.deviceOf(deviceName) ?: entry.device
    }

    /**
     * True when a compiled address answered an error rather than a value: the link, transact
     * and direction sentinels, or a float read that is not a number. The "absent" words an EV
     * answers (255, 2046, 1048575) are answers and do not count.
     */
    private fun constantFails(entry: FidEntry, word: Int): Boolean =
        word in ERROR_WORDS || (entry.transact == 7 && SentinelDecoder.parseFloatFromShellInt(word) == null)

    private val ERROR_WORDS = setOf(SentinelDecoder.FEATURE_LINK_ERROR, -10011, -10013)

    private class Verdict(val rendered: String, val rejection: String?) {
        companion object {
            fun <T : Comparable<T>> check(
                value: T?,
                raw: Int,
                nullReason: String,
                range: ClosedRange<T>?,
            ): Verdict = when {
                value == null -> Verdict(raw.toString(), nullReason)
                range != null && value !in range -> Verdict("$value", "out of range")
                else -> Verdict("$value", null)
            }
        }
    }

    /** Decodes one raw probe word exactly like the read path would, then range-checks it. */
    private fun judge(entry: FidEntry, word: Int, preferred: Boolean = false): Verdict = when (entry.transact) {
        5 -> when {
            SentinelDecoder.decodeInt(word) == null -> Verdict(word.toString(), "sentinel")
            entry.decoder == Decoder.INT_SCALED -> {
                // Only catalog candidates are ever probed, so the catalog scale is the one
                // this reading would be decoded with if the candidate is accepted.
                val value = ParamDecoder.decodeScaled(word, entry.catalogScale ?: entry.scale)
                Verdict.check(value, word, "sentinel", range = null)
            }
            else -> {
                val range = if (preferred) {
                    PREFERRED_INT_RANGES[entry.decoder] ?: INT_RANGES[entry.decoder]
                } else {
                    INT_RANGES[entry.decoder]
                }
                Verdict.check(ParamDecoder.decodeInt(word, entry.decoder), word, "out of range", range)
            }
        }
        7 -> Verdict.check(ParamDecoder.decodeFloat(word, entry.decoder), word, "sentinel", FLOAT_RANGES[entry.decoder])
        else -> Verdict(word.toString(), "unsupported transact")
    }

    private const val TAG = "FidCatalog"
}
