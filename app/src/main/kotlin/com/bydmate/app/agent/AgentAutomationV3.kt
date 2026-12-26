package com.bydmate.app.agent

import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.BtMacRedaction
import com.bydmate.app.data.automation.ConstraintValidationError
import com.bydmate.app.data.automation.HoldPresets
import com.bydmate.app.data.automation.PairedBluetoothDevice
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.automation.RuleDraftValidator
import com.bydmate.app.data.automation.TriggerValidationError
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.WaitConditionSpec
import com.bydmate.app.data.automation.strictJsonInt
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.TriggerDef
import org.json.JSONArray
import org.json.JSONObject

/** Result of parsing one trigger/action draft: either a built value, or a fixed Russian error. */
internal sealed class Built<out T> {
    data class Value<T>(val value: T) : Built<T>()
    data class Error(val message: String) : Built<Nothing>()
}

/** The «Только если» part of a rule draft. */
internal data class OnlyIfDraft(val constraints: List<TriggerDef>, val logic: String)

/**
 * The #551 parts of a create_automation draft: hold time, «Только если» and «Ждать условие».
 * [buildTrigger] parses the kinds a constraint shares with a trigger.
 */
internal class AutomationDraftParser(private val buildTrigger: suspend (JSONObject) -> Built<TriggerDef>) {

    /** A trigger with its optional hold_seconds. */
    suspend fun trigger(t: JSONObject): Built<TriggerDef> {
        val hold = seconds(t, "hold_seconds", default = 0)?.takeIf { it in 0..HoldPresets.MAX_SECONDS }
            ?: return Built.Error("hold_seconds должно быть целым числом 0..${HoldPresets.MAX_SECONDS}")
        val built = buildTrigger(t)
        if (hold == 0 || built !is Built.Value) return built
        if (built.value.kind != "param") return Built.Error("hold_seconds можно указать только для триггера param")
        return Built.Value(built.value.copy(holdSeconds = hold))
    }

    /** The optional constraints and constraint_logic of a rule. */
    suspend fun onlyIf(args: JSONObject): Built<OnlyIfDraft> {
        val logic = keyword(args, "constraint_logic", default = "AND")?.uppercase()?.takeIf { it == "AND" || it == "OR" }
            ?: return Built.Error("constraint_logic должно быть AND или OR")
        if (!args.has("constraints") || args.isNull("constraints")) return Built.Value(OnlyIfDraft(emptyList(), logic))
        val items = args.optJSONArray("constraints") ?: return Built.Error("constraints должно быть списком")
        val constraints = mutableListOf<TriggerDef>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: return Built.Error("некорректное описание ограничения")
            when (val r = constraint(item)) {
                is Built.Error -> return r
                is Built.Value -> constraints += r.value
            }
        }
        RuleDraftValidator.validateConstraints(constraints)?.let { return Built.Error(constraintErrorText(it)) }
        return Built.Value(OnlyIfDraft(constraints, logic))
    }

    /** A «Ждать условие» action. */
    suspend fun waitCondition(a: JSONObject): Built<ActionDef> {
        val conditionArg = a.optJSONObject("condition")
            ?: return Built.Error("для wait_condition не указано условие (поле condition)")
        val timeouts = WaitConditionAction.MIN_TIMEOUT_SECONDS..WaitConditionAction.MAX_TIMEOUT_SECONDS
        val timeout = seconds(a, "timeout_seconds", WaitConditionAction.DEFAULT_TIMEOUT_SECONDS)?.takeIf { it in timeouts }
            ?: return Built.Error("timeout_seconds должно быть целым числом ${timeouts.first}..${timeouts.last}")
        val onTimeout = keyword(a, "on_timeout", WaitConditionAction.ON_TIMEOUT_STOP)?.lowercase()
            ?.takeIf { it == WaitConditionAction.ON_TIMEOUT_STOP || it == WaitConditionAction.ON_TIMEOUT_CONTINUE }
            ?: return Built.Error("on_timeout должно быть stop или continue")
        val condition = when (val r = constraint(conditionArg)) {
            is Built.Error -> return r
            is Built.Value -> r.value
        }
        val spec = WaitConditionSpec(condition, timeout, onTimeout)
        return Built.Value(ActionDef(
            command = "", displayName = waitLabel(spec), kind = WaitConditionAction.KIND, payload = spec.toJson(),
        ))
    }

    /** One state, for «Только если» and for a wait alike. */
    private suspend fun constraint(c: JSONObject): Built<TriggerDef> {
        val kind = c.optString("kind")
        if (kind !in AUTOMATION_CONSTRAINT_KINDS) {
            return Built.Error(constraintErrorText(ConstraintValidationError.EventNotAllowed(kind)))
        }
        if (seconds(c, "hold_seconds", default = 0) != 0) return Built.Error("hold_seconds можно указать только для триггера")
        val built = if (kind == AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED) internetState(c) else buildTrigger(c)
        if (built !is Built.Value) return built
        RuleDraftValidator.validateConstraints(listOf(built.value))?.let { return Built.Error(constraintErrorText(it)) }
        // A Bluetooth one keeps the bare device name: the app words the state around it.
        return if (kind in BT_KINDS) built else Built.Value(built.value.copy(displayName = constraintLabel(built.value)))
    }

    private fun internetState(c: JSONObject): Built<TriggerDef> {
        val online = if (c.has("online") && !c.isNull("online")) {
            c.opt("online") as? Boolean
        } else {
            when (c.optString("value").trim()) {
                "1" -> true
                "0" -> false
                else -> null
            }
        }
        if (online == null) return Built.Error("для internet_connected укажи online: true или false")
        return Built.Value(TriggerDef(
            param = "", chineseName = "", operator = "==", value = if (online) "1" else "0",
            displayName = "", kind = AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
        ))
    }

    private fun constraintErrorText(err: ConstraintValidationError): String = when (err) {
        ConstraintValidationError.TooMany -> "ограничений может быть не больше ${RuleConstraints.MAX_CONSTRAINTS}"
        is ConstraintValidationError.EventNotAllowed ->
            "«${BtMacRedaction.redactAll(err.kind)}» не может быть ограничением; " +
                "допустимо: ${AUTOMATION_CONSTRAINT_KINDS.joinToString(", ")}"
        is ConstraintValidationError.ValueNotNumber -> "значение для «${err.param}» должно быть числом"
        ConstraintValidationError.BluetoothDeviceMissing -> "не выбрано Bluetooth-устройство"
        ConstraintValidationError.PlaceMissing -> "не выбрано место"
        ConstraintValidationError.ScheduleExactNotAllowed -> "в ограничении нужен интервал времени, а не точная минута"
    }

    /** The whole number at [key], [default] when it is left out, null for anything else. */
    private fun seconds(json: JSONObject, key: String, default: Int): Int? =
        if (!json.has(key) || json.isNull(key)) default else strictJsonInt(json, key)

    /** The word at [key], [default] when it is left out, null for anything that is not a string. */
    private fun keyword(json: JSONObject, key: String, default: String): String? =
        if (!json.has(key) || json.isNull(key)) default else (json.opt(key) as? String)?.trim()
}

/** A Bluetooth trigger or state on the device called device_name; no text here carries an address. */
internal fun bluetoothTrigger(kind: String, t: JSONObject, paired: List<PairedBluetoothDevice>): Built<TriggerDef> {
    val name = t.optString("device_name").trim()
    if (name.isEmpty()) return Built.Error("не указано Bluetooth-устройство (поле device_name)")
    val devices = paired.named()
    val matches = devices.filter { it.name.trim().equals(name, ignoreCase = true) }
    return when {
        devices.isEmpty() -> Built.Error("нет сопряжённых Bluetooth-устройств")
        matches.isEmpty() -> Built.Error(
            "Bluetooth-устройство с таким именем не найдено; сопряжены: ${devices.joinToString(", ") { it.name }}")
        matches.size > 1 -> Built.Error("несколько Bluetooth-устройств с именем «${matches.first().name}», переименуйте")
        else -> Built.Value(TriggerDef(
            param = AutomationEngine.TRIGGER_PARAM_BT_DEVICE, chineseName = "", operator = "==",
            value = matches.first().address, displayName = matches.first().name, kind = kind,
        ))
    }
}

/** Without the unnamed devices: those are listed under their address, which must not reach the LLM. */
private fun List<PairedBluetoothDevice>.named(): List<PairedBluetoothDevice> =
    filter { BtMacRedaction.redactAll(it.name) == it.name }

/** Adds what the builder guide says about «Только если», and the names of the paired devices. */
internal fun JSONObject.putConstraintGuide(paired: List<PairedBluetoothDevice>): JSONObject =
    put("constraint_kinds", JSONArray(AUTOMATION_CONSTRAINT_KINDS))
        .put("constraints_notes", "constraints: до ${RuleConstraints.MAX_CONSTRAINTS} состояний «только если», " +
            "поля как у триггера, без hold_seconds; constraint_logic: AND(по умолчанию)|OR; " +
            "internet_connected: online(true|false); place_enter: сейчас в месте; place_exit: сейчас вне места; " +
            "time_range: только интервал")
        .put("paired_bt_devices", JSONArray(paired.named().map { it.name }))

internal fun triggerErrorText(err: TriggerValidationError): String = when (err) {
    is TriggerValidationError.ValueNotNumber -> "значение для «${err.param}» должно быть числом"
    is TriggerValidationError.HoldInvalid -> "недопустимое время «держится» для «${err.param}»"
    TriggerValidationError.SteeringKeyUnassigned -> "не назначена клавиша руля"
    TriggerValidationError.BluetoothDeviceMissing -> "не выбрано Bluetooth-устройство"
    TriggerValidationError.OneShotInvalid,
    TriggerValidationError.OneShotWithOr,
    TriggerValidationError.OneShotWithEvent,
    TriggerValidationError.OneShotTwice -> "разовое правило по дате этим инструментом не создаётся"
    TriggerValidationError.PowerOffWithOr,
    TriggerValidationError.PowerOffWithEvent -> "правило «Машина выключается» этим инструментом не создаётся"
    TriggerValidationError.VoicePhraseEmpty -> "не указана голосовая фраза"
    is TriggerValidationError.VoicePhraseTaken -> "эта фраза уже используется автоматизацией «${err.rule}»"
}

/** One spoken line describing the rule that was just created, so the model can repeat it
 *  back instead of an unverifiable "готово". */
internal fun ruleSummary(name: String, trigger: TriggerDef, onlyIf: OnlyIfDraft, actions: List<ActionDef>): String {
    val constraints = onlyIf.constraints.joinToString(if (onlyIf.logic == "OR") " или " else " и ") { constraintLabel(it) }
    return "«$name»: если ${triggerLabel(trigger)}, " +
        (if (constraints.isEmpty()) "" else "только если $constraints, ") +
        "то " + actions.joinToString(", ") { actionLabel(it) }
}

internal fun triggerLabel(t: TriggerDef): String = when {
    t.kind == AutomationEngine.TRIGGER_KIND_BT_CONNECTED -> "Bluetooth: подключилось ${bluetoothName(t)}"
    t.kind == AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED -> "Bluetooth: отключилось ${bluetoothName(t)}"
    t.holdSeconds > 0 -> "${t.displayName} (держится ${t.holdSeconds} с)"
    else -> t.displayName
}

/** [c] worded as the state it wants. */
internal fun constraintLabel(c: TriggerDef): String = when (c.kind) {
    AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED ->
        if (RuleConstraints.wantsOnline(c)) "Есть интернет" else "Нет интернета"
    AutomationEngine.TRIGGER_KIND_BT_CONNECTED -> "Bluetooth: подключено ${bluetoothName(c)}"
    AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED -> "Bluetooth: не подключено ${bluetoothName(c)}"
    "place_enter" -> c.placeName?.let { "В месте «$it»" } ?: c.displayName
    "place_exit" -> c.placeName?.let { "Вне места «$it»" } ?: c.displayName
    "time_of_day" -> TIME_OF_DAY_RU[c.value.uppercase()] ?: c.displayName
    else -> c.displayName
}

internal fun actionLabel(a: ActionDef): String =
    if (a.kind != WaitConditionAction.KIND) a.displayName
    else WaitConditionSpec.fromJson(a.payload)?.let(::waitLabel) ?: "Ждать условие"

private fun waitLabel(spec: WaitConditionSpec): String {
    val then = if (spec.onTimeout == WaitConditionAction.ON_TIMEOUT_CONTINUE) "потом продолжить" else "иначе остановить"
    return "Ждать: ${constraintLabel(spec.condition)} (до ${spec.timeoutSeconds} с, $then)"
}

/** A device without a name is stored under its address. */
private fun bluetoothName(t: TriggerDef): String =
    if (t.displayName.isBlank() || BtMacRedaction.isMac(t.displayName)) "устройство без имени"
    else "«${BtMacRedaction.redactAll(t.displayName)}»"

internal const val WAIT_CONDITION_GUIDE = "${WaitConditionAction.KIND}: condition(объект как в constraints)+" +
    "timeout_seconds(${WaitConditionAction.MIN_TIMEOUT_SECONDS}..${WaitConditionAction.MAX_TIMEOUT_SECONDS}, " +
    "по умолчанию ${WaitConditionAction.DEFAULT_TIMEOUT_SECONDS})+" +
    "on_timeout(${WaitConditionAction.ON_TIMEOUT_STOP}|${WaitConditionAction.ON_TIMEOUT_CONTINUE})"

internal const val TRIGGER_V3_GUIDE = "bt_connected/bt_disconnected: device_name из paired_bt_devices; " +
    "hold_seconds(0..${HoldPresets.MAX_SECONDS}): только param, условие держится N секунд подряд"

private val BT_KINDS =
    setOf(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED)

private val TIME_OF_DAY_RU = mapOf("DAWN" to "Рассвет", "DAY" to "День", "DUSK" to "Закат", "NIGHT" to "Ночь")
