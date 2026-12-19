package com.bydmate.app.data.setup

import com.bydmate.app.data.backup.BackupParts
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSide
import com.bydmate.app.ui.widget.WidgetTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("LargeClass") // flat codec + preview contract covering all 64 allowlisted fields
class SetupPresetCodecTest {

    @Suppress("LongMethod") // flat fixture table covering all 64 allowlisted setup fields
    private fun full64Values(): Map<SetupField, SetupValue> = mapOf(
        SetupField.APP_LANGUAGE to SetupValue.Str("ru"),
        SetupField.APP_FONT_SCALE to SetupValue.FloatVal(1.15f),
        SetupField.APP_UNITS to SetupValue.Str("km"),
        SetupField.APP_PRESSURE_UNIT to SetupValue.Str("bar"),
        SetupField.APP_CURRENCY to SetupValue.Str("CUSTOM"),
        SetupField.APP_CURRENCY_CUSTOM to SetupValue.Str("Br"),
        SetupField.APP_MAP_TILE_SOURCE to SetupValue.Str("osm"),
        SetupField.APP_AUTO_CHECK_UPDATES to SetupValue.Bool(true),
        SetupField.APP_QUIET_NOTIFICATION to SetupValue.Bool(false),
        SetupField.BATTERY_CHARGE_CONNECTOR to SetupValue.Str("gbt"),
        SetupField.BATTERY_CONSUMPTION_GOOD to SetupValue.FloatVal(18.5f),
        SetupField.BATTERY_CONSUMPTION_BAD to SetupValue.FloatVal(28.0f),
        SetupField.BATTERY_RANGE_CALC_METHOD to SetupValue.Str("auto"),
        SetupField.WIDGET_ENABLED to SetupValue.Bool(true),
        SetupField.WIDGET_ALPHA to SetupValue.FloatVal(0.85f),
        SetupField.WIDGET_SCALE to SetupValue.FloatVal(1.2f),
        SetupField.WIDGET_HIDE_ON_YOUTUBE to SetupValue.Bool(true),
        SetupField.WIDGET_HOME_ONLY to SetupValue.Bool(false),
        SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(
            listOf("com.example.b", "com.example.a", "com.example.b"),
        ),
        SetupField.WIDGET_LEFT_TAP_ZONING to SetupValue.Bool(true),
        SetupField.WIDGET_LEFT_TAP_MODE to SetupValue.Str("APP"),
        SetupField.WIDGET_LEFT_TAP_APP_PKG to SetupValue.Str("ru.yandex.yandexnavi"),
        SetupField.WIDGET_BUTTONS_ENABLED to SetupValue.Bool(true),
        SetupField.WIDGET_VISIBILITY_MODE to SetupValue.Str("whitelist"),
        SetupField.WIDGET_SHOW_IN_APPS to SetupValue.StrList(
            listOf("ru.yandex.yandexnavi", "com.two.gis"),
        ),
        SetupField.WIDGET_WHITELIST_HOME to SetupValue.Bool(true),
        SetupField.WIDGET_THEME to SetupValue.Str("calm"),
        SetupField.CLUSTER_MIRROR_ENABLED to SetupValue.Bool(true),
        SetupField.CLUSTER_DIRECT_PROJECTION to SetupValue.Bool(true),
        SetupField.CLUSTER_AUTO_CONTAINER to SetupValue.Bool(true),
        SetupField.CLUSTER_PREFER_FULL_DISPLAY to SetupValue.Bool(false),
        SetupField.CLUSTER_MUSIC_CARD to SetupValue.Bool(true),
        SetupField.CLUSTER_TARGET_PACKAGE to SetupValue.Str("ru.yandex.yandexnavi"),
        SetupField.CLUSTER_WIDTH_PCT to SetupValue.IntVal(80),
        SetupField.CLUSTER_HEIGHT_PCT to SetupValue.IntVal(90),
        SetupField.CLUSTER_OFFSET_X_PCT to SetupValue.IntVal(50),
        SetupField.CLUSTER_OFFSET_Y_PCT to SetupValue.IntVal(50),
        SetupField.CLUSTER_SCALE_PCT to SetupValue.IntVal(100),
        SetupField.HUD_ENABLED to SetupValue.Bool(true),
        SetupField.HUD_SPEED_SIGN to SetupValue.Bool(true),
        SetupField.HUD_MODE to SetupValue.IntVal(2),
        SetupField.BLIND_SPOT_ENABLED to SetupValue.Bool(true),
        SetupField.BLIND_SPOT_THRESHOLD_KMH to SetupValue.IntVal(20),
        SetupField.BLIND_SPOT_PIP_WIDTH_PCT to SetupValue.IntVal(36),
        SetupField.BLIND_SPOT_MAX_SHOW_SEC to SetupValue.IntVal(15),
        SetupField.BLIND_SPOT_BSD_GLOW to SetupValue.Bool(true),
        SetupField.BLIND_SPOT_BOTH_ON_MAIN to SetupValue.Bool(true),
        SetupField.BLIND_SPOT_BOTH_ON_CLUSTER to SetupValue.Bool(false),
        SetupField.BLIND_SPOT_PIP_ROTATE_90 to SetupValue.Bool(false),
        SetupField.SPLIT_ENABLED to SetupValue.Bool(true),
        SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(false),
        SetupField.SPLIT_WIDE_PKG to SetupValue.Str("ru.yandex.yandexnavi"),
        SetupField.SPLIT_NARROW_PKG to SetupValue.Str("ru.yandex.music"),
        SetupField.SPLIT_NARROW_SIDE to SetupValue.Str("right"),
        SetupField.SYSTEM_KNOB_PLAY_PAUSE to SetupValue.Bool(true),
        SetupField.SYSTEM_ADB_RESTORE_ENABLED to SetupValue.Bool(false),
        SetupField.SYSTEM_ROUTE_NAVIGATOR to SetupValue.Str("yandex"),
        SetupField.ASSISTANT_VOICE_LANGUAGE to SetupValue.Str("ru"),
        SetupField.ASSISTANT_AGENT_GENDER to SetupValue.Str("m"),
        SetupField.ASSISTANT_AGENT_PERSONA to SetupValue.Str("navigator"),
        SetupField.ASSISTANT_CLOSE_AFTER_COMMAND to SetupValue.Bool(true),
        SetupField.ASSISTANT_TTS_ENABLED to SetupValue.Bool(true),
        SetupField.ASSISTANT_TTS_RATE to SetupValue.FloatVal(1.1f),
        SetupField.ASSISTANT_TTS_LIVELINESS to SetupValue.IntVal(40),
    )

    private fun presetJson(
        settings: JSONObject,
        name: String = "Highway",
        version: Int = 1,
        format: String = SetupPresetCodec.FORMAT,
    ): String = JSONObject().apply {
        put("format", format)
        put("version", version)
        put("app_version", "4.6.0")
        put("name", name)
        put("settings", settings)
    }.toString()

    private fun singleSectionJson(section: SetupSection, block: JSONObject.() -> Unit): String =
        presetJson(JSONObject().put(section.jsonKey, JSONObject().apply(block)))

    private fun assertInvalid(text: String) {
        assertEquals(text, SetupPresetParseResult.Invalid, SetupPresetCodec.parse(text))
    }

    // --- Export & Round-trip ---

    @Test fun `export header and full 64-field round-trip`() {
        val input = SetupPreset(name = "Трасса", values = full64Values())
        assertEquals(SetupField.entries.size, input.values.size)

        val json = SetupPresetCodec.exportJson(input, "4.6.0")
        val root = JSONObject(json)
        assertEquals("bydmate_setup", root.getString("format"))
        assertEquals(1, root.getInt("version"))
        assertEquals("4.6.0", root.getString("app_version"))
        assertEquals("Трасса", root.getString("name"))
        assertTrue(root.getJSONObject("settings").length() > 0)

        val parsed = SetupPresetCodec.parse(json) as SetupPresetParseResult.Ok
        assertEquals("Трасса", parsed.preset.name)
        assertTrue(parsed.preset.ignoredKeys.isEmpty())
        assertEquals(64, parsed.preset.values.size)

        assertEquals(
            SetupValue.StrList(listOf("com.example.a", "com.example.b")),
            parsed.preset.values[SetupField.WIDGET_HIDE_IN_APPS],
        )
        assertEquals(SetupValue.Str("whitelist"), parsed.preset.values[SetupField.WIDGET_VISIBILITY_MODE])
        assertTrue(
            SetupPresetCodec.valuesEqual(
                SetupValue.StrList(listOf("ru.yandex.yandexnavi", "com.two.gis")),
                parsed.preset.values[SetupField.WIDGET_SHOW_IN_APPS],
            ),
        )
        assertEquals(SetupValue.Bool(true), parsed.preset.values[SetupField.WIDGET_WHITELIST_HOME])
        assertEquals(SetupValue.Str("CUSTOM"), parsed.preset.values[SetupField.APP_CURRENCY])
        assertEquals(SetupValue.Str("Br"), parsed.preset.values[SetupField.APP_CURRENCY_CUSTOM])
        assertEquals(SetupValue.Bool(true), parsed.preset.values[SetupField.BLIND_SPOT_BOTH_ON_MAIN])
        assertEquals(SetupValue.Bool(false), parsed.preset.values[SetupField.BLIND_SPOT_BOTH_ON_CLUSTER])

        for (field in SetupField.entries) {
            val expected = if (field == SetupField.WIDGET_HIDE_IN_APPS) {
                SetupValue.StrList(listOf("com.example.a", "com.example.b"))
            } else {
                input.values.getValue(field)
            }
            assertTrue(
                "Mismatch for ${field.fullKey}",
                SetupPresetCodec.valuesEqual(expected, parsed.preset.values[field]),
            )
        }
    }

    @Test fun `valuesEqual handles float tolerance and unordered string lists`() {
        assertTrue(SetupPresetCodec.valuesEqual(SetupValue.FloatVal(0.8f), SetupValue.FloatVal(0.8005f)))
        assertFalse(SetupPresetCodec.valuesEqual(SetupValue.FloatVal(0.8f), SetupValue.FloatVal(0.81f)))
        assertTrue(
            SetupPresetCodec.valuesEqual(
                SetupValue.StrList(listOf("com.b", "com.a")),
                SetupValue.StrList(listOf("com.a", "com.b")),
            ),
        )
        assertTrue(SetupPresetCodec.valuesEqual(null, null))
        assertFalse(SetupPresetCodec.valuesEqual(null, SetupValue.Str("x")))
    }

    // --- Security / Exclusion Invariant ---

    @Test fun `security exclusion invariant holds for all 64 fields`() {
        assertEquals(64, SetupField.entries.size)
        val forbiddenKeys = setOf(
            "battery_capacity_kwh",
            "home_tariff",
            "dc_tariff",
            "trip_cost_tariff",
            "auto_backup_period",
            "auto_backup_parts",
            "trigger_keycode",
            "voice_keycode",
            "steering_keycode",
            "widget_x",
            "widget_y",
            "pip_x_px",
            "disable_native_assistant",
            "agent_name",
            "tts_voice",
            "tts_source",
        )
        val excluded = BackupParts.KEYS_SETTINGS_KEYS +
            BackupParts.RUNTIME_SETTINGS_KEYS +
            BackupParts.TABLES_SETTINGS_KEYS +
            forbiddenKeys

        for (field in SetupField.entries) {
            assertFalse("jsonKey ${field.jsonKey} is forbidden", field.jsonKey in excluded)
            assertFalse("fullKey ${field.fullKey} is forbidden", field.fullKey in excluded)
        }
    }

    // --- Envelope & Limits ---

    @Test fun `rejects malformed json, wrong format, invalid version, missing or empty settings`() {
        assertInvalid("not json")
        assertInvalid("{")
        assertInvalid(presetJson(JSONObject().put("app", JSONObject().put("language", "en")), format = "bydmate_rule"))
        assertInvalid("""{"version":1,"name":"X","settings":{"app":{"language":"en"}}}""")
        assertInvalid("""{"format":"bydmate_setup","name":"X","settings":{"app":{"language":"en"}}}""")
        assertInvalid(presetJson(JSONObject().put("app", JSONObject().put("language", "en")), version = 0))
        assertInvalid(presetJson(JSONObject().put("app", JSONObject().put("language", "en")), version = -1))
        assertInvalid("""{"format":"bydmate_setup","version":1,"name":"X"}""")
        assertInvalid(presetJson(JSONObject()))
        assertInvalid("""{"format":"bydmate_setup","version":1,"name":"X","settings":[]}""")
    }

    @Test fun `rejects overly nested json and strings exceeding 8 KiB`() {
        val base = singleSectionJson(SetupSection.APP) { put("language", "en") }
        val deep = base.replace(""""language":"en"""", """"language":"en","nest":""" + "[".repeat(35) + "]".repeat(35))
        assertInvalid(deep)

        val tooLongName = singleSectionJson(SetupSection.APP) { put("language", "en") }
            .replace(""""name":"Highway"""", """"name":"${"a".repeat(8 * 1024 + 1)}"""")
        assertInvalid(tooLongName)
    }

    @Test fun `future version returns NewerVersion`() {
        val v2 = presetJson(
            JSONObject().put("app", JSONObject().put("language", "en")),
            version = 2,
        )
        assertEquals(SetupPresetParseResult.NewerVersion, SetupPresetCodec.parse(v2))
    }

    // --- Unknown keys ---

    @Test fun `unknown section and unknown fields are ignored and recorded`() {
        val text = presetJson(
            JSONObject().apply {
                put("evil", JSONObject().put("x", 1))
                put(
                    "app",
                    JSONObject().apply {
                        put("language", "en")
                        put("openrouter_api_key", "sk-123")
                        put("auto_backup_period", "daily")
                    },
                )
            },
        )
        val parsed = SetupPresetCodec.parse(text) as SetupPresetParseResult.Ok
        assertEquals(mapOf(SetupField.APP_LANGUAGE to SetupValue.Str("en")), parsed.preset.values)
        assertTrue(parsed.preset.ignoredKeys.any { it == "evil" || it.startsWith("evil.") })
        assertTrue(parsed.preset.ignoredKeys.any { it.contains("openrouter_api_key") })
        assertTrue(parsed.preset.ignoredKeys.any { it.contains("auto_backup_period") })
    }

    @Test fun `file containing only unknown keys is Invalid`() {
        assertInvalid(presetJson(JSONObject().put("evil", JSONObject().put("x", 1))))
        assertInvalid(
            presetJson(
                JSONObject().put(
                    "app",
                    JSONObject().put("openrouter_api_key", "sk-123").put("auto_backup_period", "daily"),
                ),
            ),
        )
    }

    // --- Per-field Validation ---

    @Test fun `rejects invalid app fields`() {
        assertInvalid(singleSectionJson(SetupSection.APP) { put("language", "fr") })
        assertInvalid(singleSectionJson(SetupSection.APP) { put("font_scale", 1.5) })
        assertInvalid(singleSectionJson(SetupSection.APP) { put("units", "yards") })
        assertInvalid(singleSectionJson(SetupSection.APP) { put("pressure_unit", "kpa") })
        assertInvalid(singleSectionJson(SetupSection.APP) { put("currency", "XYZ") })
        assertInvalid(singleSectionJson(SetupSection.APP) { put("map_tile_source", "google") })
    }

    @Test fun `rejects invalid currency and currency_custom combinations`() {
        assertInvalid(singleSectionJson(SetupSection.APP) { put("currency", "CUSTOM") })
        assertInvalid(
            singleSectionJson(SetupSection.APP) {
                put("currency", "CUSTOM")
                put("currency_custom", "   ")
            },
        )
        assertInvalid(
            singleSectionJson(SetupSection.APP) {
                put("currency", "CUSTOM")
                put("currency_custom", "123456789")
            },
        )
        assertInvalid(singleSectionJson(SetupSection.APP) { put("currency_custom", "Br") })
        assertInvalid(
            singleSectionJson(SetupSection.APP) {
                put("currency", "RUB")
                put("currency_custom", "Br")
            },
        )
    }

    @Test fun `rejects invalid battery consumption thresholds`() {
        assertInvalid(singleSectionJson(SetupSection.BATTERY) { put("consumption_good", 3.0) })
        assertInvalid(singleSectionJson(SetupSection.BATTERY) { put("consumption_bad", 90.0) })
        assertInvalid(
            singleSectionJson(SetupSection.BATTERY) {
                put("consumption_good", 25.0)
                put("consumption_bad", 20.0)
            },
        )
    }

    @Test fun `rejects invalid widget fields`() {
        assertInvalid(singleSectionJson(SetupSection.WIDGET) { put("alpha", 0.2) })
        assertInvalid(singleSectionJson(SetupSection.WIDGET) { put("scale", 2.5) })
        val tooManyApps = JSONArray((1..65).map { "com.example.app$it" })
        assertInvalid(singleSectionJson(SetupSection.WIDGET) { put("hide_in_apps", tooManyApps) })
        assertInvalid(
            singleSectionJson(SetupSection.WIDGET) {
                put("hide_in_apps", JSONArray().put("not a pkg"))
            },
        )
        assertInvalid(singleSectionJson(SetupSection.WIDGET) { put("left_tap_mode", "OTHER") })
        assertInvalid(singleSectionJson(SetupSection.WIDGET) { put("visibility_mode", "custom") })
        assertInvalid(singleSectionJson(SetupSection.WIDGET) { put("visibility_mode", 123) })
        assertInvalid(singleSectionJson(SetupSection.WIDGET) { put("show_in_apps", tooManyApps) })
        assertInvalid(
            singleSectionJson(SetupSection.WIDGET) {
                put("show_in_apps", JSONArray().put("not a pkg"))
            },
        )
        assertInvalid(singleSectionJson(SetupSection.WIDGET) { put("whitelist_home", "yes") })
    }

    @Test fun `accepts every widget theme and rejects an unknown one`() {
        for (theme in WidgetTheme.entries) {
            val parsed = SetupPresetCodec.parse(
                singleSectionJson(SetupSection.WIDGET) { put("theme", theme.key) },
            ) as SetupPresetParseResult.Ok
            assertEquals(SetupValue.Str(theme.key), parsed.preset.values[SetupField.WIDGET_THEME])
        }
        assertInvalid(singleSectionJson(SetupSection.WIDGET) { put("theme", "bogus") })
    }

    @Test fun `accepts all valid widget visibility_mode values and export drops invalid ones`() {
        for (mode in listOf("all", "blacklist", "whitelist")) {
            val parsed = SetupPresetCodec.parse(
                singleSectionJson(SetupSection.WIDGET) { put("visibility_mode", mode) },
            ) as SetupPresetParseResult.Ok
            assertEquals(SetupValue.Str(mode), parsed.preset.values[SetupField.WIDGET_VISIBILITY_MODE])
        }

        val exported = SetupPresetCodec.exportJson(
            SetupPreset(
                name = "BadMode",
                values = mapOf(
                    SetupField.WIDGET_VISIBILITY_MODE to SetupValue.Str("bogus"),
                    SetupField.WIDGET_ENABLED to SetupValue.Bool(true),
                ),
            ),
            "4.6.0",
        )
        val reparsed = SetupPresetCodec.parse(exported) as SetupPresetParseResult.Ok
        assertNull(reparsed.preset.values[SetupField.WIDGET_VISIBILITY_MODE])
        assertEquals(SetupValue.Bool(true), reparsed.preset.values[SetupField.WIDGET_ENABLED])
    }

    @Test fun `rejects invalid cluster and hud fields`() {
        assertInvalid(singleSectionJson(SetupSection.CLUSTER) { put("width_pct", 10) })
        assertInvalid(singleSectionJson(SetupSection.CLUSTER) { put("offset_x_pct", 101) })
        assertInvalid(singleSectionJson(SetupSection.CLUSTER) { put("scale_pct", 40) })
        assertInvalid(singleSectionJson(SetupSection.CLUSTER) { put("target_package", "not a pkg") })
        assertInvalid(singleSectionJson(SetupSection.HUD) { put("mode", 0) })
        assertInvalid(singleSectionJson(SetupSection.HUD) { put("mode", 4) })
    }

    @Test fun `rejects invalid blind_spot, split, system and assistant fields`() {
        assertInvalid(singleSectionJson(SetupSection.BLIND_SPOT) { put("threshold_kmh", 61) })
        assertInvalid(singleSectionJson(SetupSection.BLIND_SPOT) { put("pip_width_pct", 15) })
        assertInvalid(singleSectionJson(SetupSection.BLIND_SPOT) { put("max_show_sec", 61) })
        assertInvalid(
            singleSectionJson(SetupSection.BLIND_SPOT) {
                put("both_on_main", true)
                put("both_on_cluster", true)
            },
        )
        assertInvalid(
            singleSectionJson(SetupSection.SPLIT) {
                put("wide_pkg", "com.example.same")
                put("narrow_pkg", "com.example.same")
            },
        )
        assertInvalid(singleSectionJson(SetupSection.SPLIT) { put("narrow_side", "top") })
        assertInvalid(singleSectionJson(SetupSection.SYSTEM) { put("route_navigator", "apple") })
        assertInvalid(singleSectionJson(SetupSection.ASSISTANT) { put("voice_language", "jp") })
        assertInvalid(singleSectionJson(SetupSection.ASSISTANT) { put("agent_gender", "x") })
        assertInvalid(singleSectionJson(SetupSection.ASSISTANT) { put("agent_persona", "pirate") })
        assertInvalid(singleSectionJson(SetupSection.ASSISTANT) { put("tts_rate", 0.5) })
        assertInvalid(singleSectionJson(SetupSection.ASSISTANT) { put("tts_liveliness", 101) })
    }

    // --- Preview Diff & Warning Rules ---

    @Test fun `preview counts unchanged float within tolerance and unordered StrList`() {
        val preset = SetupPreset(
            name = "Same",
            values = mapOf(
                SetupField.WIDGET_ALPHA to SetupValue.FloatVal(0.8005f),
                SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(listOf("com.a", "com.b")),
                SetupField.HUD_MODE to SetupValue.IntVal(2),
            ),
        )
        val current = mapOf(
            SetupField.WIDGET_ALPHA to SetupValue.FloatVal(0.8f),
            SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(listOf("com.b", "com.a")),
            SetupField.HUD_MODE to SetupValue.IntVal(1),
        )

        val preview = SetupPresetCodec.preview(preset, current)
        assertEquals(2, preview.unchangedCount)
        assertEquals(listOf(SetupChange(SetupField.HUD_MODE, SetupValue.IntVal(1), SetupValue.IntVal(2))), preview.applicableChanges)
    }

    @Test fun `preview setting blind spot both_on_main implies turning off both_on_cluster`() {
        val preset = SetupPreset(
            name = "MainCam",
            values = mapOf(SetupField.BLIND_SPOT_BOTH_ON_MAIN to SetupValue.Bool(true)),
        )
        val current = mapOf(
            SetupField.BLIND_SPOT_BOTH_ON_MAIN to SetupValue.Bool(false),
            SetupField.BLIND_SPOT_BOTH_ON_CLUSTER to SetupValue.Bool(true),
        )

        val preview = SetupPresetCodec.preview(preset, current)
        assertTrue(
            SetupChange(SetupField.BLIND_SPOT_BOTH_ON_MAIN, SetupValue.Bool(false), SetupValue.Bool(true)) in preview.applicableChanges,
        )
        assertTrue(
            SetupChange(SetupField.BLIND_SPOT_BOTH_ON_CLUSTER, SetupValue.Bool(true), SetupValue.Bool(false)) in preview.applicableChanges,
        )
    }

    @Test fun `preview skips uninstalled left tap and cluster target packages`() {
        val preset = SetupPreset(
            name = "Pkgs",
            values = mapOf(
                SetupField.WIDGET_LEFT_TAP_APP_PKG to SetupValue.Str("com.missing.left"),
                SetupField.CLUSTER_TARGET_PACKAGE to SetupValue.Str("com.missing.cluster"),
            ),
        )
        val env = SetupEnvironment(isPackageInstalled = { false })

        val preview = SetupPresetCodec.preview(preset, emptyMap(), env)
        assertTrue(SetupField.WIDGET_LEFT_TAP_APP_PKG in preview.skippedFields)
        assertTrue(SetupField.CLUSTER_TARGET_PACKAGE in preview.skippedFields)
        assertTrue(preview.applicableChanges.isEmpty())
        assertTrue(SetupWarning.MissingPackage(SetupField.WIDGET_LEFT_TAP_APP_PKG, "com.missing.left") in preview.warnings)
        assertTrue(SetupWarning.MissingPackage(SetupField.CLUSTER_TARGET_PACKAGE, "com.missing.cluster") in preview.warnings)
    }

    @Test fun `preview skips all split pair fields when wide or narrow package is missing`() {
        val preset = SetupPreset(
            name = "Split",
            values = mapOf(
                SetupField.SPLIT_WIDE_PKG to SetupValue.Str("com.missing.wide"),
                SetupField.SPLIT_NARROW_PKG to SetupValue.Str("com.installed.narrow"),
                SetupField.SPLIT_NARROW_SIDE to SetupValue.Str("left"),
            ),
        )
        val env = SetupEnvironment(isPackageInstalled = { it == "com.installed.narrow" })

        val preview = SetupPresetCodec.preview(preset, emptyMap(), env)
        assertTrue(SetupField.SPLIT_WIDE_PKG in preview.skippedFields)
        assertTrue(SetupField.SPLIT_NARROW_PKG in preview.skippedFields)
        assertTrue(SetupField.SPLIT_NARROW_SIDE in preview.skippedFields)
        assertTrue(preview.applicableChanges.isEmpty())
        assertNull(preview.resolvedSplitPair)
        assertTrue(SetupWarning.MissingPackage(SetupField.SPLIT_WIDE_PKG, "com.missing.wide") in preview.warnings)

        val narrowMissingPreset = SetupPreset(
            name = "Split2",
            values = mapOf(
                SetupField.SPLIT_WIDE_PKG to SetupValue.Str("com.installed.wide"),
                SetupField.SPLIT_NARROW_PKG to SetupValue.Str("com.missing.narrow"),
                SetupField.SPLIT_NARROW_SIDE to SetupValue.Str("right"),
            ),
        )
        val env2 = SetupEnvironment(isPackageInstalled = { it == "com.installed.wide" })
        val preview2 = SetupPresetCodec.preview(narrowMissingPreset, emptyMap(), env2)
        assertTrue(SetupField.SPLIT_WIDE_PKG in preview2.skippedFields)
        assertTrue(SetupField.SPLIT_NARROW_PKG in preview2.skippedFields)
        assertTrue(SetupField.SPLIT_NARROW_SIDE in preview2.skippedFields)
        assertNull(preview2.resolvedSplitPair)
        assertTrue(SetupWarning.MissingPackage(SetupField.SPLIT_NARROW_PKG, "com.missing.narrow") in preview2.warnings)
    }

    @Test fun `preview partial split wide_pkg without current pair skips as incompatible`() {
        val preset = SetupPreset(
            name = "PartialSplit",
            values = mapOf(SetupField.SPLIT_WIDE_PKG to SetupValue.Str("com.installed.c")),
        )
        val preview = SetupPresetCodec.preview(preset, emptyMap())
        assertTrue(SetupField.SPLIT_WIDE_PKG in preview.skippedFields)
        assertNull(preview.resolvedSplitPair)
        assertTrue(SetupWarning.IncompatibleWithCurrentState(SetupField.SPLIT_WIDE_PKG) in preview.warnings)
    }

    @Test fun `preview partial split wide_pkg merges with existing split pair`() {
        val preset = SetupPreset(
            name = "PartialSplit",
            values = mapOf(SetupField.SPLIT_WIDE_PKG to SetupValue.Str("com.c")),
        )
        val current = mapOf(
            SetupField.SPLIT_NARROW_PKG to SetupValue.Str("com.a"),
            SetupField.SPLIT_WIDE_PKG to SetupValue.Str("com.b"),
            SetupField.SPLIT_NARROW_SIDE to SetupValue.Str("right"),
        )

        val preview = SetupPresetCodec.preview(preset, current)
        assertEquals(
            listOf(SetupChange(SetupField.SPLIT_WIDE_PKG, SetupValue.Str("com.b"), SetupValue.Str("com.c"))),
            preview.applicableChanges,
        )
        assertEquals(
            SplitPair(narrowPkg = "com.a", widePkg = "com.c", narrowSide = SplitSide.RIGHT),
            preview.resolvedSplitPair,
        )
    }

    @Test fun `preview filters uninstalled packages from widget hide_in_apps`() {
        val preset = SetupPreset(
            name = "HideApps",
            values = mapOf(
                SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(listOf("com.keep", "com.gone")),
            ),
        )
        val env = SetupEnvironment(isPackageInstalled = { it == "com.keep" })

        val previewChanged = SetupPresetCodec.preview(
            preset,
            mapOf(SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(emptyList())),
            env,
        )
        assertEquals(
            listOf(
                SetupChange(
                    SetupField.WIDGET_HIDE_IN_APPS,
                    SetupValue.StrList(emptyList()),
                    SetupValue.StrList(listOf("com.keep")),
                ),
            ),
            previewChanged.applicableChanges,
        )
        assertTrue(SetupWarning.MissingPackage(SetupField.WIDGET_HIDE_IN_APPS, "com.gone") in previewChanged.warnings)

        val previewSame = SetupPresetCodec.preview(
            preset,
            mapOf(SetupField.WIDGET_HIDE_IN_APPS to SetupValue.StrList(listOf("com.keep"))),
            env,
        )
        assertTrue(previewSame.applicableChanges.isEmpty())
        assertTrue(SetupWarning.MissingPackage(SetupField.WIDGET_HIDE_IN_APPS, "com.gone") in previewSame.warnings)
    }

    @Test fun `preview filters uninstalled packages from widget show_in_apps`() {
        val preset = SetupPreset(
            name = "ShowApps",
            values = mapOf(
                SetupField.WIDGET_SHOW_IN_APPS to SetupValue.StrList(listOf("com.keep", "com.gone")),
            ),
        )
        val env = SetupEnvironment(isPackageInstalled = { it == "com.keep" })

        val previewChanged = SetupPresetCodec.preview(
            preset,
            mapOf(SetupField.WIDGET_SHOW_IN_APPS to SetupValue.StrList(emptyList())),
            env,
        )
        assertEquals(
            listOf(
                SetupChange(
                    SetupField.WIDGET_SHOW_IN_APPS,
                    SetupValue.StrList(emptyList()),
                    SetupValue.StrList(listOf("com.keep")),
                ),
            ),
            previewChanged.applicableChanges,
        )
        assertTrue(SetupWarning.MissingPackage(SetupField.WIDGET_SHOW_IN_APPS, "com.gone") in previewChanged.warnings)

        val previewSame = SetupPresetCodec.preview(
            preset,
            mapOf(SetupField.WIDGET_SHOW_IN_APPS to SetupValue.StrList(listOf("com.keep"))),
            env,
        )
        assertTrue(previewSame.applicableChanges.isEmpty())
        assertTrue(SetupWarning.MissingPackage(SetupField.WIDGET_SHOW_IN_APPS, "com.gone") in previewSame.warnings)

        val allMissing = SetupPresetCodec.preview(
            SetupPreset(
                name = "ShowAppsAllGone",
                values = mapOf(SetupField.WIDGET_SHOW_IN_APPS to SetupValue.StrList(listOf("com.gone"))),
            ),
            mapOf(SetupField.WIDGET_SHOW_IN_APPS to SetupValue.StrList(listOf("com.keep"))),
            env,
        )
        assertTrue(SetupField.WIDGET_SHOW_IN_APPS in allMissing.skippedFields)
        assertTrue(allMissing.applicableChanges.isEmpty())
        assertTrue(SetupWarning.MissingPackage(SetupField.WIDGET_SHOW_IN_APPS, "com.gone") in allMissing.warnings)
    }

    @Test fun `preview gates widget_enabled, adb_restore_enabled and direct_projection by environment`() {
        val enableWidget = SetupPreset("W", mapOf(SetupField.WIDGET_ENABLED to SetupValue.Bool(true)))
        val disableWidget = SetupPreset("W", mapOf(SetupField.WIDGET_ENABLED to SetupValue.Bool(false)))
        val noOverlay = SetupEnvironment(canDrawOverlays = false)

        val blockedWidget = SetupPresetCodec.preview(
            enableWidget,
            mapOf(SetupField.WIDGET_ENABLED to SetupValue.Bool(false)),
            noOverlay,
        )
        assertTrue(SetupField.WIDGET_ENABLED in blockedWidget.skippedFields)
        assertTrue(SetupWarning.OverlayPermissionRequired in blockedWidget.warnings)

        val offWidget = SetupPresetCodec.preview(
            disableWidget,
            mapOf(SetupField.WIDGET_ENABLED to SetupValue.Bool(true)),
            noOverlay,
        )
        assertEquals(1, offWidget.applicableChanges.size)
        assertFalse(SetupWarning.OverlayPermissionRequired in offWidget.warnings)

        val enableAdb = SetupPreset("A", mapOf(SetupField.SYSTEM_ADB_RESTORE_ENABLED to SetupValue.Bool(true)))
        val disableAdb = SetupPreset("A", mapOf(SetupField.SYSTEM_ADB_RESTORE_ENABLED to SetupValue.Bool(false)))
        val noAdb = SetupEnvironment(adbRestoreSupported = false)

        val blockedAdb = SetupPresetCodec.preview(
            enableAdb,
            mapOf(SetupField.SYSTEM_ADB_RESTORE_ENABLED to SetupValue.Bool(false)),
            noAdb,
        )
        assertTrue(SetupField.SYSTEM_ADB_RESTORE_ENABLED in blockedAdb.skippedFields)
        assertTrue(SetupWarning.AdbRestoreUnsupported in blockedAdb.warnings)

        val offAdb = SetupPresetCodec.preview(
            disableAdb,
            mapOf(SetupField.SYSTEM_ADB_RESTORE_ENABLED to SetupValue.Bool(true)),
            noAdb,
        )
        assertEquals(1, offAdb.applicableChanges.size)

        val forcedDirect = SetupPresetCodec.preview(
            SetupPreset("D", mapOf(SetupField.CLUSTER_DIRECT_PROJECTION to SetupValue.Bool(false))),
            mapOf(SetupField.CLUSTER_DIRECT_PROJECTION to SetupValue.Bool(true)),
            SetupEnvironment(directProjectionForced = true),
        )
        assertTrue(SetupField.CLUSTER_DIRECT_PROJECTION in forcedDirect.skippedFields)
        assertTrue(SetupWarning.DirectProjectionForced in forcedDirect.warnings)
    }

    @Test fun `preview emits RebootMayBeRequired only when direct projection or freeform split needs boot flag`() {
        val enableDirect = SetupPreset("Direct", mapOf(SetupField.CLUSTER_DIRECT_PROJECTION to SetupValue.Bool(true)))
        val directPreview = SetupPresetCodec.preview(
            enableDirect,
            mapOf(SetupField.CLUSTER_DIRECT_PROJECTION to SetupValue.Bool(false)),
            SetupEnvironment(directProjectionForced = false),
        )
        assertTrue(SetupWarning.RebootMayBeRequired in directPreview.warnings)

        val enableFreeformSplit = SetupPreset("Split", mapOf(SetupField.SPLIT_ENABLED to SetupValue.Bool(true)))
        val freeformPreview = SetupPresetCodec.preview(
            enableFreeformSplit,
            mapOf(
                SetupField.SPLIT_ENABLED to SetupValue.Bool(false),
                SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(false),
                SetupField.CLUSTER_DIRECT_PROJECTION to SetupValue.Bool(false),
            ),
            SetupEnvironment(platformizedSplitFirmware = false),
        )
        assertTrue(SetupWarning.RebootMayBeRequired in freeformPreview.warnings)

        val nativeSplitPreview = SetupPresetCodec.preview(
            SetupPreset(
                "NativeSplit",
                mapOf(
                    SetupField.SPLIT_ENABLED to SetupValue.Bool(true),
                    SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(true),
                ),
            ),
            mapOf(SetupField.SPLIT_ENABLED to SetupValue.Bool(false)),
            SetupEnvironment(platformizedSplitFirmware = false),
        )
        assertFalse(SetupWarning.RebootMayBeRequired in nativeSplitPreview.warnings)

        val platformizedPreview = SetupPresetCodec.preview(
            enableFreeformSplit,
            mapOf(SetupField.SPLIT_ENABLED to SetupValue.Bool(false)),
            SetupEnvironment(platformizedSplitFirmware = true),
        )
        assertFalse(SetupWarning.RebootMayBeRequired in platformizedPreview.warnings)
    }

    @Test fun `preview skips partial consumption_good when at least current consumption_bad`() {
        val preset = SetupPreset("Bat", mapOf(SetupField.BATTERY_CONSUMPTION_GOOD to SetupValue.FloatVal(35f)))
        val current = mapOf(
            SetupField.BATTERY_CONSUMPTION_GOOD to SetupValue.FloatVal(20f),
            SetupField.BATTERY_CONSUMPTION_BAD to SetupValue.FloatVal(30f),
        )

        val preview = SetupPresetCodec.preview(preset, current)
        assertTrue(SetupField.BATTERY_CONSUMPTION_GOOD in preview.skippedFields)
        assertTrue(preview.applicableChanges.isEmpty())
        assertTrue(SetupWarning.IncompatibleWithCurrentState(SetupField.BATTERY_CONSUMPTION_GOOD) in preview.warnings)
    }

    @Test fun `preview emits VoiceLanguageSideEffects and IgnoredUnknownKeys warnings`() {
        val preset = SetupPreset(
            name = "Voice",
            values = mapOf(SetupField.ASSISTANT_VOICE_LANGUAGE to SetupValue.Str("en")),
            ignoredKeys = listOf("app.openrouter_api_key"),
        )
        val env = SetupEnvironment(
            voiceLanguageTogglesAgent = { it == "en" },
            voiceLanguageSwitchesVoice = { it == "en" },
        )
        val preview = SetupPresetCodec.preview(
            preset,
            mapOf(SetupField.ASSISTANT_VOICE_LANGUAGE to SetupValue.Str("ru")),
            env,
        )

        assertTrue(
            SetupWarning.VoiceLanguageSideEffects(
                languageCode = "en",
                togglesAgent = true,
                switchesVoice = true,
            ) in preview.warnings,
        )
        assertTrue(
            SetupWarning.IgnoredUnknownKeys(listOf("app.openrouter_api_key")) in preview.warnings,
        )
    }
}
