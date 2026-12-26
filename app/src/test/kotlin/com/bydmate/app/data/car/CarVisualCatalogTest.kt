package com.bydmate.app.data.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CarVisualCatalogTest {

    private fun loadModelsTsvAutoTypes(): List<Int> {
        val candidates = listOf(
            File("src/main/assets/dtc/models.tsv"),
            File("app/src/main/assets/dtc/models.tsv"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("models.tsv not found in ${candidates.map { it.absolutePath }}")
        return file.readLines().mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                null
            } else {
                trimmed.substringBefore('\t').trim().toIntOrNull()
            }
        }
    }

    @Test
    fun `CarPresetId defines 20 valid entries with unique keys and drawables`() {
        val entries = CarPresetId.entries
        assertEquals(20, entries.size)
        assertEquals(20, entries.map { it.key }.toSet().size)
        assertEquals(20, entries.map { it.drawableRes }.toSet().size)

        for (preset in entries) {
            assertTrue("blank key for $preset", preset.key.isNotBlank())
            assertTrue("blank displayName for $preset", preset.displayName.isNotBlank())
            assertNotEquals("zero drawableRes for $preset", 0, preset.drawableRes)
            assertEquals(preset, CarPresetId.fromKey(preset.key))
        }

        assertEquals(CarPresetId.SEAL_06_GT, CarPresetId.fromKey("seal_06_gt"))
        assertEquals("Seal 06 GT", CarPresetId.SEAL_06_GT.displayName)
        assertEquals(CarPresetId.DENZA_N9, CarPresetId.fromKey("denza_n9"))
        assertEquals("Denza N9", CarPresetId.DENZA_N9.displayName)
        assertFalse(
            "Denza N9 is an SUV, not a sedan/hatch",
            CarPresetId.DENZA_N9 in com.bydmate.app.domain.yearinreview.YearInReviewCalculator.SEDAN_HATCH_PRESETS,
        )
        assertNull(CarPresetId.fromKey(null))
        assertNull(CarPresetId.fromKey("unknown"))
    }

    @Test
    fun `DashboardBgMode fromKey round-trips all modes and defaults unknown to AUTO`() {
        assertEquals(4, DashboardBgMode.entries.size)
        for (mode in DashboardBgMode.entries) {
            assertEquals(mode, DashboardBgMode.fromKey(mode.key))
        }
        assertEquals(DashboardBgMode.AUTO, DashboardBgMode.fromKey(null))
        assertEquals(DashboardBgMode.AUTO, DashboardBgMode.fromKey("unknown"))
    }

    @Test
    fun `all 65 AutoType codes from models tsv are mapped to specific presets and labels`() {
        val codes = loadModelsTsvAutoTypes()
        assertEquals(65, codes.size)

        val unmodeledAutoTypes = setOf(213, 152)
        val mapped = CarVisualCatalog.allMappedAutoTypes()
        for (code in codes) {
            if (code in unmodeledAutoTypes) {
                assertFalse("Unmodeled AutoType $code should not be in allMappedAutoTypes()", code in mapped)
                assertEquals("Unmodeled AutoType $code", CarPresetId.GENERIC_SUV, CarVisualCatalog.presetForAutoType(code))
                assertNull("Unmodeled AutoType $code label", CarVisualCatalog.modelLabelForAutoType(code))
            } else {
                assertTrue("AutoType $code missing from allMappedAutoTypes()", code in mapped)
                val preset = CarVisualCatalog.presetForAutoType(code)
                assertNotEquals("AutoType $code mapped to GENERIC_SUV", CarPresetId.GENERIC_SUV, preset)
                val label = CarVisualCatalog.modelLabelForAutoType(code)
                assertNotNull("AutoType $code has null modelLabelForAutoType", label)
                assertTrue("AutoType $code has blank modelLabelForAutoType", requireNotNull(label).isNotBlank())
            }
        }
    }

    @Test
    fun `representative AutoType codes map to expected car presets`() {
        val expected = mapOf(
            CarPresetId.LEOPARD_3 to listOf(260, 164, 357),
            CarPresetId.LEOPARD_5 to listOf(153, 376),
            CarPresetId.LEOPARD_8 to listOf(155, 447),
            CarPresetId.SONG_L to listOf(265),
            CarPresetId.SONG_PLUS to listOf(162, 173, 243, 330),
            CarPresetId.YUAN_PLUS to listOf(91),
            CarPresetId.YUAN_UP to listOf(345, 418),
            CarPresetId.TANG to listOf(52, 156, 223, 125),
            CarPresetId.HAN to listOf(121, 264),
            CarPresetId.DOLPHIN to listOf(127, 218),
            CarPresetId.SEAL to listOf(138, 216),
            CarPresetId.SEALION_07 to listOf(182, 286),
            CarPresetId.DENZA_D9 to listOf(56, 408, 180),
            CarPresetId.DENZA_Z9GT to listOf(170, 229),
        )

        for ((preset, codes) in expected) {
            for (code in codes) {
                assertEquals("AutoType $code", preset, CarVisualCatalog.presetForAutoType(code))
            }
        }
    }

    @Test
    fun `unknown and sentinel AutoType codes fall back to GENERIC_SUV and null label`() {
        val sentinels = listOf<Int?>(null, 0, 255, 65535, -1, 99999)
        for (code in sentinels) {
            assertEquals("sentinel $code", CarPresetId.GENERIC_SUV, CarVisualCatalog.presetForAutoType(code))
            assertNull("sentinel $code", CarVisualCatalog.modelLabelForAutoType(code))
        }
    }

    @Test
    fun `DashboardBgState resolvedVisual handles NONE AUTO PRESET and CUSTOM_PHOTO modes`() {
        assertEquals(
            ResolvedDashboardBg.None,
            DashboardBgState(
                mode = DashboardBgMode.NONE,
                manualPreset = CarPresetId.SEAL,
                detectedAutoType = 260,
                customPhotoPath = "/tmp/dashboard_custom_bg.webp",
                customPhotoRevision = 5L,
            ).resolvedVisual(),
        )

        assertEquals(
            ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3),
            DashboardBgState(mode = DashboardBgMode.AUTO, detectedAutoType = 260).resolvedVisual(),
        )
        assertEquals(
            ResolvedDashboardBg.Preset(CarPresetId.GENERIC_SUV),
            DashboardBgState(mode = DashboardBgMode.AUTO, detectedAutoType = null).resolvedVisual(),
        )

        assertEquals(
            ResolvedDashboardBg.Preset(CarPresetId.SEAL),
            DashboardBgState(
                mode = DashboardBgMode.PRESET,
                manualPreset = CarPresetId.SEAL,
                detectedAutoType = 260,
            ).resolvedVisual(),
        )
        assertEquals(
            ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3),
            DashboardBgState(
                mode = DashboardBgMode.PRESET,
                manualPreset = null,
                detectedAutoType = 260,
            ).resolvedVisual(),
        )

        assertEquals(
            ResolvedDashboardBg.CustomPhoto("/tmp/dashboard_custom_bg.webp", 7L),
            DashboardBgState(
                mode = DashboardBgMode.CUSTOM_PHOTO,
                detectedAutoType = 260,
                customPhotoPath = "/tmp/dashboard_custom_bg.webp",
                customPhotoRevision = 7L,
            ).resolvedVisual(),
        )
        assertEquals(
            ResolvedDashboardBg.Preset(CarPresetId.LEOPARD_3),
            DashboardBgState(
                mode = DashboardBgMode.CUSTOM_PHOTO,
                detectedAutoType = 260,
                customPhotoPath = null,
            ).resolvedVisual(),
        )
    }
}
