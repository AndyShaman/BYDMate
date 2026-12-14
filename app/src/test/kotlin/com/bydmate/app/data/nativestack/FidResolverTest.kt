package com.bydmate.app.data.nativestack

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Resolver behaviour against the three field catalogs we have.
 *
 * Fixtures are the real dumps trimmed to the device table plus the symbols the app reads
 * (scripts/native-stack/fid-symbols.py fixtures). `fid-songplus-expected.tsv` carries the
 * addresses the tester's hand-patched Song Plus build actually uses.
 */
class FidResolverTest {

    private fun catalog(name: String): FidCatalog =
        FidCatalog.parse(resource("fid-catalog-$name.txt"))

    private fun resource(name: String): String =
        checkNotNull(javaClass.classLoader?.getResourceAsStream(name)) { "missing fixture $name" }
            .bufferedReader().readText()

    /** Answers 5 (tx=5) / 5.0f (tx=7) — inside every decoder envelope we use. */
    private val alwaysPlausible = FidProbe { requests ->
        requests.map { request ->
            if (request.transact == 7) java.lang.Float.floatToRawIntBits(5.0f) else 5
        }
    }

    private val alwaysSilent = FidProbe { requests -> requests.map { null } }

    @Test
    fun `leopard 3 catalog leaves every entry on its constant`() = runTest {
        val outcome = FidResolver.resolve(FidMap.all, catalog("leopard3"), alwaysPlausible, "test")
        FidMap.all.forEach { entry ->
            if (entry.field == STALE_BY_DESIGN || entry.field == "windowRRGen3") return@forEach
            val address = outcome.table.address(entry.field)
            assertEquals("device moved for ${entry.field}", entry.device, address.device)
            assertEquals("fid moved for ${entry.field}", entry.fid, address.fid)
        }
        // The one deliberate exception: this constant answers a sentinel on Leopard 3 and
        // was kept only as a fallback, so its symbol is expected to move it (see FidMap).
        assertEquals(1145045000, outcome.table.fid(STALE_BY_DESIGN))
        // windowRRGen3 shares windowRR's symbol as an alias fid (#216): on a catalog that
        // knows the real address, the fallback guess follows the same resolved address.
        assertEquals(947912752, outcome.table.fid("windowRRGen3"))
        assertEquals(
            "only $STALE_BY_DESIGN and windowRRGen3 may move on Leopard 3",
            listOf(STALE_BY_DESIGN, "windowRRGen3").sorted(),
            outcome.table.notes.filter { it.outcome != FidResolution.CONST }.map { it.field }.sorted(),
        )
    }

    @Test
    fun `yuan pro flat catalog moves the poll fields off the Leopard 3 constants`() = runTest {
        val flat = FidCatalog.parse(resource("fid-catalog-yuanpro-flat.txt"), FidCatalogManager.wantedSymbols())
        val outcome = FidResolver.resolve(FidMap.all, flat, alwaysPlausible, "t")
        assertEquals(1033543720, outcome.table.fid("soc"))
        assertEquals(1014, outcome.table.device("soc"))
        assertEquals(330301480, outcome.table.fid("acTemp"))
        assertEquals(1145047064, outcome.table.fid("hvCurrent"))
        assertEquals(1033543696, outcome.table.fid("mileage"))
        assertEquals(303038472, outcome.table.fid("speed"))
    }

    @Test
    fun `song plus catalog reproduces the addresses of the tester's patched build`() = runTest {
        val outcome = FidResolver.resolve(FidMap.all, catalog("songplus"), alwaysPlausible, "test")
        val expected = resource("fid-songplus-expected.tsv")
            .lineSequence()
            .filterNot { it.startsWith("#") || it.isBlank() }
            .map { it.split("\t") }
            .filter { it[3] == "agrees" }
            .toList()
        assertEquals("expected fixture changed shape", 45, expected.size)
        expected.forEach { (field, device, fid, _) ->
            val address = outcome.table.address(field)
            assertEquals("fid for $field", fid.toInt(), address.fid)
            assertEquals("device for $field", device.toInt(), address.device)
        }
    }

    @Test
    fun `song plus keeps the constant where the symbol is unknown there`() = runTest {
        val songPlus = catalog("songplus")
        val outcome = FidResolver.resolve(FidMap.all, songPlus, alwaysPlausible, "test")
        // The seat level symbols and the rear-door position are absent from that catalog.
        listOf("seatHeatDriver", "seatVentDriver", "trunk").forEach { field ->
            val entry = FidMap.byField.getValue(field)
            assertNull("$field unexpectedly present", songPlus.fidOf(entry.symbol!!))
            assertEquals(entry.fid, outcome.table.fid(field))
        }
        // windowRRGen3 shares windowRR's symbol as an alias fid (#216), so on a catalog that
        // moves that symbol both fields follow it together.
        assertEquals(947912744, outcome.table.fid("windowRR"))
        assertEquals(947912744, outcome.table.fid("windowRRGen3"))
    }

    @Test
    fun `song plus turn signal takes the value of our own symbol`() = runTest {
        val outcome = FidResolver.resolve(FidMap.all, catalog("songplus"), alwaysPlausible, "test")
        // 1564 is a CAN-FD branch id — small, but a legitimate catalog value.
        assertEquals(1564, outcome.table.fid("turnSignal"))
    }

    @Test
    fun `dilink 4 catalog produces a full table and reports what moved`() = runTest {
        val outcome = FidResolver.resolve(FidMap.all, catalog("dilink4"), alwaysPlausible, "test")
        FidMap.all.forEach { assertNotNull(outcome.table.address(it.field)) }
        assertEquals(FidMap.all.size, outcome.table.notes.size)
        assertTrue(
            "DiLink 4.0 is a different platform, something must move",
            outcome.table.catalogCount > 0,
        )
    }

    @Test
    fun `a sentinel answer keeps the constant`() = runTest {
        // 65535 = DEVICE_THE_FEATURE_LINK_ERROR on the int channel, -1.0f = "not
        // initialized" on the float one.
        val sentinel = FidProbe { requests ->
            requests.map {
                if (it.transact == 7) java.lang.Float.floatToRawIntBits(-1.0f) else 65535
            }
        }
        val outcome = FidResolver.resolve(FidMap.all, catalog("songplus"), sentinel, "test")
        assertEquals(0, outcome.table.catalogCount)
        assertTrue(outcome.table.rejectedCount > 0)
        val note = outcome.table.notes.first { it.field == "soc" }
        assertEquals(FidResolution.REJECTED, note.outcome)
        assertEquals(FidMap.byField.getValue("soc").fid, outcome.table.fid("soc"))
    }

    @Test
    fun `a value outside the decoder envelope keeps the constant`() = runTest {
        // 240 is not a cabin temperature; the percent and temperature decoders refuse it.
        val outOfRange = FidProbe { requests ->
            requests.map { if (it.transact == 7) java.lang.Float.floatToRawIntBits(5.0f) else 240 }
        }
        val outcome = FidResolver.resolve(FidMap.all, catalog("songplus"), outOfRange, "test")
        val note = outcome.table.notes.first { it.field == "insideTemp" }
        assertEquals(FidResolution.REJECTED, note.outcome)
        assertEquals("out of range", note.reason)
        assertEquals(FidMap.byField.getValue("insideTemp").fid, outcome.table.fid("insideTemp"))
    }

    @Test
    fun `a candidate that another entry already reads is refused`() = runTest {
        val entries = listOf(
            FidEntry("alpha", 1000, 100, 5, Decoder.INT_RAW, symbol = "Ac.ALPHA"),
            FidEntry("beta", 1000, 200, 5, Decoder.INT_RAW, symbol = "Ac.BETA"),
        )
        // The catalog sends alpha onto beta's address.
        val collidingCatalog = FidCatalog(mapOf("Ac.ALPHA" to 200, "Ac.BETA" to 200), mapOf("AC" to 1000))
        val outcome = FidResolver.resolve(entries, collidingCatalog, alwaysPlausible, "test")
        assertEquals(100, outcome.table.fid("alpha"))
        assertEquals("collision", outcome.table.notes.first { it.field == "alpha" }.reason)
    }

    @Test
    fun `entries sharing a symbol are aliases, not a collision`() = runTest {
        val entries = listOf(
            FidEntry("alpha", 1000, 100, 5, Decoder.INT_RAW, symbol = "Ac.ALPHA"),
            FidEntry("alphaAlias", 1000, 100, 5, Decoder.INT_RAW, symbol = "Ac.ALPHA"),
        )
        val catalog = FidCatalog(mapOf("Ac.ALPHA" to 300), mapOf("AC" to 1000))
        val outcome = FidResolver.resolve(entries, catalog, alwaysPlausible, "test")
        assertEquals(300, outcome.table.fid("alpha"))
        assertEquals(300, outcome.table.fid("alphaAlias"))
    }

    @Test
    fun `a silent probe transport keeps the constants and says so`() = runTest {
        val outcome = FidResolver.resolve(FidMap.all, catalog("songplus"), alwaysSilent, "test")
        assertTrue(outcome.probeTransportDead)
        assertEquals(0, outcome.table.catalogCount)
        assertEquals("no answer", outcome.table.notes.first { it.field == "soc" }.reason)
    }

    @Test
    fun `an empty catalog is the same as no catalog`() = runTest {
        val outcome = FidResolver.resolve(FidMap.all, FidCatalog.EMPTY, alwaysPlausible, "test")
        assertEquals(FidMap.all.size, outcome.table.constCount)
        FidMap.all.forEach { assertEquals(it.fid, outcome.table.fid(it.field)) }
    }

    @Test
    fun `a probe that throws leaves everything on constants`() = runTest {
        val exploding = FidProbe { error("binder died") }
        val outcome = FidResolver.resolve(FidMap.all, catalog("songplus"), exploding, "test")
        assertEquals(0, outcome.table.catalogCount)
        FidMap.all.forEach { assertEquals(it.fid, outcome.table.fid(it.field)) }
    }

    @Test
    fun `device follows the symbol namespace only for a fid the catalog moved`() = runTest {
        val outcome = FidResolver.resolve(FidMap.all, catalog("songplus"), alwaysPlausible, "test")
        // The tester's build reads the 12V voltage from dev 1032 (the Ota namespace) and the
        // compressor from dev 1005 (Power), while ours read 1001 and 1000 on Leopard 3.
        assertEquals(1032, outcome.table.device("voltage12v"))
        assertEquals(1005, outcome.table.device("compressorW"))
        // autoWipers is a Setting symbol we read from the wiper device: its fid is unchanged
        // on this car, so the device must not be re-derived either.
        assertEquals(1046, outcome.table.device("autoWipers"))
    }

    @Test
    fun `the mileage scale follows the address the resolver picked`() = runTest {
        // The catalog address reports whole km on that firmware, the Leopard 3 constant
        // reports tenths: the odometer showed 8647 instead of 86472 km (crazyhack, 458).
        val songPlus = FidResolver.resolve(FidMap.all, catalog("songplus"), alwaysPlausible, "test")
        assertEquals(1033543696, songPlus.table.fid("mileage"))
        assertEquals(1.0, songPlus.table.scale("mileage"), 0.0)

        // DiLink 4.0 keeps our own fid for the odometer, so the tenths scale stays.
        val diLink4 = FidResolver.resolve(FidMap.all, catalog("dilink4"), alwaysPlausible, "test")
        assertEquals(FidMap.byField.getValue("mileage").fid, diLink4.table.fid("mileage"))
        assertEquals(0.1, diLink4.table.scale("mileage"), 0.0)
    }

    @Test
    fun `issue 216 windowRR resolves via the DiLink 3 gen3 alias fid instead of being rejected`() = runTest {
        // Yuan UP 2024 (DiLink 3.0) catalog: RR window percent lives at 1267728408, the
        // address windowRRGen3 already occupies as a constant. Before windowRRGen3 carried
        // the same symbol, that made it a foreign occupant and rejected windowRR's candidate.
        val catalog = FidCatalog(
            mapOf(
                "Bodywork.BODYWORK_WINDOW_LEFT_FRONT_PERCENT" to 947912728,
                "Bodywork.BODYWORK_WINDOW_RIGHT_FRONT_PERCENT" to 1267728400,
                "Bodywork.BODYWORK_WINDOW_LEFT_REAR_PERCENT" to 947912736,
                "Bodywork.BODYWORK_WINDOW_RIGHT_REAR_PERCENT" to 1267728408,
            ),
            mapOf("BODYWORK" to 1001),
        )
        val outcome = FidResolver.resolve(FidMap.all, catalog, alwaysPlausible, "test")
        val note = outcome.table.notes.first { it.field == "windowRR" }
        assertEquals(FidResolution.CATALOG, note.outcome)
        assertEquals(1267728408, outcome.table.fid("windowRR"))
    }

    @Test
    fun `the constants table always uses the entry scale`() {
        val constants = FidResolver.constants(FidMap.all)
        assertEquals(0.1, constants.scale("mileage"), 0.0)
        assertEquals(FidMap.byField.getValue("soc").scale, constants.scale("soc"), 0.0)
    }

    @Test
    fun `a rejected catalog candidate keeps the constant scale`() = runTest {
        val entries = listOf(
            FidEntry("odo", 1014, 100, 5, Decoder.INT_SCALED, scale = 0.1,
                catalogScale = 1.0, symbol = "Statistic.ODO"),
        )
        val moved = FidCatalog(mapOf("Statistic.ODO" to 200), mapOf("STATISTIC" to 1014))
        val outcome = FidResolver.resolve(entries, moved, FidProbe { requests -> requests.map { null } }, "test")
        assertEquals(FidResolution.REJECTED, outcome.table.notes.first().outcome)
        assertEquals(100, outcome.table.fid("odo"))
        assertEquals(0.1, outcome.table.scale("odo"), 0.0)
    }

    /**
     * #513: the Tyre module (dev 1016) answers one shared word for all four wheels on the
     * Di150VCP; the Instrument module (dev 1007) carries the per-wheel values. A catalog that
     * knows both symbols must send each pressure field to its Instrument address.
     */
    @Test
    fun `di150vcp catalog prefers the Instrument tyre-pressure source`() = runTest {
        val catalog = FidCatalog(
            mapOf(
                "Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT" to -1728052956,
                "Tyre.TYRE_PRESSURE_VALUE_RIGHT_FRONT" to -1728052952,
                "Tyre.TYRE_PRESSURE_VALUE_LEFT_REAR" to -1728052948,
                "Tyre.TYRE_PRESSURE_VALUE_RIGHT_REAR" to -1728052944,
                "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE" to 1246781456,
                "Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE" to 1246781468,
                "Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE" to 1246781480,
                "Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE" to 1246781492,
            ),
            mapOf("TYRE" to 1016, "INSTRUMENT" to 1007),
        )
        val di150Kpa = mapOf(
            1246781456 to 257,
            1246781468 to 262,
            1246781480 to 260,
            1246781492 to 262,
        )
        val probe = FidProbe { requests -> requests.map { di150Kpa[it.fid] } }
        val outcome = FidResolver.resolve(FidMap.all, catalog, probe, "test")
        val expected = mapOf(
            "tirePressFL" to (1007 to 1246781456),
            "tirePressFR" to (1007 to 1246781468),
            "tirePressRL" to (1007 to 1246781480),
            "tirePressRR" to (1007 to 1246781492),
        )
        expected.forEach { (field, address) ->
            assertEquals("device for $field", address.first, outcome.table.device(field))
            assertEquals("fid for $field", address.second, outcome.table.fid(field))
            val note = outcome.table.notes.first { it.field == field }
            assertEquals("outcome for $field", FidResolution.CATALOG, note.outcome)
            assertEquals("symbol for $field", FidMap.byField.getValue(field).preferredSymbol, note.symbol)
        }
        // No other field may move on this catalog: the preference is scoped to the four tyres.
        assertEquals(
            listOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR"),
            outcome.table.notes.filter { it.outcome != FidResolution.CONST }.map { it.field }.sorted(),
        )
    }

    /**
     * Compatibility (#513): the saved fixture catalogs (trimmed to previously-needed symbols and
     * lacking the Instrument pressure symbols) keep the compiled Tyre addresses — the old
     * behaviour is unchanged when those symbols are absent. This does not imply full production
     * firmwares lack those symbols.
     */
    @Test
    fun `catalogs without the Instrument pressure symbols keep the Tyre source`() = runTest {
        val fields = listOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR")
        for (name in listOf("leopard3", "dilink4", "songplus", "yuanpro-flat", "tang-dm-2021")) {
            val catalog = if (name == "yuanpro-flat") {
                FidCatalog.parse(resource("fid-catalog-$name.txt"), FidCatalogManager.wantedSymbols())
            } else {
                catalog(name)
            }
            val outcome = FidResolver.resolve(FidMap.all, catalog, alwaysPlausible, name)
            fields.forEach { field ->
                val entry = FidMap.byField.getValue(field)
                assertEquals("$name moved $field", entry.device, outcome.table.device(field))
                assertEquals("$name moved $field", entry.fid, outcome.table.fid(field))
                assertEquals(
                    "$name outcome for $field",
                    FidResolution.CONST,
                    outcome.table.notes.first { it.field == field }.outcome,
                )
            }
        }
    }

    @Test
    fun `a silent Instrument source keeps the Tyre fallback`() = runTest {
        val catalog = FidCatalog(
            mapOf(
                "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE" to 1246781456,
                "Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE" to 1246781468,
                "Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE" to 1246781480,
                "Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE" to 1246781492,
            ),
            mapOf("TYRE" to 1016, "INSTRUMENT" to 1007),
        )
        val outcome = FidResolver.resolve(FidMap.all, catalog, alwaysSilent, "test")
        listOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR").forEach { field ->
            val entry = FidMap.byField.getValue(field)
            assertEquals("device for $field", entry.device, outcome.table.device(field))
            assertEquals("fid for $field", entry.fid, outcome.table.fid(field))
            val note = outcome.table.notes.first { it.field == field }
            assertEquals("outcome for $field", FidResolution.REJECTED, note.outcome)
            assertEquals("reason for $field", "no answer", note.reason)
        }
    }

    @Test
    fun `tyre pressures keep the Tyre source when the Instrument symbols are absent`() = runTest {
        val catalog = FidCatalog(
            mapOf(
                "Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT" to -1728052956,
                "Tyre.TYRE_PRESSURE_VALUE_RIGHT_FRONT" to -1728052952,
                "Tyre.TYRE_PRESSURE_VALUE_LEFT_REAR" to -1728052948,
                "Tyre.TYRE_PRESSURE_VALUE_RIGHT_REAR" to -1728052944,
            ),
            mapOf("TYRE" to 1016),
        )
        val outcome = FidResolver.resolve(FidMap.all, catalog, alwaysPlausible, "test")
        listOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR").forEach { field ->
            val entry = FidMap.byField.getValue(field)
            assertEquals("device for $field", entry.device, outcome.table.device(field))
            assertEquals("fid for $field", entry.fid, outcome.table.fid(field))
            assertEquals(
                "outcome for $field",
                FidResolution.CONST,
                outcome.table.notes.first { it.field == field }.outcome,
            )
        }
    }

    @Test
    fun `an Instrument pressure outside the kPa envelope keeps the Tyre fallback`() = runTest {
        val catalog = FidCatalog(
            mapOf(
                "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE" to 1246781456,
                "Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE" to 1246781468,
                "Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE" to 1246781480,
                "Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE" to 1246781492,
            ),
            mapOf("TYRE" to 1016, "INSTRUMENT" to 1007),
        )
        // 700 kPa is outside the 0..600 envelope the resolver accepts for INT_KPA.
        val tooHigh = FidProbe { requests -> requests.map { 700 } }
        val outcome = FidResolver.resolve(FidMap.all, catalog, tooHigh, "test")
        val entry = FidMap.byField.getValue("tirePressFL")
        assertEquals(entry.device, outcome.table.device("tirePressFL"))
        assertEquals(entry.fid, outcome.table.fid("tirePressFL"))
        val note = outcome.table.notes.first { it.field == "tirePressFL" }
        assertEquals(FidResolution.REJECTED, note.outcome)
        assertEquals("out of range", note.reason)
    }

    @Test
    fun `issue 539 - dilink 5 decibar Instrument pressure stays on Tyre`() = runTest {
        val yuanPlus = catalog("yuanplus-539")
        val fields = listOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR")
        val instrumentFids = listOf(1246781456, 1246781468, 1246781480, 1246781492)
        for (sample in listOf(listOf(24, 24, 25, 25), listOf(26, 26, 26, 26))) {
            val probeByFid = instrumentFids.zip(sample).toMap()
            val probe = FidProbe { requests -> requests.map { probeByFid[it.fid] } }
            val outcome = FidResolver.resolve(FidMap.all, yuanPlus, probe, "test")
            fields.forEach { field ->
                val entry = FidMap.byField.getValue(field)
                assertEquals("device for $field ($sample)", 1016, outcome.table.device(field))
                assertEquals("fid for $field ($sample)", entry.fid, outcome.table.fid(field))
                val note = outcome.table.notes.first { it.field == field }
                assertEquals("outcome for $field ($sample)", FidResolution.REJECTED, note.outcome)
                assertEquals("reason for $field ($sample)", "out of range", note.reason)
            }
        }
    }

    @Test
    fun `an unpopulated zero Instrument pressure stays on Tyre`() = runTest {
        val yuanPlus = catalog("yuanplus-539")
        val probe = FidProbe { requests -> requests.map { if (it.device == 1007) 0 else null } }
        val outcome = FidResolver.resolve(FidMap.all, yuanPlus, probe, "test")
        listOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR").forEach { field ->
            val entry = FidMap.byField.getValue(field)
            assertEquals("device for $field", 1016, outcome.table.device(field))
            assertEquals("fid for $field", entry.fid, outcome.table.fid(field))
            val note = outcome.table.notes.first { it.field == field }
            assertEquals("outcome for $field", FidResolution.REJECTED, note.outcome)
            assertEquals("reason for $field", "out of range", note.reason)
        }
    }

    @Test
    fun `INT_KPA resolver envelope accepts 100 to 600 and rejects 99 and 601 while FieldGuards keeps 0`() = runTest {
        val yuanPlus = catalog("yuanplus-539")
        val fields = listOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR")
        for (rejectedValue in listOf(99, 601)) {
            val probe = FidProbe { reqs -> reqs.map { if (it.device == 1007) rejectedValue else null } }
            val outcome = FidResolver.resolve(FidMap.all, yuanPlus, probe, "test")
            fields.forEach { field ->
                val note = outcome.table.notes.first { it.field == field }
                assertEquals("outcome for $field at $rejectedValue", FidResolution.REJECTED, note.outcome)
                assertEquals("reason for $field at $rejectedValue", "out of range", note.reason)
            }
        }
        for (acceptedValue in listOf(100, 600)) {
            val probe = FidProbe { reqs -> reqs.map { if (it.device == 1007) acceptedValue else null } }
            val outcome = FidResolver.resolve(FidMap.all, yuanPlus, probe, "test")
            fields.forEach { field ->
                val note = outcome.table.notes.first { it.field == field }
                assertEquals("outcome for $field at $acceptedValue", FidResolution.CATALOG, note.outcome)
                assertEquals("device for $field at $acceptedValue", 1007, outcome.table.device(field))
            }
        }
        assertEquals(0, FieldGuards.int("tirePressFL", 0))
        assertEquals(50, FieldGuards.int("tirePressFL", 50))
    }

    @Test
    fun `issue 539 - PSI cluster keeps Tyre kPa when Tyre is valid even if Instrument answers 350 deci-PSI`() =
        runTest {
            val yuanPlus = catalog("yuanplus-539")
            val probe = FidProbe { requests ->
                requests.map {
                    when (it.device) {
                        1016 -> 240
                        1007 -> 350
                        else -> null
                    }
                }
            }
            val outcome = FidResolver.resolve(FidMap.all, yuanPlus, probe, "test")
            listOf("tirePressFL", "tirePressFR", "tirePressRL", "tirePressRR").forEach { field ->
                val entry = FidMap.byField.getValue(field)
                assertEquals("device for $field", 1016, outcome.table.device(field))
                assertEquals("fid for $field", entry.fid, outcome.table.fid(field))
                val note = outcome.table.notes.first { it.field == field }
                assertEquals("outcome for $field", FidResolution.CONST, note.outcome)
            }
        }

    @Test
    fun `issue 513 - Di150VCP corrupted Tyre high-byte readings fall back to Instrument`() = runTest {
        val yuanPlus = catalog("yuanplus-539")
        val tyreCorrupted = mapOf(
            -1728052956 to 1025,
            -1728052952 to 1537,
            -1728052948 to 2305,
            -1728052944 to 1025,
        )
        val instrumentKpa = mapOf(
            1246781456 to 257,
            1246781468 to 262,
            1246781480 to 260,
            1246781492 to 262,
        )
        val probe = FidProbe { requests ->
            requests.map { tyreCorrupted[it.fid] ?: instrumentKpa[it.fid] }
        }
        val outcome = FidResolver.resolve(FidMap.all, yuanPlus, probe, "test")
        val expected = mapOf(
            "tirePressFL" to 1246781456,
            "tirePressFR" to 1246781468,
            "tirePressRL" to 1246781480,
            "tirePressRR" to 1246781492,
        )
        expected.forEach { (field, expectedFid) ->
            assertEquals("device for $field", 1007, outcome.table.device(field))
            assertEquals("fid for $field", expectedFid, outcome.table.fid(field))
            val note = outcome.table.notes.first { it.field == field }
            assertEquals("outcome for $field", FidResolution.CATALOG, note.outcome)
        }
    }

    @Test
    fun `a moved Tyre fallback fid still accepts a flat-tyre 50 kPa reading while Instrument decibars are rejected`() =
        runTest {
            val catalog = FidCatalog(
                mapOf(
                    "Instrument.INSTRUMENT_2IN1_LF_TYRE_PRESSURE" to 1246781456,
                    "Instrument.INSTRUMENT_2IN1_RF_TYRE_PRESSURE" to 1246781468,
                    "Instrument.INSTRUMENT_2IN1_LB_TYRE_PRESSURE" to 1246781480,
                    "Instrument.INSTRUMENT_2IN1_RB_TYRE_PRESSURE" to 1246781492,
                    "Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT" to 111111,
                ),
                mapOf("TYRE" to 1016, "INSTRUMENT" to 1007),
            )
            val probe = FidProbe { requests ->
                requests.map { request ->
                    when {
                        request.device == 1007 -> 26
                        request.device == 1016 && request.fid == 111111 -> 50
                        else -> null
                    }
                }
            }
            val outcome = FidResolver.resolve(FidMap.all, catalog, probe, "test")
            assertEquals(1016, outcome.table.device("tirePressFL"))
            assertEquals(111111, outcome.table.fid("tirePressFL"))
            val note = outcome.table.notes.first { it.field == "tirePressFL" }
            assertEquals(FidResolution.CATALOG, note.outcome)
            assertEquals("Tyre.TYRE_PRESSURE_VALUE_LEFT_FRONT", note.symbol)
        }

    private companion object {
        const val STALE_BY_DESIGN = "chargeBatteryVolt"
    }
}
