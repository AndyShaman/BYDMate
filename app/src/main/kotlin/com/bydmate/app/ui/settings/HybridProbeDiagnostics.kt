package com.bydmate.app.ui.settings

import com.bydmate.app.data.autoservice.FidRegistry.TX_GET_FLOAT
import com.bydmate.app.data.autoservice.FidRegistry.TX_GET_INT
import com.bydmate.app.data.nativestack.FidCatalog
import com.bydmate.app.data.nativestack.FidEntry
import com.bydmate.app.data.nativestack.FidMap
import com.bydmate.app.data.nativestack.FidResolution
import com.bydmate.app.data.nativestack.HybridMotorTemps
import com.bydmate.app.data.nativestack.ResolvedFidTable
import com.bydmate.app.data.vehicle.BatchReadItem

/**
 * READ-side probe of the ICE-side parameters for the diagnostic dump (#184).
 *
 * Nothing in the app reads these yet: on a full EV they are expected to answer sentinels, and
 * which of them carry live values on a DM-i hybrid is exactly the open question. The dump
 * prints the raw word every address returned, sentinels included (65535 = fid/CAN link
 * missing, -10011 = wrong direction, -10013 = wrong transact), so an owner running the engine
 * can send one dump and settle it. The tx=7 rows carry IEEE-754 float bits, not a plain
 * number — the address is printed with its transact so the reader knows which is which.
 */
internal object HybridProbeDiagnostics {

    /** One printed row: the dump label plus the address it reads verbatim. */
    data class ProbeFid(val name: String, val dev: Int, val fid: Int, val tx: Int)

    /** Catalog-resolved coolant candidate (#587): probed as both int (tx=5) and float (tx=7). */
    data class CoolantCandidate(
        val name: String,
        val symbol: String,
        val deviceName: String,
        val defaultDev: Int,
        val defaultFid: Int,
    )

    val COOLANT_CANDIDATES: List<CoolantCandidate> = listOf(
        CoolantCandidate("water_temp", "Statistic.STATISTIC_WATER_TEMPERATURE", "STATISTIC", 1014, 839263),
        CoolantCandidate(
            "thermostat_water_temp",
            "Energy.ENERGY_ENGINE_THERMOSTAT_WATER_TEMPERATURE",
            "ENERGY",
            1006,
            843055176,
        ),
        CoolantCandidate(
            "water_temp_meter_pct",
            "Instrument.INSTRUMENT_WATER_TEMP_METER_PERCENT",
            "INSTRUMENT",
            1007,
            1246793752,
        ),
    )

    /** Kept by [com.bydmate.app.data.nativestack.FidCatalogManager.wantedSymbols] so cached catalogs retain them. */
    val COOLANT_SYMBOLS: List<String> = COOLANT_CANDIDATES.map { it.symbol }

    val FIDS: List<ProbeFid> = listOf(
        ProbeFid("engine_rpm", 1012, 339738642, TX_GET_INT),
        ProbeFid("engine_power", 1012, 339738656, TX_GET_INT),
        ProbeFid("coolant_temp", 1012, 1320181824, TX_GET_INT),
        ProbeFid("oil_level", 1012, 89129016, TX_GET_INT),
        ProbeFid("fuel_percent", 1014, 1246785600, TX_GET_INT),
        ProbeFid("fuel_range_km", 1014, 1246773304, TX_GET_INT),
        ProbeFid("fuel_instant", 1014, 1246760996, TX_GET_FLOAT),
        ProbeFid("fuel_total", 1014, 1246760976, TX_GET_FLOAT),
        ProbeFid("fuel_avg_phm", 1014, 1246785552, TX_GET_FLOAT),
        ProbeFid("mileage_hev", 1014, 1246773264, TX_GET_INT),
        ProbeFid("mileage_ev", 1014, 1246773284, TX_GET_INT),
        ProbeFid("fuel_tank_cap", 1001, 1336934422, TX_GET_INT),
        ProbeFid("ev_range_km", 1014, 1246765118, TX_GET_INT),
        ProbeFid("elec_phm", 1014, 1032863794, TX_GET_FLOAT),
    )

    fun batchItems(): List<BatchReadItem> = FIDS.map { BatchReadItem(it.tx, it.dev, it.fid) }

    /**
     * #587: resolves the three engine coolant temperature candidates via [catalog] (falling back
     * to the Leopard 3 defaults when [catalog] is absent or omits a symbol) and probes each as
     * both int (tx=5) and float (tx=7) so a single hybrid dump settles address, transact and offset.
     */
    fun coolantProbeItems(catalog: FidCatalog?): List<BatchReadItem> =
        resolvedCoolantProbes(catalog).map { (probe, _) -> BatchReadItem(probe.tx, probe.dev, probe.fid) }

    fun formatCoolantProbe(catalog: FidCatalog?, readings: List<Pair<Int, Int>>?): List<String> {
        val probes = resolvedCoolantProbes(catalog)
        if (readings == null || readings.size != probes.size) return listOf("coolant probe: (unavailable)")
        return probes.zip(readings).map { (entry, reading) ->
            val (probe, sourceTag) = entry
            val (status, word) = reading
            val base = fidDumpRow(probe.name, probe.dev, probe.fid, reading, probe.tx)
            val floatSuffix = if (status == 0 && probe.tx == TX_GET_FLOAT) {
                " f=${java.lang.Float.intBitsToFloat(word)}"
            } else ""
            "$base src=$sourceTag$floatSuffix"
        }
    }

    private fun resolvedCoolantProbes(catalog: FidCatalog?): List<Pair<ProbeFid, String>> =
        COOLANT_CANDIDATES.flatMap { candidate ->
            val catFid = catalog?.symbols?.get(candidate.symbol)
            val catDev = if (catFid != null) catalog.devices[candidate.deviceName] else null
            val dev = catDev ?: candidate.defaultDev
            val fid = catFid ?: candidate.defaultFid
            val sourceTag = when {
                catFid != null && catDev != null -> "catalog"
                catFid != null -> "catalog(dev=const)"
                else -> "const"
            }
            listOf(
                ProbeFid("${candidate.name}_i", dev, fid, TX_GET_INT) to sourceTag,
                ProbeFid("${candidate.name}_f", dev, fid, TX_GET_FLOAT) to sourceTag,
            )
        }

    /**
     * Renders one line per address from raw (status, value) pairs in [FIDS] order. A null
     * [readings] (daemon unreachable, timeout, old daemon without batch support) or a length
     * mismatch collapses to a single "(unavailable)" line — same contract as the seats block.
     */
    fun format(readings: List<Pair<Int, Int>>?): List<String> =
        FIDS.withReadings(readings)?.map { (f, reading) -> fidDumpRow(f.name, f.dev, f.fid, reading, f.tx) }
            ?: listOf("(unavailable)")

    private fun tableEntries(includeDm40: Boolean): List<FidEntry> =
        if (includeDm40) FidMap.hybrid else FidMap.hybrid.filter { it.field !in HybridMotorTemps.DM40_FIELDS }

    /**
     * The polled hybrid fields at the addresses [table] puts them on, in [FidMap.hybrid] order.
     * Excludes the DM 4.0/5.0 `_DM40_464` entries unless [includeDm40] is true so non-hybrid
     * diagnostic dumps do not probe dev 1039 DM40 addresses.
     */
    fun tableItems(table: ResolvedFidTable, includeDm40: Boolean = false): List<BatchReadItem> =
        tableEntries(includeDm40).map {
            BatchReadItem(it.transact, table.device(it.field), table.fid(it.field))
        }

    /**
     * The hybrid addresses in force (#394): one line per polled field with its resolution note
     * (const, catalog, or rejected with the probe value and reason) and the raw word that
     * address answers now, read through [tableItems]; no `now=` when the read failed.
     * Excludes `_DM40_464` entries and computes the header summary strictly over the included
     * entries when [includeDm40] is false.
     */
    fun formatTable(
        table: ResolvedFidTable,
        readings: List<Pair<Int, Int>>?,
        includeDm40: Boolean = false,
    ): List<String> {
        val entries = tableEntries(includeDm40)
        val notes = table.notes.associateBy { it.field }
        val now = entries.withReadings(readings)?.toMap()
        val summary = if (includeDm40) {
            table.summary()
        } else {
            val includedNotes = entries.mapNotNull { notes[it.field] }
            val constCount = includedNotes.count { it.outcome == FidResolution.CONST }
            val catalogCount = includedNotes.count { it.outcome == FidResolution.CATALOG }
            val rejectedCount = includedNotes.count { it.outcome == FidResolution.REJECTED }
            val noSymbolCount = includedNotes.count { it.symbol == null }
            "resolved: $constCount const, $catalogCount catalog, $rejectedCount rejected, $noSymbolCount no-symbol"
        }
        return listOf("hybrid table: source=${table.source} $summary") + entries.map { entry ->
            val address = table.address(entry.field)
            val note = notes[entry.field]?.render() ?: "${entry.field} dev=${address.device} fid=${address.fid}"
            val reading = now?.get(entry)?.let { (status, word) -> if (status == 0) " now=$word" else " now=(status=$status)" }
            "  $note${reading.orEmpty()}"
        }
    }
}
