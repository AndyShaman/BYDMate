package com.bydmate.app.data.setup

import com.bydmate.app.cluster.ClusterProjectionManager
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.service.TrackingService
import com.bydmate.app.split.SplitPair
import com.bydmate.app.ui.widget.WidgetTheme
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.SeasonalPersonaUnlock

/**
 * Runtime abstraction bridging [SetupPresetApplier] to Room, SharedPreferences, and live
 * Android controllers so all ordering and TOCTOU invariants stay unit-testable on the JVM.
 */
@Suppress("TooManyFunctions") // cohesive port covering all 9 preset subsystems
interface SetupPresetRuntime {
    suspend fun readSnapshot(): Map<SetupField, SetupValue>
    fun readEnvironment(): SetupEnvironment

    suspend fun writeRoomSettings(values: Map<String, String>)
    suspend fun applyAppLanguage(lang: String)
    fun applyFontScale(scale: Float)
    fun applyAutoCheckUpdates(enabled: Boolean)

    fun writeClusterPrefs(mutations: Map<String, Any>)
    fun resolveAppLabel(pkg: String): String
    fun setClusterMirrorEnabled(enabled: Boolean)
    fun setClusterDirectProjectionEnabled(enabled: Boolean)
    fun reprojectCluster()
    fun enableStarControl()

    fun writeWidgetPrefs(mutations: Map<SetupField, SetupValue>, leftTapLabel: String?)
    fun setWidgetAlpha(theme: WidgetTheme, alpha: Float)
    suspend fun setWidgetAttached(enabled: Boolean)

    fun setHudSpeedSign(enabled: Boolean)
    fun setHudMode(mode: Int)
    fun setHudEnabled(enabled: Boolean)

    fun writeBlindSpotPrefs(mutations: Map<SetupField, SetupValue>)
    fun setBlindSpotEnabled(enabled: Boolean)

    fun isFreeformSplitInUse(): Boolean
    fun saveSplitMenuPair(pair: SplitPair)
    fun setSplitNativeMode(enabled: Boolean)
    fun setSplitEnabled(enabled: Boolean)
    fun syncSplitFreeformFlag(wasInUse: Boolean, nowInUse: Boolean, forceDisable: Boolean)

    fun setAdbRestoreEnabled(enabled: Boolean)

    fun writeVoicePrefs(mutations: Map<String, Any>)
    suspend fun applyVoiceLanguage(code: String)
    suspend fun applyAgentGender(gender: String)
    fun reloadTtsEngine()
}

/**
 * Coordinates snapshot export, preview generation, and ordered application of a precomputed
 * [SetupPreview] without re-reading runtime state during [apply].
 */
class SetupPresetApplier(
    private val runtime: SetupPresetRuntime,
) {
    /** Captures the current live settings into a [SetupPreset] named [name]. */
    suspend fun exportCurrent(name: String): SetupPreset =
        SetupPreset(name = name, values = runtime.readSnapshot())

    /** Computes the diff and warnings of [preset] against the current runtime snapshot. */
    suspend fun preview(preset: SetupPreset): SetupPreview =
        SetupPresetCodec.preview(preset, runtime.readSnapshot(), runtime.readEnvironment())

    /**
     * Applies only [SetupPreview.applicableChanges] and [SetupPreview.resolvedSplitPair].
     * Never calls [SetupPresetRuntime.readSnapshot] or [SetupPresetRuntime.readEnvironment].
     * Returns the number of applied changes.
     */
    suspend fun apply(preview: SetupPreview): Int {
        if (preview.applicableChanges.isEmpty()) return 0
        val changes = preview.applicableChanges.associate { it.field to it.after }
        applyRoomSettings(changes, preview.preset.values)
        applyAppAndSystemDirectives(changes)
        val targetTouched = SetupField.CLUSTER_TARGET_PACKAGE in changes ||
            SetupField.CLUSTER_TARGET_PACKAGE in preview.skippedFields
        applyClusterPrefsAndControllers(changes, targetInPreset = targetTouched)
        applyWidgetSettings(changes, alphaTheme = preview.preset.values.widgetAlphaTheme())
        applyHudAndBlindSpotSettings(changes)
        applySplitSettings(changes, preview.resolvedSplitPair)
        applyAssistantSettings(changes)
        return preview.applicableChanges.size
    }

    private suspend fun applyRoomSettings(
        changes: Map<SetupField, SetupValue>,
        presetValues: Map<SetupField, SetupValue>,
    ) {
        val room = LinkedHashMap<String, String>()
        (changes[SetupField.APP_UNITS] as? SetupValue.Str)
            ?.let { room[SettingsRepository.KEY_UNITS] = it.value }
        (changes[SetupField.APP_PRESSURE_UNIT] as? SetupValue.Str)
            ?.let { room[SettingsRepository.KEY_PRESSURE_UNIT] = it.value }
        (changes[SetupField.APP_CURRENCY] as? SetupValue.Str)?.let { currency ->
            room[SettingsRepository.KEY_CURRENCY] = currency.value
            if (currency.value == SettingsRepository.CUSTOM_CURRENCY_CODE) {
                (presetValues[SetupField.APP_CURRENCY_CUSTOM] as? SetupValue.Str)
                    ?.let { room[SettingsRepository.KEY_CURRENCY_CUSTOM] = it.value }
            }
        }
        (changes[SetupField.APP_CURRENCY_CUSTOM] as? SetupValue.Str)
            ?.let { room[SettingsRepository.KEY_CURRENCY_CUSTOM] = it.value }
        (changes[SetupField.APP_MAP_TILE_SOURCE] as? SetupValue.Str)
            ?.let { room[SettingsRepository.KEY_MAP_TILE_SOURCE] = it.value }
        (changes[SetupField.BATTERY_CHARGE_CONNECTOR] as? SetupValue.Str)
            ?.let { room[SettingsRepository.KEY_CHARGE_CONNECTOR] = it.value }
        (changes[SetupField.BATTERY_CONSUMPTION_GOOD] as? SetupValue.FloatVal)
            ?.let { room[SettingsRepository.KEY_CONSUMPTION_GOOD] = formatThreshold(it.value) }
        (changes[SetupField.BATTERY_CONSUMPTION_BAD] as? SetupValue.FloatVal)
            ?.let { room[SettingsRepository.KEY_CONSUMPTION_BAD] = formatThreshold(it.value) }
        (changes[SetupField.BATTERY_RANGE_CALC_METHOD] as? SetupValue.Str)
            ?.let { room[SettingsRepository.KEY_RANGE_CALC_METHOD] = it.value }
        (changes[SetupField.ASSISTANT_TTS_ENABLED] as? SetupValue.Bool)
            ?.let { room[SettingsRepository.KEY_TTS_ENABLED] = it.value.toString() }
        if (room.isNotEmpty()) runtime.writeRoomSettings(room)
    }

    private suspend fun applyAppAndSystemDirectives(changes: Map<SetupField, SetupValue>) {
        (changes[SetupField.APP_LANGUAGE] as? SetupValue.Str)
            ?.let { runtime.applyAppLanguage(it.value) }
        (changes[SetupField.APP_FONT_SCALE] as? SetupValue.FloatVal)
            ?.let { runtime.applyFontScale(it.value) }
        (changes[SetupField.APP_AUTO_CHECK_UPDATES] as? SetupValue.Bool)
            ?.let { runtime.applyAutoCheckUpdates(it.value) }
        (changes[SetupField.SYSTEM_ADB_RESTORE_ENABLED] as? SetupValue.Bool)
            ?.let { runtime.setAdbRestoreEnabled(it.value) }
    }

    private fun applyClusterPrefsAndControllers(
        changes: Map<SetupField, SetupValue>,
        targetInPreset: Boolean,
    ) {
        val mutations = LinkedHashMap<String, Any>()
        for ((field, key) in CLUSTER_PREF_KEYS) {
            val value = changes[field] ?: continue
            mutations[key] = rawPrefValue(value)
        }
        (changes[SetupField.CLUSTER_TARGET_PACKAGE] as? SetupValue.Str)?.let { target ->
            mutations[ClusterProjectionManager.KEY_TARGET_PACKAGE] = target.value
            mutations[ClusterProjectionManager.KEY_TARGET_LABEL] = runtime.resolveAppLabel(target.value)
        }
        if (mutations.isNotEmpty()) runtime.writeClusterPrefs(mutations)
        if ((changes[SetupField.SYSTEM_KNOB_PLAY_PAUSE] as? SetupValue.Bool)?.value == true) {
            runtime.enableStarControl()
        }
        (changes[SetupField.CLUSTER_MIRROR_ENABLED] as? SetupValue.Bool)
            ?.let { runtime.setClusterMirrorEnabled(it.value) }
        (changes[SetupField.CLUSTER_DIRECT_PROJECTION] as? SetupValue.Bool)
            ?.let { runtime.setClusterDirectProjectionEnabled(it.value) }
        val geometryChanged = CLUSTER_GEOMETRY_FIELDS.any { it in changes }
        if (geometryChanged && !targetInPreset) {
            runtime.reprojectCluster()
        }
    }

    private suspend fun applyWidgetSettings(changes: Map<SetupField, SetupValue>, alphaTheme: WidgetTheme) {
        val mutations = changes.filterKeys {
            it.section == SetupSection.WIDGET && it != SetupField.WIDGET_ENABLED && it != SetupField.WIDGET_ALPHA
        }
        if (mutations.isNotEmpty()) {
            val leftTapLabel = (mutations[SetupField.WIDGET_LEFT_TAP_APP_PKG] as? SetupValue.Str)
                ?.let { runtime.resolveAppLabel(it.value) }
            runtime.writeWidgetPrefs(mutations, leftTapLabel)
        }
        (changes[SetupField.WIDGET_ALPHA] as? SetupValue.FloatVal)
            ?.let { runtime.setWidgetAlpha(alphaTheme, it.value) }
        (changes[SetupField.WIDGET_ENABLED] as? SetupValue.Bool)
            ?.let { runtime.setWidgetAttached(it.value) }
    }

    private fun applyHudAndBlindSpotSettings(changes: Map<SetupField, SetupValue>) {
        (changes[SetupField.HUD_SPEED_SIGN] as? SetupValue.Bool)
            ?.let { runtime.setHudSpeedSign(it.value) }
        (changes[SetupField.HUD_MODE] as? SetupValue.IntVal)
            ?.let { runtime.setHudMode(it.value) }
        (changes[SetupField.HUD_ENABLED] as? SetupValue.Bool)
            ?.let { runtime.setHudEnabled(it.value) }

        val bsMutations = changes.filterKeys {
            it.section == SetupSection.BLIND_SPOT && it != SetupField.BLIND_SPOT_ENABLED
        }
        if (bsMutations.isNotEmpty()) runtime.writeBlindSpotPrefs(bsMutations)
        (changes[SetupField.BLIND_SPOT_ENABLED] as? SetupValue.Bool)
            ?.let { runtime.setBlindSpotEnabled(it.value) }
    }

    private fun applySplitSettings(changes: Map<SetupField, SetupValue>, resolvedSplitPair: SplitPair?) {
        val hasToggle = SetupField.SPLIT_NATIVE_MODE in changes || SetupField.SPLIT_ENABLED in changes
        val wasInUse = if (hasToggle) runtime.isFreeformSplitInUse() else false
        resolvedSplitPair?.let { runtime.saveSplitMenuPair(it) }
        (changes[SetupField.SPLIT_NATIVE_MODE] as? SetupValue.Bool)
            ?.let { runtime.setSplitNativeMode(it.value) }
        (changes[SetupField.SPLIT_ENABLED] as? SetupValue.Bool)
            ?.let { runtime.setSplitEnabled(it.value) }
        if (hasToggle) {
            val nowInUse = runtime.isFreeformSplitInUse()
            val disablesSplit = changes[SetupField.SPLIT_ENABLED] == SetupValue.Bool(false)
            if (wasInUse != nowInUse && (nowInUse || disablesSplit)) {
                runtime.syncSplitFreeformFlag(wasInUse, nowInUse, forceDisable = disablesSplit)
            }
        }
    }

    private suspend fun applyAssistantSettings(changes: Map<SetupField, SetupValue>) {
        val voice = LinkedHashMap<String, Any>()
        for ((field, key) in VOICE_PREF_KEYS) {
            val value = changes[field] ?: continue
            voice[key] = rawPrefValue(value)
        }
        val restoredPersona = (changes[SetupField.ASSISTANT_AGENT_PERSONA] as? SetupValue.Str)?.value
            ?.let(AgentPersona::fromId)
        if (restoredPersona != null && restoredPersona in SeasonalPersonaUnlock.SEASONAL_PERSONAS) {
            voice[SeasonalPersonaUnlock.KEY_SEASONAL_PERSONAS_UNLOCKED] = true
        }
        if (voice.isNotEmpty()) runtime.writeVoicePrefs(voice)
        (changes[SetupField.ASSISTANT_VOICE_LANGUAGE] as? SetupValue.Str)
            ?.let { runtime.applyVoiceLanguage(it.value) }
        (changes[SetupField.ASSISTANT_AGENT_GENDER] as? SetupValue.Str)
            ?.let { runtime.applyAgentGender(it.value) }
        if (SetupField.ASSISTANT_TTS_RATE in changes || SetupField.ASSISTANT_TTS_LIVELINESS in changes) {
            runtime.reloadTtsEngine()
        }
    }

    companion object {
        internal const val KEY_AGENT_PERSONA = "agent_persona"
        internal const val KEY_AGENT_GENDER = "agent_gender"
        internal const val KEY_CLOSE_AFTER_COMMAND = "close_after_command"
        internal const val KEY_TTS_RATE = "tts_rate"
        internal const val KEY_TTS_LIVELINESS = "tts_liveliness"

        private val CLUSTER_PREF_KEYS: List<Pair<SetupField, String>> = listOf(
            SetupField.APP_QUIET_NOTIFICATION to TrackingService.KEY_QUIET_NOTIFICATION,
            SetupField.SYSTEM_KNOB_PLAY_PAUSE to ClusterProjectionManager.KEY_KNOB_PLAY_PAUSE,
            SetupField.CLUSTER_AUTO_CONTAINER to ClusterProjectionManager.KEY_AUTO_CONTAINER,
            SetupField.CLUSTER_PREFER_FULL_DISPLAY to ClusterProjectionManager.KEY_PREFER_FULL_DISPLAY,
            SetupField.CLUSTER_MUSIC_CARD to ClusterProjectionManager.KEY_CLUSTER_MUSIC_CARD,
            SetupField.CLUSTER_WIDTH_PCT to ClusterProjectionManager.KEY_WIDTH_PCT,
            SetupField.CLUSTER_HEIGHT_PCT to ClusterProjectionManager.KEY_HEIGHT_PCT,
            SetupField.CLUSTER_OFFSET_X_PCT to ClusterProjectionManager.KEY_OFFSET_X_PCT,
            SetupField.CLUSTER_OFFSET_Y_PCT to ClusterProjectionManager.KEY_OFFSET_Y_PCT,
            SetupField.CLUSTER_SCALE_PCT to ClusterProjectionManager.KEY_SCALE_PCT,
        )

        private val CLUSTER_GEOMETRY_FIELDS: Set<SetupField> = setOf(
            SetupField.CLUSTER_WIDTH_PCT,
            SetupField.CLUSTER_HEIGHT_PCT,
            SetupField.CLUSTER_OFFSET_X_PCT,
            SetupField.CLUSTER_OFFSET_Y_PCT,
            SetupField.CLUSTER_SCALE_PCT,
        )

        private val VOICE_PREF_KEYS: List<Pair<SetupField, String>> = listOf(
            SetupField.SYSTEM_ROUTE_NAVIGATOR to RouteNavigatorUris.KEY_ROUTE_NAVIGATOR,
            SetupField.ASSISTANT_AGENT_PERSONA to KEY_AGENT_PERSONA,
            SetupField.ASSISTANT_CLOSE_AFTER_COMMAND to KEY_CLOSE_AFTER_COMMAND,
            SetupField.ASSISTANT_TTS_ENABLED to SettingsRepository.KEY_TTS_ENABLED,
            SetupField.ASSISTANT_TTS_RATE to KEY_TTS_RATE,
            SetupField.ASSISTANT_TTS_LIVELINESS to KEY_TTS_LIVELINESS,
        )
    }
}

private fun rawPrefValue(value: SetupValue): Any = when (value) {
    is SetupValue.Bool -> value.value
    is SetupValue.IntVal -> value.value
    is SetupValue.FloatVal -> value.value
    is SetupValue.Str -> value.value
    is SetupValue.StrList -> value.values
}

private fun formatThreshold(value: Float): String =
    if (value % 1f == 0f) value.toInt().toString() else value.toString()
