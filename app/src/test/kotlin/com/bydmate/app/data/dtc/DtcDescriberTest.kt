package com.bydmate.app.data.dtc

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.io.FileReader
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class DtcDescriberTest {

    private val found = DtcFound(
        0x712, DtcRow("U1166-87", 0x09, DtcKind.NOW), DtcBlockName(DtcBlock.ADAS, 0x712),
    )

    @Test fun `missing tables give no descriptions and no crash`() = runBlocking {
        val describer = DtcDescriber(
            open = { throw FileNotFoundException(it) },
            autoType = { 260 },
            energy = { DtcEnergy.EV },
            dispatcher = Dispatchers.Unconfined,
        )
        assertEquals(emptyMap<DtcFound, DtcDescription>(), describer.describe(listOf(found)))
        // the broken load is remembered, the second call does not throw either
        assertEquals(emptyMap<DtcFound, DtcDescription>(), describer.describe(listOf(found)))
    }

    @Test fun `streaming filtered lookup has 100 percent parity with full parse across 500 real codes`() = runBlocking {
        val dtcDir = listOf(File("src/main/assets/dtc"), File("app/src/main/assets/dtc"))
            .first { it.isDirectory }
        val openAsset = { name: String -> FileReader(File(dtcDir, name), Charsets.UTF_8) }
        val reference = DtcDescriptions(
            openAsset("texts.tsv").use { texts ->
                openAsset("manuals.tsv").use { manuals ->
                    openAsset("rows.tsv").use { rows ->
                        openAsset("models.tsv").use { models ->
                            DtcTablesLoader.parse(texts, manuals, rows, models)
                        }
                    }
                }
            },
        )
        val allCodes = File(dtcDir, "rows.tsv").useLines { seq ->
            seq.mapNotNull { line -> line.split('\t').getOrNull(2)?.takeIf(String::isNotEmpty) }
                .distinct()
                .toList()
        }
        val sample500 = allCodes.shuffled(Random(1011)).take(500)
        assertEquals(500, sample500.size)

        val scenarios = listOf(
            Triple(260 as Int?, DtcEnergy.EV, DtcBlock.BODY),
            Triple(260 as Int?, DtcEnergy.DM, DtcBlock.ADAS),
            Triple(null as Int?, DtcEnergy.UNKNOWN, DtcBlock.BRAKES),
            Triple(164 as Int?, DtcEnergy.EV, DtcBlock.UNKNOWN),
        )
        for ((model, energy, block) in scenarios) {
            val describer = DtcDescriber(
                open = openAsset,
                autoType = { model },
                energy = { energy },
                dispatcher = Dispatchers.Unconfined,
            )
            val inputs = sample500.mapIndexed { idx, code7 ->
                val dashCode = if (code7.length == 7) "${code7.substring(0, 5)}-${code7.substring(5)}" else code7
                DtcFound(0x700 + idx, DtcRow(dashCode, 0x09, DtcKind.NOW), DtcBlockName(block, 0x700 + idx))
            }
            val actual = describer.describe(inputs)
            val cls = DtcBlockClass.of(DtcBlockName(block, 0x700))
            for ((item, code7) in inputs.zip(sample500)) {
                val expected = reference.lookup(model, energy, cls, code7)
                assertEquals("parity mismatch model=$model energy=$energy block=$block code=$code7", expected, actual[item])
            }
        }
    }

    @Test fun `repeated describe hits bounded cache without re-opening rows tsv`() = runBlocking {
        val dtcDir = listOf(File("src/main/assets/dtc"), File("app/src/main/assets/dtc"))
            .first { it.isDirectory }
        val rowsOpens = AtomicInteger(0)
        val describer = DtcDescriber(
            open = { name ->
                if (name == "rows.tsv") rowsOpens.incrementAndGet()
                FileReader(File(dtcDir, name), Charsets.UTF_8)
            },
            autoType = { 260 },
            energy = { DtcEnergy.EV },
            dispatcher = Dispatchers.Unconfined,
        )
        val item = DtcFound(0x712, DtcRow("B1108-11", 0x09, DtcKind.NOW), DtcBlockName(DtcBlock.BODY, 0x712))
        val first = describer.describe(listOf(item))
        val second = describer.describe(listOf(item))
        assertTrue(first.isNotEmpty())
        assertEquals(first, second)
        assertEquals(1, rowsOpens.get())
    }

    @Test fun `result cache evicts oldest entry past 256 distinct keys`() = runBlocking {
        val dtcDir = listOf(File("src/main/assets/dtc"), File("app/src/main/assets/dtc"))
            .first { it.isDirectory }
        val rowsOpens = AtomicInteger(0)
        val describer = DtcDescriber(
            open = { name ->
                if (name == "rows.tsv") rowsOpens.incrementAndGet()
                FileReader(File(dtcDir, name), Charsets.UTF_8)
            },
            autoType = { 260 },
            energy = { DtcEnergy.EV },
            dispatcher = Dispatchers.Unconfined,
        )
        val firstKey = DtcFound(0x712, DtcRow("B1108-11", 0x09, DtcKind.NOW), DtcBlockName(DtcBlock.BODY, 0x712))
        describer.describe(listOf(firstKey))
        val fillKeys = List(260) { i ->
            val code = String.format(java.util.Locale.US, "U%04X-00", i + 1)
            DtcFound(0x712, DtcRow(code, 0x09, DtcKind.NOW), DtcBlockName(DtcBlock.BODY, 0x712))
        }
        describer.describe(fillKeys)
        assertEquals("Cache must stay bounded at 256 entries", 256, describer.cacheSizeForTest())
        val opensBefore = rowsOpens.get()
        describer.describe(listOf(firstKey))
        assertEquals("Evicted oldest key must re-open rows.tsv", opensBefore + 1, rowsOpens.get())
    }
}
