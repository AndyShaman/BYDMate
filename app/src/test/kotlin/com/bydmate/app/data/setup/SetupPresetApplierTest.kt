package com.bydmate.app.data.setup

import com.bydmate.app.cluster.ClusterProjectionManager
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.split.SplitPair
import com.bydmate.app.split.SplitSide
import com.bydmate.app.ui.widget.WidgetTheme
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupPresetApplierTest {

    private class FakeSetupPresetRuntime(
        var snapshot: Map<SetupField, SetupValue> = emptyMap(),
        var env: SetupEnvironment = SetupEnvironment(),
        private var splitEnabled: Boolean = false,
        private var splitNativeMode: Boolean = false,
        var platformizedSplit: Boolean = false,
    ) : SetupPresetRuntime {

        val events: MutableList<String> = mutableListOf()
        val roomSettingsCalls: MutableList<Map<String, String>> = mutableListOf()
        val clusterPrefsCalls: MutableList<Map<String, Any>> = mutableListOf()
        val widgetPrefsCalls: MutableList<Pair<Map<SetupField, SetupValue>, String?>> = mutableListOf()
        val blindSpotPrefsCalls: MutableList<Map<SetupField, SetupValue>> = mutableListOf()
        val splitMenuPairCalls: MutableList<SplitPair> = mutableListOf()
        val syncSplitFreeformCalls: MutableList<Pair<Boolean, Boolean>> = mutableListOf()
        val syncSplitFreeformForceCalls: MutableList<Boolean> = mutableListOf()
        val voicePrefsCalls: MutableList<Map<String, Any>> = mutableListOf()
        var readSnapshotCount: Int = 0

        override suspend fun readSnapshot(): Map<SetupField, SetupValue> {
            readSnapshotCount++
            return snapshot
        }

        override fun readEnvironment(): SetupEnvironment = env

        override suspend fun writeRoomSettings(values: Map<String, String>) {
            events.add("writeRoomSettings:${values.keys.sorted().joinToString(",")}")
            roomSettingsCalls.add(values)
        }

        override suspend fun applyAppLanguage(lang: String) {
            events.add("applyAppLanguage:$lang")
        }

        override fun applyFontScale(scale: Float) {
            events.add("applyFontScale:$scale")
        }

        override fun applyAutoCheckUpdates(enabled: Boolean) {
            events.add("applyAutoCheckUpdates:$enabled")
        }

        override fun writeClusterPrefs(mutations: Map<String, Any>) {
            events.add("writeClusterPrefs:${mutations.keys.sorted().joinToString(",")}")
            clusterPrefsCalls.add(mutations)
        }

        override fun resolveAppLabel(pkg: String): String = "Label($pkg)"

        override fun setClusterMirrorEnabled(enabled: Boolean) {
            events.add("setClusterMirrorEnabled:$enabled")
        }

        override fun setClusterDirectProjectionEnabled(enabled: Boolean) {
            events.add("setClusterDirectProjectionEnabled:$enabled")
        }

        override fun reprojectCluster() {
            events.add("reprojectCluster")
        }

        override fun enableStarControl() {
            events.add("enableStarControl")
        }

        override fun writeWidgetPrefs(mutations: Map<SetupField, SetupValue>, leftTapLabel: String?) {
            events.add("writeWidgetPrefs:${mutations.keys.map { it.jsonKey }.sorted().joinToString(",")}")
            widgetPrefsCalls.add(mutations to leftTapLabel)
        }

        override fun setWidgetAlpha(theme: WidgetTheme, alpha: Float) {
            events.add("setWidgetAlpha:${theme.key}:$alpha")
        }

        override suspend fun setWidgetAttached(enabled: Boolean) {
            events.add("setWidgetAttached:$enabled")
        }

        override fun setHudSpeedSign(enabled: Boolean) {
            events.add("setHudSpeedSign:$enabled")
        }

        override fun setHudMode(mode: Int) {
            events.add("setHudMode:$mode")
        }

        override fun setHudEnabled(enabled: Boolean) {
            events.add("setHudEnabled:$enabled")
        }

        override fun writeBlindSpotPrefs(mutations: Map<SetupField, SetupValue>) {
            events.add("writeBlindSpotPrefs:${mutations.keys.map { it.jsonKey }.sorted().joinToString(",")}")
            blindSpotPrefsCalls.add(mutations)
        }

        override fun setBlindSpotEnabled(enabled: Boolean) {
            events.add("setBlindSpotEnabled:$enabled")
        }

        override fun isFreeformSplitInUse(): Boolean =
            splitEnabled && !splitNativeMode && !platformizedSplit

        override fun saveSplitMenuPair(pair: SplitPair) {
            events.add("saveSplitMenuPair:${pair.narrowPkg}/${pair.widePkg}/${pair.narrowSide}")
            splitMenuPairCalls.add(pair)
        }

        override fun setSplitNativeMode(enabled: Boolean) {
            splitNativeMode = enabled
            events.add("setSplitNativeMode:$enabled")
        }

        override fun setSplitEnabled(enabled: Boolean) {
            splitEnabled = enabled
            events.add("setSplitEnabled:$enabled")
        }

        override fun syncSplitFreeformFlag(wasInUse: Boolean, nowInUse: Boolean, forceDisable: Boolean) {
            events.add("syncSplitFreeformFlag:$wasInUse->$nowInUse:$forceDisable")
            syncSplitFreeformCalls.add(wasInUse to nowInUse)
            syncSplitFreeformForceCalls.add(forceDisable)
        }

        override fun setAdbRestoreEnabled(enabled: Boolean) {
            events.add("setAdbRestoreEnabled:$enabled")
        }

        override fun writeVoicePrefs(mutations: Map<String, Any>) {
            events.add("writeVoicePrefs:${mutations.keys.sorted().joinToString(",")}")
            voicePrefsCalls.add(mutations)
        }

        override suspend fun applyVoiceLanguage(code: String) {
            events.add("applyVoiceLanguage:$code")
        }

        override suspend fun applyAgentGender(gender: String) {
            events.add("applyAgentGender:$gender")
        }

        override fun reloadTtsEngine() {
            events.add("reloadTtsEngine")
        }
    }

    /** Applies a preset of [theme] and [alpha] on a car that shows [currentTheme]; returns what was written. */
    private suspend fun applyWidgetLook(
        theme: WidgetTheme?,
        alpha: Float,
        currentTheme: WidgetTheme,
        stored: Map<WidgetTheme, Float>,
    ): List<String> {
        val runtime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.WIDGET_THEME to SetupValue.Str(currentTheme.key),
                SetupField.WIDGET_ALPHA to SetupValue.FloatVal(stored.getValue(currentTheme)),
            ),
            env = SetupEnvironment(widgetAlphaOf = { stored.getValue(it) }),
        )
        val values = buildMap {
            theme?.let { put(SetupField.WIDGET_THEME, SetupValue.Str(it.key)) }
            put(SetupField.WIDGET_ALPHA, SetupValue.FloatVal(alpha))
        }
        val applier = SetupPresetApplier(runtime)
        applier.apply(applier.preview(SetupPreset("Look", values)))
        return runtime.events
    }

    @Test fun `opacity equal to the current theme's is still applied to the theme the preset selects`() = runTest {
        val events = applyWidgetLook(
            theme = WidgetTheme.CALM, alpha = 1f, currentTheme = WidgetTheme.CLASSIC,
            stored = mapOf(WidgetTheme.CLASSIC to 1f, WidgetTheme.CALM to 0.62f),
        )
        assertEquals(listOf("writeWidgetPrefs:theme", "setWidgetAlpha:calm:1.0"), events)
    }

    @Test fun `opacity goes to the preset theme when that theme is already selected`() = runTest {
        val events = applyWidgetLook(
            theme = WidgetTheme.CALM, alpha = 0.8f, currentTheme = WidgetTheme.CALM,
            stored = mapOf(WidgetTheme.CLASSIC to 1f, WidgetTheme.CALM to 0.62f),
        )
        assertEquals(listOf("setWidgetAlpha:calm:0.8"), events)
    }

    @Test fun `a preset older than themes sets the classic opacity and leaves calm alone`() = runTest {
        val stored = mapOf(WidgetTheme.CLASSIC to 0.7f, WidgetTheme.CALM to 0.62f)
        assertEquals(
            listOf("setWidgetAlpha:classic:1.0"),
            applyWidgetLook(theme = null, alpha = 1f, currentTheme = WidgetTheme.CALM, stored = stored),
        )
        assertEquals(
            emptyList<String>(),
            applyWidgetLook(theme = null, alpha = 0.7f, currentTheme = WidgetTheme.CALM, stored = stored),
        )
    }

    @Test fun `exportCurrent captures runtime snapshot under given name`() = runTest {
        val snapshot = mapOf(
            SetupField.APP_LANGUAGE to SetupValue.Str("ru"),
            SetupField.HUD_MODE to SetupValue.IntVal(2),
        )
        val applier = SetupPresetApplier(FakeSetupPresetRuntime(snapshot = snapshot))

        val exported = applier.exportCurrent("MySetup")
        assertEquals("MySetup", exported.name)
        assertEquals(snapshot, exported.values)
    }

    @Test fun `writes all room settings in one call and applies app language without touching currency`() = runTest {
        val runtime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.APP_LANGUAGE to SetupValue.Str("ru"),
                SetupField.APP_UNITS to SetupValue.Str("km"),
                SetupField.APP_PRESSURE_UNIT to SetupValue.Str("bar"),
                SetupField.APP_MAP_TILE_SOURCE to SetupValue.Str("osm"),
                SetupField.BATTERY_CHARGE_CONNECTOR to SetupValue.Str("gbt"),
            ),
        )
        val applier = SetupPresetApplier(runtime)
        val preset = SetupPreset(
            name = "China",
            values = mapOf(
                SetupField.APP_LANGUAGE to SetupValue.Str("zh"),
                SetupField.APP_UNITS to SetupValue.Str("miles"),
                SetupField.APP_PRESSURE_UNIT to SetupValue.Str("psi"),
                SetupField.APP_MAP_TILE_SOURCE to SetupValue.Str("amap"),
                SetupField.BATTERY_CHARGE_CONNECTOR to SetupValue.Str("ccs2"),
            ),
        )

        val preview = applier.preview(preset)
        val applied = applier.apply(preview)

        assertEquals(5, applied)
        assertEquals(1, runtime.roomSettingsCalls.size)
        val room = runtime.roomSettingsCalls.single()
        assertEquals("miles", room[SettingsRepository.KEY_UNITS])
        assertEquals("psi", room[SettingsRepository.KEY_PRESSURE_UNIT])
        assertEquals("amap", room[SettingsRepository.KEY_MAP_TILE_SOURCE])
        assertEquals("ccs2", room[SettingsRepository.KEY_CHARGE_CONNECTOR])
        assertFalse(SettingsRepository.KEY_CURRENCY in room)
        assertFalse(SettingsRepository.KEY_CURRENCY_CUSTOM in room)
        assertTrue("applyAppLanguage:zh" in runtime.events)
    }

    @Test fun `hud mode and speed_sign are applied before enabling hud`() = runTest {
        val runtime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.HUD_ENABLED to SetupValue.Bool(false),
                SetupField.HUD_MODE to SetupValue.IntVal(1),
                SetupField.HUD_SPEED_SIGN to SetupValue.Bool(true),
            ),
        )
        val applier = SetupPresetApplier(runtime)
        val preset = SetupPreset(
            name = "HUD",
            values = mapOf(
                SetupField.HUD_ENABLED to SetupValue.Bool(true),
                SetupField.HUD_MODE to SetupValue.IntVal(2),
                SetupField.HUD_SPEED_SIGN to SetupValue.Bool(false),
            ),
        )

        val applied = applier.apply(applier.preview(preset))
        assertEquals(3, applied)

        val modeIdx = runtime.events.indexOf("setHudMode:2")
        val signIdx = runtime.events.indexOf("setHudSpeedSign:false")
        val enabledIdx = runtime.events.indexOf("setHudEnabled:true")
        assertTrue(modeIdx >= 0)
        assertTrue(signIdx >= 0)
        assertTrue(enabledIdx > modeIdx)
        assertTrue(enabledIdx > signIdx)
    }

    @Test fun `cluster geometry alone reprojects once, with target_package writes label and does not reproject`() = runTest {
        val geomRuntime = FakeSetupPresetRuntime(
            snapshot = mapOf(SetupField.CLUSTER_WIDTH_PCT to SetupValue.IntVal(100)),
        )
        val geomApplier = SetupPresetApplier(geomRuntime)
        val geomPreset = SetupPreset(
            name = "ClusterGeom",
            values = mapOf(SetupField.CLUSTER_WIDTH_PCT to SetupValue.IntVal(80)),
        )
        assertEquals(1, geomApplier.apply(geomApplier.preview(geomPreset)))
        assertEquals(1, geomRuntime.events.count { it == "reprojectCluster" })

        val pkgRuntime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.CLUSTER_TARGET_PACKAGE to SetupValue.Str("ru.yandex.yandexnavi"),
                SetupField.CLUSTER_WIDTH_PCT to SetupValue.IntVal(100),
            ),
        )
        val pkgApplier = SetupPresetApplier(pkgRuntime)
        val pkgPreset = SetupPreset(
            name = "ClusterPkg",
            values = mapOf(
                SetupField.CLUSTER_TARGET_PACKAGE to SetupValue.Str("com.waze"),
                SetupField.CLUSTER_WIDTH_PCT to SetupValue.IntVal(80),
            ),
        )
        assertEquals(2, pkgApplier.apply(pkgApplier.preview(pkgPreset)))
        val written = pkgRuntime.clusterPrefsCalls.fold(emptyMap<String, Any>()) { acc, m -> acc + m }
        assertEquals("com.waze", written[ClusterProjectionManager.KEY_TARGET_PACKAGE])
        assertEquals("Label(com.waze)", written[ClusterProjectionManager.KEY_TARGET_LABEL])
        assertEquals(80, written[ClusterProjectionManager.KEY_WIDTH_PCT])
        assertEquals(0, pkgRuntime.events.count { it == "reprojectCluster" })
    }

    @Test fun `split freeform flag syncs only when freeform usage transitions`() = runTest {
        // 1. Split OFF -> SPLIT_NATIVE_MODE = true (wasInUse = false, nowInUse = false) -> no sync
        val rt1 = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.SPLIT_ENABLED to SetupValue.Bool(false),
                SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(false),
            ),
            splitEnabled = false,
            splitNativeMode = false,
        )
        val applier1 = SetupPresetApplier(rt1)
        applier1.apply(applier1.preview(SetupPreset("S1", mapOf(SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(true)))))
        assertTrue("setSplitNativeMode:true" in rt1.events)
        assertTrue(rt1.syncSplitFreeformCalls.isEmpty())

        // 2. Split freeform ON -> SPLIT_ENABLED = false (wasInUse = true, nowInUse = false) -> sync(true, false)
        val rt2 = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.SPLIT_ENABLED to SetupValue.Bool(true),
                SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(false),
            ),
            splitEnabled = true,
            splitNativeMode = false,
        )
        val applier2 = SetupPresetApplier(rt2)
        applier2.apply(applier2.preview(SetupPreset("S2", mapOf(SetupField.SPLIT_ENABLED to SetupValue.Bool(false)))))
        assertEquals(listOf(true to false), rt2.syncSplitFreeformCalls)

        // 3. Split OFF -> SPLIT_ENABLED = true (freeform, wasInUse = false, nowInUse = true) -> sync(false, true)
        val rt3 = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.SPLIT_ENABLED to SetupValue.Bool(false),
                SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(false),
            ),
            splitEnabled = false,
            splitNativeMode = false,
        )
        val applier3 = SetupPresetApplier(rt3)
        applier3.apply(applier3.preview(SetupPreset("S3", mapOf(SetupField.SPLIT_ENABLED to SetupValue.Bool(true)))))
        assertEquals(listOf(false to true), rt3.syncSplitFreeformCalls)
    }

    @Test fun `assistant applies voice language before agent gender and reloads TTS once`() = runTest {
        val runtime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.ASSISTANT_VOICE_LANGUAGE to SetupValue.Str("ru"),
                SetupField.ASSISTANT_AGENT_GENDER to SetupValue.Str("m"),
                SetupField.ASSISTANT_TTS_RATE to SetupValue.FloatVal(1.0f),
                SetupField.ASSISTANT_TTS_LIVELINESS to SetupValue.IntVal(33),
            ),
        )
        val applier = SetupPresetApplier(runtime)
        val preset = SetupPreset(
            name = "VoiceEn",
            values = mapOf(
                SetupField.ASSISTANT_VOICE_LANGUAGE to SetupValue.Str("en"),
                SetupField.ASSISTANT_AGENT_GENDER to SetupValue.Str("f"),
                SetupField.ASSISTANT_TTS_RATE to SetupValue.FloatVal(1.15f),
                SetupField.ASSISTANT_TTS_LIVELINESS to SetupValue.IntVal(50),
            ),
        )

        val applied = applier.apply(applier.preview(preset))
        assertEquals(4, applied)

        val langIdx = runtime.events.indexOf("applyVoiceLanguage:en")
        val genderIdx = runtime.events.indexOf("applyAgentGender:f")
        assertTrue(langIdx >= 0)
        assertTrue(genderIdx > langIdx)
        assertEquals(1, runtime.events.count { it == "reloadTtsEngine" })

        val voicePrefs = runtime.voicePrefsCalls.fold(emptyMap<String, Any>()) { acc, m -> acc + m }
        assertEquals(1.15f, voicePrefs["tts_rate"])
        assertEquals(50, voicePrefs["tts_liveliness"])
    }

    @Test fun `apply uses precomputed preview without re-reading snapshot (TOCTOU safe)`() = runTest {
        val runtime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.APP_UNITS to SetupValue.Str("km"),
                SetupField.HUD_ENABLED to SetupValue.Bool(false),
                SetupField.SPLIT_NARROW_PKG to SetupValue.Str("com.a"),
                SetupField.SPLIT_WIDE_PKG to SetupValue.Str("com.b"),
                SetupField.SPLIT_NARROW_SIDE to SetupValue.Str("right"),
            ),
        )
        val applier = SetupPresetApplier(runtime)
        val preset = SetupPreset(
            name = "Toctou",
            values = mapOf(
                SetupField.APP_UNITS to SetupValue.Str("miles"),
                SetupField.SPLIT_WIDE_PKG to SetupValue.Str("com.c"),
            ),
        )

        val preview = applier.preview(preset)
        val readsAfterPreview = runtime.readSnapshotCount

        // Mutate runtime snapshot after preview was computed: HUD_ENABLED changed, split wide changed.
        runtime.snapshot = mapOf(
            SetupField.APP_UNITS to SetupValue.Str("miles"),
            SetupField.HUD_ENABLED to SetupValue.Bool(true),
            SetupField.SPLIT_NARROW_PKG to SetupValue.Str("com.x"),
            SetupField.SPLIT_WIDE_PKG to SetupValue.Str("com.y"),
            SetupField.SPLIT_NARROW_SIDE to SetupValue.Str("left"),
        )

        val applied = applier.apply(preview)
        assertEquals(2, applied)
        assertEquals(readsAfterPreview, runtime.readSnapshotCount)
        assertEquals("miles", runtime.roomSettingsCalls.single()[SettingsRepository.KEY_UNITS])
        assertEquals(
            listOf(SplitPair(narrowPkg = "com.a", widePkg = "com.c", narrowSide = SplitSide.RIGHT)),
            runtime.splitMenuPairCalls,
        )
        assertFalse(runtime.events.any { it.startsWith("setHudEnabled") })
    }

    @Test fun `empty applicableChanges returns 0 and invokes zero mutating methods`() = runTest {
        val runtime = FakeSetupPresetRuntime(
            snapshot = mapOf(SetupField.APP_UNITS to SetupValue.Str("km")),
        )
        val applier = SetupPresetApplier(runtime)
        val preview = applier.preview(
            SetupPreset(name = "Noop", values = mapOf(SetupField.APP_UNITS to SetupValue.Str("km"))),
        )
        assertTrue(preview.applicableChanges.isEmpty())

        val applied = applier.apply(preview)
        assertEquals(0, applied)
        assertTrue(runtime.events.isEmpty())
    }

    @Test fun `switching split from freeform to native while keeping split enabled does not sync freeform flag`() = runTest {
        val rtNative = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.SPLIT_ENABLED to SetupValue.Bool(true),
                SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(false),
            ),
            splitEnabled = true,
            splitNativeMode = false,
        )
        val applierNative = SetupPresetApplier(rtNative)
        applierNative.apply(
            applierNative.preview(
                SetupPreset("Native", mapOf(SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(true))),
            ),
        )
        assertTrue(rtNative.syncSplitFreeformCalls.isEmpty())

        val rtOff = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.SPLIT_ENABLED to SetupValue.Bool(true),
                SetupField.SPLIT_NATIVE_MODE to SetupValue.Bool(false),
            ),
            splitEnabled = true,
            splitNativeMode = false,
        )
        val applierOff = SetupPresetApplier(rtOff)
        applierOff.apply(
            applierOff.preview(
                SetupPreset("SplitOff", mapOf(SetupField.SPLIT_ENABLED to SetupValue.Bool(false))),
            ),
        )
        assertEquals(listOf(true to false), rtOff.syncSplitFreeformCalls)
        assertEquals(listOf(true), rtOff.syncSplitFreeformForceCalls)
    }

    @Test fun `skipped cluster target_package still suppresses reprojectCluster when geometry changes`() = runTest {
        val runtime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.CLUSTER_TARGET_PACKAGE to SetupValue.Str("com.installed.app"),
                SetupField.CLUSTER_WIDTH_PCT to SetupValue.IntVal(100),
            ),
            env = SetupEnvironment(isPackageInstalled = { it == "com.installed.app" }),
        )
        val applier = SetupPresetApplier(runtime)
        val preview = applier.preview(
            SetupPreset(
                name = "MissingTargetAndWidth",
                values = mapOf(
                    SetupField.CLUSTER_TARGET_PACKAGE to SetupValue.Str("com.missing.app"),
                    SetupField.CLUSTER_WIDTH_PCT to SetupValue.IntVal(80),
                ),
            ),
        )
        assertTrue(SetupField.CLUSTER_TARGET_PACKAGE in preview.skippedFields)
        applier.apply(preview)
        assertFalse("reprojectCluster" in runtime.events)
    }

    @Test fun `unchanged cluster target_package in exported preset still reprojects when geometry changes`() = runTest {
        val runtime = FakeSetupPresetRuntime(
            snapshot = mapOf(
                SetupField.CLUSTER_TARGET_PACKAGE to SetupValue.Str("com.installed.app"),
                SetupField.CLUSTER_WIDTH_PCT to SetupValue.IntVal(100),
            ),
            env = SetupEnvironment(isPackageInstalled = { it == "com.installed.app" }),
        )
        val applier = SetupPresetApplier(runtime)
        val preview = applier.preview(
            SetupPreset(
                name = "SameTargetNewWidth",
                values = mapOf(
                    SetupField.CLUSTER_TARGET_PACKAGE to SetupValue.Str("com.installed.app"),
                    SetupField.CLUSTER_WIDTH_PCT to SetupValue.IntVal(80),
                ),
            ),
        )
        assertFalse(SetupField.CLUSTER_TARGET_PACKAGE in preview.skippedFields)
        applier.apply(preview)
        assertTrue("reprojectCluster" in runtime.events)
    }
}
