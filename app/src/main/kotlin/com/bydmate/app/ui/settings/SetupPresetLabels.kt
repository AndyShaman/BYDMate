package com.bydmate.app.ui.settings

import android.content.Context
import androidx.annotation.StringRes
import com.bydmate.app.R
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.charging.ChargeConnector
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.data.setup.SetupField
import com.bydmate.app.data.setup.SetupSection
import com.bydmate.app.data.setup.SetupValue
import com.bydmate.app.data.setup.SetupWarning
import com.bydmate.app.hud.HudController
import com.bydmate.app.ui.widget.WidgetTheme
import com.bydmate.app.ui.widget.WidgetVisibilityMode
import com.bydmate.app.util.APP_LANGUAGES
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.VoiceLanguage
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Localized labels, human-readable value formatting, and warning messages for `bydmate_setup_*.json`
 * import previews.
 */
object SetupPresetLabels {

    private val SECTION_TITLES: Map<SetupSection, Int> = mapOf(
        SetupSection.APP to R.string.settings_section_application_title,
        SetupSection.BATTERY to R.string.settings_section_auto_battery_title,
        SetupSection.WIDGET to R.string.settings_section_widget_title,
        SetupSection.CLUSTER to R.string.settings_display_card_mirror_title,
        SetupSection.HUD to R.string.settings_display_card_hud_title,
        SetupSection.BLIND_SPOT to R.string.settings_blindspot_header,
        SetupSection.SPLIT to R.string.settings_section_split_title,
        SetupSection.SYSTEM to R.string.settings_car_system_header,
        SetupSection.ASSISTANT to R.string.settings_section_voice_agent,
    )

    private val FIELD_TITLES: Map<SetupField, Int> = mapOf(
        // App (9)
        SetupField.APP_LANGUAGE to R.string.settings_language_title,
        SetupField.APP_FONT_SCALE to R.string.settings_font_scale_title,
        SetupField.APP_UNITS to R.string.settings_app_distance_label,
        SetupField.APP_PRESSURE_UNIT to R.string.settings_app_pressure_unit_label,
        SetupField.APP_CURRENCY to R.string.settings_app_currency_label,
        SetupField.APP_CURRENCY_CUSTOM to R.string.settings_currency_custom_title,
        SetupField.APP_MAP_TILE_SOURCE to R.string.settings_map_tile_source_label,
        SetupField.APP_AUTO_CHECK_UPDATES to R.string.settings_update_check_toggle_label,
        SetupField.APP_QUIET_NOTIFICATION to R.string.settings_quiet_notification_title,
        // Battery (4)
        SetupField.BATTERY_CHARGE_CONNECTOR to R.string.settings_charge_connector_label,
        SetupField.BATTERY_CONSUMPTION_GOOD to R.string.settings_consumption_good_label,
        SetupField.BATTERY_CONSUMPTION_BAD to R.string.settings_consumption_bad_label,
        SetupField.BATTERY_RANGE_CALC_METHOD to R.string.settings_range_calc_method_label,
        // Widget (14)
        SetupField.WIDGET_ENABLED to R.string.settings_widget_show_soc_label,
        SetupField.WIDGET_ALPHA to R.string.settings_widget_opacity_label,
        SetupField.WIDGET_SCALE to R.string.settings_widget_scale_label,
        SetupField.WIDGET_HIDE_ON_YOUTUBE to R.string.settings_widget_hide_youtube_label,
        SetupField.WIDGET_HOME_ONLY to R.string.settings_widget_home_only_label,
        SetupField.WIDGET_HIDE_IN_APPS to R.string.settings_widget_hide_apps_label,
        SetupField.WIDGET_LEFT_TAP_ZONING to R.string.settings_widget_left_tap_zoning_label,
        SetupField.WIDGET_LEFT_TAP_MODE to R.string.settings_widget_left_tap_mode_label,
        SetupField.WIDGET_LEFT_TAP_APP_PKG to R.string.settings_widget_left_tap_label,
        SetupField.WIDGET_BUTTONS_ENABLED to R.string.settings_widget_buttons_label,
        SetupField.WIDGET_VISIBILITY_MODE to R.string.settings_widget_visibility_mode_label,
        SetupField.WIDGET_SHOW_IN_APPS to R.string.settings_widget_show_apps_label,
        SetupField.WIDGET_WHITELIST_HOME to R.string.settings_widget_whitelist_home_label,
        SetupField.WIDGET_THEME to R.string.settings_widget_theme_label,
        // Cluster (11)
        SetupField.CLUSTER_MIRROR_ENABLED to R.string.settings_display_mirror_title,
        SetupField.CLUSTER_DIRECT_PROJECTION to R.string.settings_projection_mode_title,
        SetupField.CLUSTER_AUTO_CONTAINER to R.string.settings_cluster_auto_container_title,
        SetupField.CLUSTER_PREFER_FULL_DISPLAY to R.string.settings_cluster_full_display_title,
        SetupField.CLUSTER_MUSIC_CARD to R.string.settings_cluster_music_card_title,
        SetupField.CLUSTER_TARGET_PACKAGE to R.string.settings_display_app_title,
        SetupField.CLUSTER_WIDTH_PCT to R.string.settings_display_size_width,
        SetupField.CLUSTER_HEIGHT_PCT to R.string.settings_display_size_height,
        SetupField.CLUSTER_OFFSET_X_PCT to R.string.settings_display_offset_x,
        SetupField.CLUSTER_OFFSET_Y_PCT to R.string.settings_display_offset_y,
        SetupField.CLUSTER_SCALE_PCT to R.string.settings_display_scale,
        // HUD (3)
        SetupField.HUD_ENABLED to R.string.settings_display_card_hud_title,
        SetupField.HUD_SPEED_SIGN to R.string.settings_hud_speed_sign_title,
        SetupField.HUD_MODE to R.string.settings_hud_mode_title,
        // Blind spot (8)
        SetupField.BLIND_SPOT_ENABLED to R.string.settings_blindspot_header,
        SetupField.BLIND_SPOT_THRESHOLD_KMH to R.string.settings_blindspot_threshold_title,
        SetupField.BLIND_SPOT_PIP_WIDTH_PCT to R.string.settings_blindspot_pip_width_title,
        SetupField.BLIND_SPOT_MAX_SHOW_SEC to R.string.settings_blindspot_max_show_title,
        SetupField.BLIND_SPOT_BSD_GLOW to R.string.settings_blindspot_glow_title,
        SetupField.BLIND_SPOT_BOTH_ON_MAIN to R.string.settings_blindspot_both_main_title,
        SetupField.BLIND_SPOT_BOTH_ON_CLUSTER to R.string.settings_blindspot_both_cluster_title,
        SetupField.BLIND_SPOT_PIP_ROTATE_90 to R.string.settings_blindspot_rotate_title,
        // Split (5)
        SetupField.SPLIT_ENABLED to R.string.settings_split_enable_title,
        SetupField.SPLIT_NATIVE_MODE to R.string.settings_split_mechanism_title,
        SetupField.SPLIT_WIDE_PKG to R.string.settings_split_wide_app_title,
        SetupField.SPLIT_NARROW_PKG to R.string.settings_split_narrow_app_title,
        SetupField.SPLIT_NARROW_SIDE to R.string.settings_preset_field_split_narrow_side,
        // System (3)
        SetupField.SYSTEM_KNOB_PLAY_PAUSE to R.string.settings_knob_play_pause_title,
        SetupField.SYSTEM_ADB_RESTORE_ENABLED to R.string.settings_adb_restore_title,
        SetupField.SYSTEM_ROUTE_NAVIGATOR to R.string.settings_route_navigator_label,
        // Assistant (7)
        SetupField.ASSISTANT_VOICE_LANGUAGE to R.string.settings_assistant_lang_page_title,
        SetupField.ASSISTANT_AGENT_GENDER to R.string.settings_preset_field_agent_gender,
        SetupField.ASSISTANT_AGENT_PERSONA to R.string.settings_agent_persona_label,
        SetupField.ASSISTANT_CLOSE_AFTER_COMMAND to R.string.settings_voice_close_after_command_label,
        SetupField.ASSISTANT_TTS_ENABLED to R.string.settings_tts_toggle,
        SetupField.ASSISTANT_TTS_RATE to R.string.settings_tts_rate_label,
        SetupField.ASSISTANT_TTS_LIVELINESS to R.string.settings_tts_liveliness_label,
    )

    private val PERCENT_INT_FIELDS: Set<SetupField> = setOf(
        SetupField.CLUSTER_WIDTH_PCT,
        SetupField.CLUSTER_HEIGHT_PCT,
        SetupField.CLUSTER_OFFSET_X_PCT,
        SetupField.CLUSTER_OFFSET_Y_PCT,
        SetupField.CLUSTER_SCALE_PCT,
        SetupField.BLIND_SPOT_PIP_WIDTH_PCT,
        SetupField.ASSISTANT_TTS_LIVELINESS,
    )

    private val PACKAGE_FIELDS: Set<SetupField> = setOf(
        SetupField.WIDGET_LEFT_TAP_APP_PKG,
        SetupField.CLUSTER_TARGET_PACKAGE,
        SetupField.SPLIT_WIDE_PKG,
        SetupField.SPLIT_NARROW_PKG,
    )

    private val STRING_VALUE_RES: Map<SetupField, Map<String, Int>> = mapOf(
        SetupField.APP_UNITS to mapOf(
            "km" to R.string.settings_unit_km,
            "miles" to R.string.settings_unit_miles,
        ),
        SetupField.APP_PRESSURE_UNIT to mapOf(
            "bar" to R.string.settings_unit_bar,
            "psi" to R.string.settings_unit_psi,
        ),
        SetupField.BATTERY_RANGE_CALC_METHOD to mapOf(
            "auto" to R.string.settings_range_calc_auto,
            "manual" to R.string.settings_range_calc_manual,
        ),
        SetupField.WIDGET_LEFT_TAP_MODE to mapOf(
            "APP" to R.string.settings_widget_left_tap_mode_app,
            "SPLIT" to R.string.settings_widget_left_tap_mode_split,
        ),
        SetupField.WIDGET_VISIBILITY_MODE to mapOf(
            WidgetVisibilityMode.ALL.key to R.string.settings_widget_visibility_all,
            WidgetVisibilityMode.BLACKLIST.key to R.string.settings_widget_visibility_blacklist,
            WidgetVisibilityMode.WHITELIST.key to R.string.settings_widget_visibility_whitelist,
        ),
        SetupField.WIDGET_THEME to WidgetTheme.entries.associate { it.key to widgetThemeLabelRes(it) },
        SetupField.SPLIT_NARROW_SIDE to mapOf(
            "left" to R.string.split_action_side_left,
            "right" to R.string.split_action_side_right,
        ),
        SetupField.SYSTEM_ROUTE_NAVIGATOR to mapOf(
            RouteNavigatorUris.YANDEX to R.string.settings_route_navigator_yandex,
            RouteNavigatorUris.DGIS to R.string.settings_route_navigator_dgis,
            RouteNavigatorUris.MAPS to R.string.settings_route_navigator_maps,
            RouteNavigatorUris.WAZE to R.string.settings_route_navigator_waze,
            RouteNavigatorUris.MAPSME to R.string.settings_route_navigator_organic_maps_mapsme,
        ),
        SetupField.ASSISTANT_AGENT_GENDER to mapOf(
            "m" to R.string.settings_agent_gender_male,
            "f" to R.string.settings_agent_gender_female,
        ),
        SetupField.ASSISTANT_AGENT_PERSONA to mapOf(
            AgentPersona.SNARKY.id to R.string.settings_persona_snarky,
            AgentPersona.NAVIGATOR.id to R.string.settings_persona_navigator,
            AgentPersona.ENGINEER.id to R.string.settings_persona_engineer,
            AgentPersona.BAD_SANTA.id to R.string.settings_persona_bad_santa,
            AgentPersona.KIND_REINDEER.id to R.string.settings_persona_kind_reindeer,
        ),
    )

    private val HUD_MODE_RES: Map<Int, Int> = mapOf(
        HudController.MODE_GLASS_ONLY to R.string.settings_hud_mode_1,
        HudController.MODE_NAVI_STATUS to R.string.settings_hud_mode_2,
        HudController.MODE_LMCN to R.string.settings_hud_mode_3,
    )

    @StringRes
    fun sectionTitleRes(section: SetupSection): Int = SECTION_TITLES.getValue(section)

    @StringRes
    fun fieldTitleRes(field: SetupField): Int = FIELD_TITLES.getValue(field)

    fun formatValue(context: Context, field: SetupField, value: SetupValue?): String = when (value) {
        null -> "—"
        is SetupValue.Bool -> formatBool(context, field, value.value)
        is SetupValue.IntVal -> formatInt(context, field, value.value)
        is SetupValue.FloatVal -> formatFloat(field, value.value)
        is SetupValue.Str -> formatString(context, field, value.value)
        is SetupValue.StrList -> formatStringList(context, value.values)
    }

    fun formatWarning(context: Context, warning: SetupWarning): String = when (warning) {
        is SetupWarning.MissingPackage -> context.getString(
            R.string.settings_preset_warn_missing_package,
            context.getString(fieldTitleRes(warning.field)),
            warning.packageName,
        )
        is SetupWarning.IncompatibleWithCurrentState -> context.getString(
            R.string.settings_preset_warn_incompatible,
            context.getString(fieldTitleRes(warning.field)),
        )
        SetupWarning.OverlayPermissionRequired ->
            context.getString(R.string.settings_preset_warn_overlay_permission)
        SetupWarning.BlindSpotPermissionRequired ->
            context.getString(R.string.settings_preset_warn_blind_spot_permission)
        SetupWarning.AdbRestoreUnsupported ->
            context.getString(R.string.settings_preset_warn_adb_restore_unsupported)
        SetupWarning.DirectProjectionForced ->
            context.getString(R.string.settings_preset_warn_direct_projection_forced)
        SetupWarning.RebootMayBeRequired ->
            context.getString(R.string.settings_preset_warn_reboot_required)
        is SetupWarning.VoiceLanguageSideEffects -> formatVoiceLanguageWarning(context, warning)
        is SetupWarning.IgnoredUnknownKeys ->
            context.getString(R.string.settings_preset_warn_unknown_keys, warning.keys.size)
    }

    private fun formatBool(context: Context, field: SetupField, value: Boolean): String = when (field) {
        SetupField.CLUSTER_DIRECT_PROJECTION -> context.getString(
            if (value) R.string.settings_projection_mode_direct else R.string.settings_projection_mode_vd,
        )
        SetupField.SPLIT_NATIVE_MODE -> context.getString(
            if (value) R.string.settings_split_mechanism_native else R.string.settings_split_mechanism_freeform,
        )
        else -> context.getString(
            if (value) R.string.settings_display_state_on else R.string.settings_display_state_off,
        )
    }

    private fun formatInt(context: Context, field: SetupField, value: Int): String = when {
        field in PERCENT_INT_FIELDS -> "$value%"
        field == SetupField.BLIND_SPOT_THRESHOLD_KMH ->
            "$value ${context.getString(R.string.auto_unit_kmh)}"
        field == SetupField.BLIND_SPOT_MAX_SHOW_SEC ->
            if (value == 0) context.getString(R.string.settings_blindspot_max_show_off)
            else context.getString(R.string.settings_blindspot_max_show_value, value)
        field == SetupField.HUD_MODE ->
            HUD_MODE_RES[value]?.let(context::getString) ?: value.toString()
        else -> value.toString()
    }

    private fun formatFloat(field: SetupField, value: Float): String = when (field) {
        SetupField.WIDGET_ALPHA, SetupField.WIDGET_SCALE -> "${(value * 100f).roundToInt()}%"
        SetupField.APP_FONT_SCALE, SetupField.ASSISTANT_TTS_RATE -> "${formatScaleFloat(value)}x"
        else -> formatCleanFloat(value)
    }

    private fun formatString(context: Context, field: SetupField, value: String): String {
        STRING_VALUE_RES[field]?.get(value)?.let { return context.getString(it) }
        if (field in PACKAGE_FIELDS) return resolvePackageLabel(context, value)
        return when (field) {
            SetupField.APP_LANGUAGE -> APP_LANGUAGES.firstOrNull { it.first == value }?.second ?: value
            SetupField.APP_CURRENCY -> formatCurrencyValue(context, value)
            SetupField.APP_MAP_TILE_SOURCE -> when (value) {
                "osm" -> "OpenStreetMap"
                "amap" -> "Amap"
                else -> value
            }
            SetupField.BATTERY_CHARGE_CONNECTOR -> ChargeConnector.fromKey(value).label
            SetupField.ASSISTANT_VOICE_LANGUAGE -> VoiceLanguage.fromCode(value).nativeName
            else -> value
        }
    }

    private const val MAX_LIST_PREVIEW_LABELS = 3

    private fun formatStringList(context: Context, values: List<String>): String = when {
        values.isEmpty() -> context.getString(R.string.settings_widget_hide_apps_none)
        values.size <= MAX_LIST_PREVIEW_LABELS ->
            values.joinToString(", ") { resolvePackageLabel(context, it) }
        else -> values.take(MAX_LIST_PREVIEW_LABELS).joinToString(", ") { resolvePackageLabel(context, it) } +
            " (+${values.size - MAX_LIST_PREVIEW_LABELS})"
    }

    private fun formatVoiceLanguageWarning(
        context: Context,
        warning: SetupWarning.VoiceLanguageSideEffects,
    ): String {
        val langName = VoiceLanguage.fromCode(warning.languageCode).nativeName
        val resId = when {
            warning.togglesAgent && warning.switchesVoice ->
                R.string.settings_preset_warn_voice_lang_agent_and_voice
            warning.togglesAgent -> R.string.settings_preset_warn_voice_lang_agent
            else -> R.string.settings_preset_warn_voice_lang_voice
        }
        return context.getString(resId, langName)
    }
}

private fun formatCurrencyValue(context: Context, code: String): String =
    if (code == SettingsRepository.CUSTOM_CURRENCY_CODE) {
        context.getString(R.string.settings_currency_custom_title)
    } else {
        SettingsRepository.CURRENCIES.firstOrNull { it.code == code }
            ?.let { "${it.code} (${it.symbol})" }
            ?: code
    }

private fun resolvePackageLabel(context: Context, pkg: String): String = runCatching {
    val pm = context.packageManager
    pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
}.getOrDefault(pkg)

private fun formatCleanFloat(value: Float): String =
    if (value % 1f == 0f) value.toInt().toString()
    else String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')

private fun formatScaleFloat(value: Float): String {
    val trimmed = String.format(Locale.US, "%.2f", value).trimEnd('0')
    return if (trimmed.endsWith('.')) "${trimmed}0" else trimmed
}
