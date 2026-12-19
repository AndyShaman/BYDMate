package com.bydmate.app.data.setup

import com.bydmate.app.split.SplitPair
import com.bydmate.app.ui.widget.WidgetTheme

/** Logical grouping of settings inside a `bydmate_setup_*.json` preset file. */
enum class SetupSection(val jsonKey: String) {
    APP("app"),
    BATTERY("battery"),
    WIDGET("widget"),
    CLUSTER("cluster"),
    HUD("hud"),
    BLIND_SPOT("blind_spot"),
    SPLIT("split"),
    SYSTEM("system"),
    ASSISTANT("assistant"),
}

/**
 * Every share-safe setting carried by a setup preset (strictly 64 fields — zero secrets,
 * keys, tokens, personal addresses, tariffs, or hardware-bound positions/keycodes).
 */
enum class SetupField(
    val section: SetupSection,
    val jsonKey: String,
) {
    // App (9)
    APP_LANGUAGE(SetupSection.APP, "language"),
    APP_FONT_SCALE(SetupSection.APP, "font_scale"),
    APP_UNITS(SetupSection.APP, "units"),
    APP_PRESSURE_UNIT(SetupSection.APP, "pressure_unit"),
    APP_CURRENCY(SetupSection.APP, "currency"),
    APP_CURRENCY_CUSTOM(SetupSection.APP, "currency_custom"),
    APP_MAP_TILE_SOURCE(SetupSection.APP, "map_tile_source"),
    APP_AUTO_CHECK_UPDATES(SetupSection.APP, "auto_check_updates"),
    APP_QUIET_NOTIFICATION(SetupSection.APP, "quiet_notification"),

    // Battery (4)
    BATTERY_CHARGE_CONNECTOR(SetupSection.BATTERY, "charge_connector"),
    BATTERY_CONSUMPTION_GOOD(SetupSection.BATTERY, "consumption_good"),
    BATTERY_CONSUMPTION_BAD(SetupSection.BATTERY, "consumption_bad"),
    BATTERY_RANGE_CALC_METHOD(SetupSection.BATTERY, "range_calc_method"),

    // Widget (14)
    WIDGET_ENABLED(SetupSection.WIDGET, "enabled"),
    WIDGET_ALPHA(SetupSection.WIDGET, "alpha"),
    WIDGET_SCALE(SetupSection.WIDGET, "scale"),
    WIDGET_HIDE_ON_YOUTUBE(SetupSection.WIDGET, "hide_on_youtube"),
    WIDGET_HOME_ONLY(SetupSection.WIDGET, "home_only"),
    WIDGET_HIDE_IN_APPS(SetupSection.WIDGET, "hide_in_apps"),
    WIDGET_LEFT_TAP_ZONING(SetupSection.WIDGET, "left_tap_zoning"),
    WIDGET_LEFT_TAP_MODE(SetupSection.WIDGET, "left_tap_mode"),
    WIDGET_LEFT_TAP_APP_PKG(SetupSection.WIDGET, "left_tap_app_pkg"),
    WIDGET_BUTTONS_ENABLED(SetupSection.WIDGET, "buttons_enabled"),
    WIDGET_VISIBILITY_MODE(SetupSection.WIDGET, "visibility_mode"),
    WIDGET_SHOW_IN_APPS(SetupSection.WIDGET, "show_in_apps"),
    WIDGET_WHITELIST_HOME(SetupSection.WIDGET, "whitelist_home"),
    WIDGET_THEME(SetupSection.WIDGET, "theme"),

    // Cluster (11)
    CLUSTER_MIRROR_ENABLED(SetupSection.CLUSTER, "mirror_enabled"),
    CLUSTER_DIRECT_PROJECTION(SetupSection.CLUSTER, "direct_projection"),
    CLUSTER_AUTO_CONTAINER(SetupSection.CLUSTER, "auto_container"),
    CLUSTER_PREFER_FULL_DISPLAY(SetupSection.CLUSTER, "prefer_full_display"),
    CLUSTER_MUSIC_CARD(SetupSection.CLUSTER, "music_card"),
    CLUSTER_TARGET_PACKAGE(SetupSection.CLUSTER, "target_package"),
    CLUSTER_WIDTH_PCT(SetupSection.CLUSTER, "width_pct"),
    CLUSTER_HEIGHT_PCT(SetupSection.CLUSTER, "height_pct"),
    CLUSTER_OFFSET_X_PCT(SetupSection.CLUSTER, "offset_x_pct"),
    CLUSTER_OFFSET_Y_PCT(SetupSection.CLUSTER, "offset_y_pct"),
    CLUSTER_SCALE_PCT(SetupSection.CLUSTER, "scale_pct"),

    // HUD (3)
    HUD_ENABLED(SetupSection.HUD, "enabled"),
    HUD_SPEED_SIGN(SetupSection.HUD, "speed_sign"),
    HUD_MODE(SetupSection.HUD, "mode"),

    // Blind spot (8)
    BLIND_SPOT_ENABLED(SetupSection.BLIND_SPOT, "enabled"),
    BLIND_SPOT_THRESHOLD_KMH(SetupSection.BLIND_SPOT, "threshold_kmh"),
    BLIND_SPOT_PIP_WIDTH_PCT(SetupSection.BLIND_SPOT, "pip_width_pct"),
    BLIND_SPOT_MAX_SHOW_SEC(SetupSection.BLIND_SPOT, "max_show_sec"),
    BLIND_SPOT_BSD_GLOW(SetupSection.BLIND_SPOT, "bsd_glow"),
    BLIND_SPOT_BOTH_ON_MAIN(SetupSection.BLIND_SPOT, "both_on_main"),
    BLIND_SPOT_BOTH_ON_CLUSTER(SetupSection.BLIND_SPOT, "both_on_cluster"),
    BLIND_SPOT_PIP_ROTATE_90(SetupSection.BLIND_SPOT, "pip_rotate_90"),

    // Split (5)
    SPLIT_ENABLED(SetupSection.SPLIT, "enabled"),
    SPLIT_NATIVE_MODE(SetupSection.SPLIT, "native_mode"),
    SPLIT_WIDE_PKG(SetupSection.SPLIT, "wide_pkg"),
    SPLIT_NARROW_PKG(SetupSection.SPLIT, "narrow_pkg"),
    SPLIT_NARROW_SIDE(SetupSection.SPLIT, "narrow_side"),

    // System (3)
    SYSTEM_KNOB_PLAY_PAUSE(SetupSection.SYSTEM, "knob_play_pause"),
    SYSTEM_ADB_RESTORE_ENABLED(SetupSection.SYSTEM, "adb_restore_enabled"),
    SYSTEM_ROUTE_NAVIGATOR(SetupSection.SYSTEM, "route_navigator"),

    // Assistant (7)
    ASSISTANT_VOICE_LANGUAGE(SetupSection.ASSISTANT, "voice_language"),
    ASSISTANT_AGENT_GENDER(SetupSection.ASSISTANT, "agent_gender"),
    ASSISTANT_AGENT_PERSONA(SetupSection.ASSISTANT, "agent_persona"),
    ASSISTANT_CLOSE_AFTER_COMMAND(SetupSection.ASSISTANT, "close_after_command"),
    ASSISTANT_TTS_ENABLED(SetupSection.ASSISTANT, "tts_enabled"),
    ASSISTANT_TTS_RATE(SetupSection.ASSISTANT, "tts_rate"),
    ASSISTANT_TTS_LIVELINESS(SetupSection.ASSISTANT, "tts_liveliness"),
    ;

    val fullKey: String get() = "${section.jsonKey}.$jsonKey"
}

/** Typed value stored for a [SetupField]. */
sealed class SetupValue {
    data class Bool(val value: Boolean) : SetupValue()
    data class IntVal(val value: Int) : SetupValue()
    data class FloatVal(val value: Float) : SetupValue()
    data class Str(val value: String) : SetupValue()
    data class StrList(val values: List<String>) : SetupValue()
}

/** Validated, share-safe setup preset ready for export, preview, or apply. */
data class SetupPreset(
    val name: String,
    val values: Map<SetupField, SetupValue>,
    val ignoredKeys: List<String> = emptyList(),
)

/** Outcome of parsing a `bydmate_setup_*.json` document. */
sealed class SetupPresetParseResult {
    data class Ok(val preset: SetupPreset) : SetupPresetParseResult()
    object Invalid : SetupPresetParseResult()
    object NewerVersion : SetupPresetParseResult()
}

/**
 * Theme that [SetupField.WIDGET_ALPHA] among these values belongs to: the one stored next to it, or
 * classic for a preset made before themes existed.
 */
internal fun Map<SetupField, SetupValue>.widgetAlphaTheme(): WidgetTheme =
    WidgetTheme.fromKey((this[SetupField.WIDGET_THEME] as? SetupValue.Str)?.value) ?: WidgetTheme.CLASSIC

/** One setting mutation that [SetupPresetApplier.apply] will perform. */
data class SetupChange(
    val field: SetupField,
    val before: SetupValue?,
    val after: SetupValue,
)

/** Advisory or skip notice surfaced to the user in the import preview. */
sealed class SetupWarning {
    data class MissingPackage(val field: SetupField, val packageName: String) : SetupWarning()
    data class IncompatibleWithCurrentState(val field: SetupField) : SetupWarning()
    object OverlayPermissionRequired : SetupWarning()
    object BlindSpotPermissionRequired : SetupWarning()
    object AdbRestoreUnsupported : SetupWarning()
    object DirectProjectionForced : SetupWarning()
    object RebootMayBeRequired : SetupWarning()
    data class VoiceLanguageSideEffects(
        val languageCode: String,
        val togglesAgent: Boolean,
        val switchesVoice: Boolean,
    ) : SetupWarning()
    data class IgnoredUnknownKeys(val keys: List<String>) : SetupWarning()
}

/** Device and runtime capabilities consulted while computing a [SetupPreview]. */
@Suppress("LongParameterList") // flat capability snapshot matching every preview gate
data class SetupEnvironment(
    val isPackageInstalled: (String) -> Boolean = { true },
    val canDrawOverlays: Boolean = true,
    val hasCameraPermission: Boolean = true,
    val adbRestoreSupported: Boolean = true,
    val directProjectionForced: Boolean = false,
    val platformizedSplitFirmware: Boolean = false,
    val voiceLanguageTogglesAgent: (String) -> Boolean = { false },
    val voiceLanguageSwitchesVoice: (String) -> Boolean = { false },
    /** Stored opacity of a widget theme, selected or not. */
    val widgetAlphaOf: (WidgetTheme) -> Float = { it.defaultAlpha },
)

/** Precomputed, TOCTOU-safe plan shown to the owner before applying a preset. */
data class SetupPreview(
    val preset: SetupPreset,
    val applicableChanges: List<SetupChange>,
    val unchangedCount: Int,
    val skippedFields: Set<SetupField>,
    val warnings: List<SetupWarning>,
    val resolvedSplitPair: SplitPair? = null,
)
