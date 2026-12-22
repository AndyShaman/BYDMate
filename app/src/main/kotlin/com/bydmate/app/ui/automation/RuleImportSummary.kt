package com.bydmate.app.ui.automation

import android.content.Context
import com.bydmate.app.R
import com.bydmate.app.data.automation.ActionDispatcher
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.OneShotTrigger
import com.bydmate.app.data.automation.PowerOffWiperRule
import com.bydmate.app.data.automation.RouteNavigatorUris
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.SharedRule
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.WaitConditionSpec
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.data.telegram.TELEGRAM_REPORT_KIND
import com.bydmate.app.util.appLocalizedContext
import org.json.JSONObject
import java.time.ZoneId

/** The import preview as text: built off the main thread when a file is picked. */
data class RuleImportPreview(
    /** «Все условия» or «Любое условие»: how the triggers combine. */
    val logic: String,
    val triggers: List<String>,
    val actions: List<String>,
    val flags: String,
    val constraintLogic: String = "",
    val constraints: List<String> = emptyList(),
)

/**
 * The lines of the import preview. Built from what runs (the kind and its parameters), never
 * from the display names in the file: a file can label a call with autodial «Уведомление».
 */
internal object RuleImportSummary {

    private val ACTION_KIND_LABELS = mapOf(
        "param" to R.string.automation_action_dplus_command,
        "notification" to R.string.automation_action_notification,
        "notification_silent" to R.string.automation_action_notification,
        "notification_sound" to R.string.automation_action_notification,
        "app_launch" to R.string.automation_action_app_launch,
        "app_close" to R.string.automation_action_app_close,
        "call" to R.string.automation_action_call,
        "navigate" to R.string.automation_action_navigate,
        "url" to R.string.automation_action_url,
        "yandex_music" to R.string.automation_action_yandex_music,
        "youtube" to R.string.widget_button_icon_youtube,
        "go_home" to R.string.widget_button_icon_home,
        "go_back" to R.string.automation_action_go_back,
        "delay" to R.string.automation_action_delay,
        WaitConditionAction.KIND to R.string.auto_ui_action_wait_condition,
        "media_volume" to R.string.automation_action_media_volume,
        "sentry" to R.string.automation_action_sentry,
        "hotspot" to R.string.automation_action_hotspot,
        "cluster_projection" to R.string.automation_action_cluster_projection,
        "speak" to R.string.automation_action_speak,
        "agent_query" to R.string.automation_action_agent_query,
        "split_screen" to R.string.automation_action_split_screen,
        "split_screen_close" to R.string.automation_action_split_screen_close,
        "split_screen_toggle" to R.string.automation_action_split_screen_toggle,
        TELEGRAM_REPORT_KIND to R.string.automation_action_tg_report,
    )

    /** Kinds whose decisive parameter is one text field of the payload. */
    private val ACTION_TEXT_FIELDS = mapOf(
        "url" to "url",
        "speak" to "text",
        "agent_query" to "prompt",
        "youtube" to "query",
    )

    /** Kinds whose `minimize` flag sends the app to the background after the launch. */
    private val MINIMIZE_KINDS = setOf("app_launch", "url", "yandex_music", "youtube")

    private val TRIGGER_TYPE_LABELS = mapOf(
        "place_enter" to R.string.automation_trigger_type_place,
        "place_exit" to R.string.automation_trigger_type_place,
        "time_of_day" to R.string.automation_trigger_type_time_of_day,
        "time_range" to R.string.automation_trigger_type_schedule,
        "service_start" to R.string.automation_trigger_type_service_start,
        PowerOffWiperRule.KIND to R.string.automation_trigger_type_power_off,
        "network_available" to R.string.automation_trigger_type_internet,
        "button_press" to R.string.automation_trigger_type_button_press,
        "steering_key" to R.string.automation_trigger_type_steering_key,
        "voice" to R.string.automation_trigger_type_voice,
        AutomationEngine.TRIGGER_KIND_BT_CONNECTED to R.string.automation_trigger_type_bt_connected,
        AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED to R.string.automation_trigger_type_bt_disconnected,
        AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED to R.string.auto_ui_constraint_type_internet,
    )

    /**
     * Every line of [rule] in one pass. [autoGo] is the dispatcher's own answer to «will this
     * navigate press «Поехали» itself here» (ActionDispatcher.autoGoWillRun).
     */
    fun preview(rule: SharedRule, context: Context, autoGo: (JSONObject) -> Boolean): RuleImportPreview {
        val lc = context.appLocalizedContext()
        val constraintLogic = if (rule.constraints.isEmpty()) {
            ""
        } else {
            lc.getString(
                if (rule.constraintLogic == "OR") R.string.automation_import_constraint_logic_any
                else R.string.automation_import_constraint_logic_all,
            )
        }
        return RuleImportPreview(
            logic = lc.getString(if (rule.triggerLogic == "OR") R.string.automation_import_logic_any else R.string.automation_import_logic_all),
            triggers = rule.triggers.map { trigger(it, context) },
            actions = rule.actions.map { action(it, context, autoGo) },
            flags = flags(rule, context),
            constraintLogic = constraintLogic,
            constraints = rule.constraints.map { constraint(it, context) },
        )
    }

    /** «Звонок: +375291234567, Звонить автоматически», «Команда автомобилю: Закрыть все окна (车窗关闭)». */
    fun action(action: ActionDef, context: Context, autoGo: (JSONObject) -> Boolean = { false }): String {
        val lc = context.appLocalizedContext()
        if (action.kind == "toggle") return toggleDisplayName(context, action.payload.orEmpty())
        val labelRes = when (action.kind) {
            "media_key" -> ActionDispatcher.mediaKeyNameRes(action.payload)
            "screen" -> ActionDispatcher.screenNameRes(action.payload)
            else -> ACTION_KIND_LABELS[action.kind]
        }
        val label = labelRes?.let { lc.getString(it) } ?: action.kind
        // Same default as the dispatcher: no flag, no minimize.
        val minimize = lc.getString(R.string.automation_import_minimize)
            .takeIf { action.kind in MINIMIZE_KINDS && payloadJson(action.payload).optBoolean("minimize", false) }
        val detail = listOfNotNull(actionDetail(action, lc, autoGo), minimize).filter { it.isNotBlank() }.joinToString(", ")
        return if (detail.isBlank()) label else "$label: $detail"
    }

    @Suppress("CyclomaticComplexMethod") // one branch per action kind
    private fun actionDetail(action: ActionDef, lc: Context, autoGo: (JSONObject) -> Boolean): String? {
        val json = payloadJson(action.payload)
        return when (action.kind) {
            "param" -> paramDetail(action.command, lc)
            "notification", "notification_silent", "notification_sound" ->
                listOf(json.optString("title"), json.optString("text")).filter { it.isNotBlank() }.joinToString(" / ")
            "app_launch", "app_close" -> json.optString("packageName")
            "call" -> callDetail(json, lc)
            "delay" -> action.payload?.toLongOrNull()?.let { durationText(it, lc) } ?: action.payload
            WaitConditionAction.KIND -> WaitConditionSpec.fromJson(action.payload)?.let { waitDetail(it, lc) }
            "media_volume" -> action.payload
            "sentry", "hotspot", "cluster_projection" ->
                lc.getString(if (action.payload == "1") R.string.auto_enum_on else R.string.auto_enum_off)
            TELEGRAM_REPORT_KIND -> (action.reportFields().map { lc.getString(it.labelRes) } + action.reportText())
                .filter { it.isNotBlank() }.joinToString(", ")
            else -> launchDetail(action.kind, json, lc, autoGo) ?: ACTION_TEXT_FIELDS[action.kind]?.let { json.optString(it) }
        }
    }

    /** State-phrased line for a «Только если» constraint (e.g. «Находится в месте: В месте «Дача»»). */
    fun constraint(
        constraint: TriggerDef,
        context: Context,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val lc = context.appLocalizedContext()
        return when (constraint.kind) {
            "place_enter", "place_exit" -> placeValue(constraint, lc, inConstraint = true)
            AutomationEngine.TRIGGER_KIND_BT_CONNECTED ->
                labeledValue(
                    lc.getString(R.string.auto_ui_constraint_type_bt_connected),
                    constraint.displayName.ifBlank { constraint.value },
                )
            AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED ->
                labeledValue(
                    lc.getString(R.string.auto_ui_constraint_type_bt_disconnected),
                    constraint.displayName.ifBlank { constraint.value },
                )
            AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED ->
                labeledValue(
                    lc.getString(R.string.auto_ui_constraint_type_internet),
                    internetValue(constraint, lc),
                )
            else -> trigger(constraint, context, now, zone)
        }
    }

    /** The trigger type and its key value, e.g. «Скорость > 7 км/ч», «Место: Въезд в «Дача»». */
    fun trigger(
        trigger: TriggerDef,
        context: Context,
        now: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val lc = context.appLocalizedContext()
        if (trigger.kind == OneShotTrigger.KIND) {
            // «завтра в 08:00, один раз», as the rule card words it; an unreadable moment as written.
            val at = OneShotTrigger.momentMs(trigger.value, zone) ?: return trigger.value
            return lc.getString(R.string.auto_ui_phrase_once, whenText(at, lc, now, zone))
        }
        val typeRes = TRIGGER_TYPE_LABELS[trigger.kind]
            ?: return paramTrigger(trigger, lc) + if (trigger.holdSeconds > 0) " (${holdDurationText(trigger.holdSeconds, lc)})" else ""
        val value = triggerValue(trigger, lc)
        return if (value.isNullOrBlank()) lc.getString(typeRes) else "${lc.getString(typeRes)}: $value"
    }

    private fun triggerValue(trigger: TriggerDef, lc: Context): String? = when (trigger.kind) {
        "place_enter", "place_exit" -> placeValue(trigger, lc)
        "time_of_day" -> TIME_OF_DAY_NAMES.toMap()[trigger.value]?.let { lc.getString(it) } ?: trigger.value
        "time_range" -> ScheduleSpec.fromJson(trigger.value)?.let { scheduleDisplayName(lc, it) } ?: trigger.value
        "button_press" -> trigger.value
        "steering_key" -> steeringKeyValue(trigger, lc)
        "voice" -> "«${trigger.value}»"
        AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
        AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED -> trigger.displayName.ifBlank { trigger.value }
        AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED -> internetValue(trigger, lc)
        else -> null
    }

    private fun steeringKeyValue(trigger: TriggerDef, lc: Context): String {
        val label = trigger.value.toIntOrNull()?.takeIf { it > 0 }?.let { steeringKeyLabel(lc, it) }
            ?: lc.getString(R.string.automation_trigger_steering_key_unassigned)
        return if (trigger.press == TriggerDef.PRESS_DOUBLE) {
            "$label, ${lc.getString(R.string.automation_trigger_steering_key_double)}"
        } else {
            label
        }
    }

    private fun paramTrigger(trigger: TriggerDef, lc: Context): String {
        val option = TRIGGER_PARAMS.find { it.param == trigger.param }
            ?: return "${trigger.param} ${trigger.operator} ${trigger.value}"
        val value = option.enumValues?.firstOrNull { it.first == trigger.value }?.let { lc.getString(it.second) }
            ?: listOf(trigger.value, option.unitRes?.let { lc.getString(it) }.orEmpty()).filter { it.isNotBlank() }.joinToString(" ")
        return "${lc.getString(option.nameRes)} ${trigger.operator} $value"
    }

    /** The rule settings in one line: cooldown plus every switch that is on. */
    fun flags(rule: SharedRule, context: Context): String {
        val lc = context.appLocalizedContext()
        val on = listOfNotNull(
            lc.getString(R.string.automation_rule_cooldown, rule.cooldownSeconds),
            lc.getString(R.string.automation_setting_park_only).takeIf { rule.requirePark },
            lc.getString(R.string.automation_setting_confirm_before).takeIf { rule.confirmBeforeExecute },
            lc.getString(R.string.automation_setting_once_per_trip).takeIf { rule.fireOncePerTrip },
            lc.getString(R.string.automation_setting_play_sound).takeIf { rule.playSound },
        )
        return on.joinToString(" · ")
    }

    private fun payloadJson(payload: String?): JSONObject =
        runCatching { JSONObject(payload ?: "{}") }.getOrDefault(JSONObject())
}

/** Yandex Music modes that search for the `query` of the payload. */
private val MUSIC_QUERY_MODES = setOf("play", "search")

/** What navigate, Yandex Music and the split really run; null for the other kinds. */
private fun launchDetail(kind: String, json: JSONObject, lc: Context, autoGo: (JSONObject) -> Boolean): String? = when (kind) {
    "navigate" -> navigateDetail(json, lc, autoGo)
    "yandex_music" -> musicDetail(json)
    "split_screen" -> "${json.optString("narrow")} / ${json.optString("wide")}, ${splitSide(json, lc)}"
    else -> null
}

/**
 * Where the route goes, in the dispatcher's own order: the navigator's saved Home/Work
 * shortcut, else a search query, else the coordinates; then the flags that change what runs.
 */
private fun navigateDetail(json: JSONObject, lc: Context, autoGo: (JSONObject) -> Boolean): String {
    val shortcut = json.optString("shortcut").takeIf(String::isNotBlank)
    val query = json.optString("query").takeIf(String::isNotBlank)
    val target = when {
        shortcut == "home" -> lc.getString(R.string.automation_import_nav_home)
        shortcut == "work" -> lc.getString(R.string.automation_import_nav_work)
        shortcut != null -> "shortcut=$shortcut"
        query != null -> lc.getString(R.string.automation_import_nav_search, query)
        else -> "${json.optString("name")} ${json.optString("lat")}, ${json.optString("lon")}".trim()
    }
    val flags = listOfNotNull(
        lc.getString(R.string.automation_import_nav_show)
            .takeIf { shortcut == null && query == null && json.optBoolean("show", false) },
        // A route the dispatcher cannot press «Поехали» on (Maps, 2GIS) is still a route: no flag.
        lc.getString(R.string.automation_import_nav_go)
            .takeIf { autoGo(json) },
        lc.getString(R.string.automation_import_nav_maps)
            .takeIf { json.optString("app").trim().equals(RouteNavigatorUris.MAPS, ignoreCase = true) },
    )
    return (listOf(target) + flags).joinToString(", ")
}

/** The mode as the dispatcher reads it (none = «Моя волна»), with the query it searches for. */
private fun musicDetail(json: JSONObject): String {
    val mode = json.optString("mode").ifBlank { "mybeat" }
    val query = json.optString("query")
    return if (mode in MUSIC_QUERY_MODES && query.isNotBlank()) "$mode «$query»" else mode
}

/** «Интернет сейчас: Есть (30 с, остановить)»: what is awaited, how long, and what happens then. */
private fun waitDetail(spec: WaitConditionSpec, lc: Context): String {
    val onTimeout = if (spec.onTimeout == WaitConditionAction.ON_TIMEOUT_CONTINUE) R.string.auto_ui_wait_continue
        else R.string.auto_ui_wait_stop
    val limit = durationText(spec.timeoutSeconds * 1000L, lc)
    return "${RuleImportSummary.constraint(spec.condition, lc)} ($limit, ${decapitalize(lc.getString(onTimeout), lc)})"
}

private fun splitSide(json: JSONObject, lc: Context): String = when (val side = json.optString("side")) {
    "left" -> lc.getString(R.string.split_action_side_left)
    "right" -> lc.getString(R.string.split_action_side_right)
    else -> side
}

private fun callDetail(json: JSONObject, lc: Context): String {
    val phone = json.optString("phone").ifBlank { lc.getString(R.string.automation_import_contact_missing) }
    return if (json.optBoolean("autoDial", false)) "$phone, ${lc.getString(R.string.automation_call_auto_dial_label)}" else phone
}

/** «Закрыть все окна (车窗关闭)», «Температура: 22 °C (设置温度22)»; an unknown command as it is. */
private fun paramDetail(command: String, lc: Context): String =
    (ACTION_COMMANDS.find { it.command == command }?.let { lc.getString(it.nameRes) } ?: levelActionName(command, lc))
        ?.let { "$it ($command)" } ?: command

private fun placeValue(trigger: TriggerDef, lc: Context, inConstraint: Boolean = false): String {
    val prefix = when {
        inConstraint && trigger.kind == "place_enter" -> R.string.auto_ui_constraint_place_in
        inConstraint -> R.string.auto_ui_constraint_place_out
        trigger.kind == "place_enter" -> R.string.automation_trigger_place_enter_prefix
        else -> R.string.automation_trigger_place_exit_prefix
    }
    return "${lc.getString(prefix)} «${trigger.placeName.orEmpty()}»"
}

private fun internetValue(trigger: TriggerDef, lc: Context): String {
    val wantOnline = (trigger.value != "0") xor (trigger.operator == "!=")
    return lc.getString(if (wantOnline) R.string.auto_ui_internet_yes else R.string.auto_ui_internet_no)
}

private fun labeledValue(label: String, value: String): String =
    if (value.isBlank()) label else "$label: $value"
