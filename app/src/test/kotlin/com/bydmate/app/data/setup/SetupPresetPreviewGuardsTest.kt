package com.bydmate.app.data.setup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupPresetPreviewGuardsTest {

    @Test fun `exportJson omits out-of-range or inverted consumption thresholds and caps hide_in_apps so exported json always parses back`() {
        val preset = SetupPreset(
            name = "Sanitized",
            values = mapOf(
                SetupField.APP_UNITS to SetupValue.Str("km"),
                SetupField.BATTERY_CONSUMPTION_GOOD to SetupValue.FloatVal(25f),
                SetupField.BATTERY_CONSUMPTION_BAD to SetupValue.FloatVal(90f),
                SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList((1..70).map { "com.app.n$it" }),
            ),
        )
        val parsed = SetupPresetCodec.parse(SetupPresetCodec.exportJson(preset, "4.6.0"))
        assertTrue(parsed is SetupPresetParseResult.Ok)
        val values = (parsed as SetupPresetParseResult.Ok).preset.values
        assertEquals(SetupValue.Str("km"), values[SetupField.APP_UNITS])
        assertFalse(SetupField.BATTERY_CONSUMPTION_GOOD in values)
        assertFalse(SetupField.BATTERY_CONSUMPTION_BAD in values)
        val hideApps = (values[SetupField.WIDGET_HIDE_IN_APPS] as SetupValue.StrList).values
        assertEquals(SetupPresetCodec.MAX_HIDE_IN_APPS, hideApps.size)

        val inverted = SetupPreset(
            name = "Inverted",
            values = mapOf(
                SetupField.APP_UNITS to SetupValue.Str("km"),
                SetupField.BATTERY_CONSUMPTION_GOOD to SetupValue.FloatVal(30f),
                SetupField.BATTERY_CONSUMPTION_BAD to SetupValue.FloatVal(20f),
            ),
        )
        val invertedParsed = SetupPresetCodec.parse(SetupPresetCodec.exportJson(inverted, "4.6.0"))
        assertTrue(invertedParsed is SetupPresetParseResult.Ok)
        val invertedValues = (invertedParsed as SetupPresetParseResult.Ok).preset.values
        assertEquals(SetupValue.Str("km"), invertedValues[SetupField.APP_UNITS])
        assertFalse(SetupField.BATTERY_CONSUMPTION_GOOD in invertedValues)
        assertFalse(SetupField.BATTERY_CONSUMPTION_BAD in invertedValues)
    }

    @Test fun `preview skips route_navigator when chosen navigator package is not installed`() {
        val wazePreset = SetupPreset("Nav", mapOf(SetupField.SYSTEM_ROUTE_NAVIGATOR to SetupValue.Str("waze")))
        val current = mapOf(SetupField.SYSTEM_ROUTE_NAVIGATOR to SetupValue.Str("yandex"))
        val yandexOnlyEnv = SetupEnvironment(isPackageInstalled = { it == "ru.yandex.yandexnavi" })

        val wazePreview = SetupPresetCodec.preview(wazePreset, current, yandexOnlyEnv)
        assertTrue(SetupField.SYSTEM_ROUTE_NAVIGATOR in wazePreview.skippedFields)
        assertTrue(wazePreview.applicableChanges.isEmpty())
        assertTrue(SetupWarning.MissingPackage(SetupField.SYSTEM_ROUTE_NAVIGATOR, "com.waze") in wazePreview.warnings)

        val mapsPreset = SetupPreset("Maps", mapOf(SetupField.SYSTEM_ROUTE_NAVIGATOR to SetupValue.Str("maps")))
        val mapsAccepted = SetupPresetCodec.preview(
            mapsPreset,
            current,
            SetupEnvironment(isPackageInstalled = { it == "ru.yandex.yandexmaps" }),
        )
        assertFalse(SetupField.SYSTEM_ROUTE_NAVIGATOR in mapsAccepted.skippedFields)
        assertEquals(
            listOf(SetupChange(SetupField.SYSTEM_ROUTE_NAVIGATOR, SetupValue.Str("yandex"), SetupValue.Str("maps"))),
            mapsAccepted.applicableChanges,
        )

        val mapsSkipped = SetupPresetCodec.preview(mapsPreset, current, SetupEnvironment(isPackageInstalled = { false }))
        assertTrue(SetupField.SYSTEM_ROUTE_NAVIGATOR in mapsSkipped.skippedFields)
        assertTrue(mapsSkipped.applicableChanges.isEmpty())
        assertTrue(
            mapsSkipped.warnings.any {
                it is SetupWarning.MissingPackage && it.field == SetupField.SYSTEM_ROUTE_NAVIGATOR
            },
        )
    }

    @Test fun `preview skips blind_spot enabled true when camera or overlay permission is missing`() {
        val preset = SetupPreset("Blind", mapOf(SetupField.BLIND_SPOT_ENABLED to SetupValue.Bool(true)))
        val current = mapOf(SetupField.BLIND_SPOT_ENABLED to SetupValue.Bool(false))

        val noCamera = SetupPresetCodec.preview(
            preset,
            current,
            SetupEnvironment(hasCameraPermission = false, canDrawOverlays = true),
        )
        assertTrue(SetupField.BLIND_SPOT_ENABLED in noCamera.skippedFields)
        assertTrue(noCamera.applicableChanges.isEmpty())
        assertTrue(SetupWarning.BlindSpotPermissionRequired in noCamera.warnings)

        val noOverlay = SetupPresetCodec.preview(
            preset,
            current,
            SetupEnvironment(hasCameraPermission = true, canDrawOverlays = false),
        )
        assertTrue(SetupField.BLIND_SPOT_ENABLED in noOverlay.skippedFields)
        assertTrue(noOverlay.applicableChanges.isEmpty())
        assertTrue(SetupWarning.BlindSpotPermissionRequired in noOverlay.warnings)

        val allowed = SetupPresetCodec.preview(
            preset,
            current,
            SetupEnvironment(hasCameraPermission = true, canDrawOverlays = true),
        )
        assertEquals(
            listOf(SetupChange(SetupField.BLIND_SPOT_ENABLED, SetupValue.Bool(false), SetupValue.Bool(true))),
            allowed.applicableChanges,
        )
        assertFalse(SetupWarning.BlindSpotPermissionRequired in allowed.warnings)
    }

    @Test fun `preview skips non-empty widget hide_in_apps when every listed package is missing`() {
        val current = mapOf(SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(listOf("com.installed.a")))
        val env = SetupEnvironment(isPackageInstalled = { it == "com.installed.a" })

        val allMissing = SetupPresetCodec.preview(
            SetupPreset("HideMissing", mapOf(SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(listOf("com.missing.b")))),
            current,
            env,
        )
        assertTrue(SetupField.WIDGET_HIDE_IN_APPS in allMissing.skippedFields)
        assertTrue(allMissing.applicableChanges.isEmpty())
        assertTrue(SetupWarning.MissingPackage(SetupField.WIDGET_HIDE_IN_APPS, "com.missing.b") in allMissing.warnings)

        val explicitEmpty = SetupPresetCodec.preview(
            SetupPreset("ClearHide", mapOf(SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(emptyList()))),
            current,
            env,
        )
        assertFalse(SetupField.WIDGET_HIDE_IN_APPS in explicitEmpty.skippedFields)
        assertEquals(
            listOf(
                SetupChange(
                    SetupField.WIDGET_HIDE_IN_APPS,
                    SetupValue.StrList(listOf("com.installed.a")),
                    SetupValue.StrList(emptyList()),
                ),
            ),
            explicitEmpty.applicableChanges,
        )
    }

    @Test fun `preview emits RebootMayBeRequired when switching split from native to freeform while already enabled`() {
        val preset = SetupPreset("Freeform", mapOf(SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(false)))
        val current = mapOf(
            SetupField.SPLIT_ENABLED to SetupValue.Bool(true),
            SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(true),
            SetupField.CLUSTER_DIRECT_PROJECTION to SetupValue.Bool(false),
        )

        val legacyPreview = SetupPresetCodec.preview(
            preset,
            current,
            SetupEnvironment(platformizedSplitFirmware = false),
        )
        assertTrue(SetupWarning.RebootMayBeRequired in legacyPreview.warnings)

        val platformizedPreview = SetupPresetCodec.preview(
            preset,
            current,
            SetupEnvironment(platformizedSplitFirmware = true),
        )
        assertFalse(SetupWarning.RebootMayBeRequired in platformizedPreview.warnings)

        val directForcedButMirrorOff = SetupPresetCodec.preview(
            preset,
            current + (SetupField.CLUSTER_MIRROR_ENABLED to SetupValue.Bool(false)),
            SetupEnvironment(directProjectionForced = true, platformizedSplitFirmware = false),
        )
        assertTrue(SetupWarning.RebootMayBeRequired in directForcedButMirrorOff.warnings)
    }

    @Test fun `exportJson sanitizes deeply nested brackets in preset name so exported json parses back`() {
        val bracketName = "[".repeat(33) + "]".repeat(33)
        val preset = SetupPreset(
            name = bracketName,
            values = mapOf(SetupField.APP_UNITS to SetupValue.Str("km")),
        )
        val json = SetupPresetCodec.exportJson(preset, "4.6.0")
        val parsed = SetupPresetCodec.parse(json)
        assertTrue("Expected Ok for bracket-heavy preset name, got $parsed", parsed is SetupPresetParseResult.Ok)
    }

    @Test fun `preview accepts yandex navigator when only rustore package is installed`() {
        val preset = SetupPreset("Nav", mapOf(SetupField.SYSTEM_ROUTE_NAVIGATOR to SetupValue.Str("yandex")))
        val current = mapOf(SetupField.SYSTEM_ROUTE_NAVIGATOR to SetupValue.Str("dgis"))
        val rustoreEnv = SetupEnvironment(isPackageInstalled = { it == "ru.yandex.yandexnavi.rustore" })

        val preview = SetupPresetCodec.preview(preset, current, rustoreEnv)
        assertFalse(SetupField.SYSTEM_ROUTE_NAVIGATOR in preview.skippedFields)
        assertEquals(
            listOf(SetupChange(SetupField.SYSTEM_ROUTE_NAVIGATOR, SetupValue.Str("dgis"), SetupValue.Str("yandex"))),
            preview.applicableChanges,
        )
    }
}
