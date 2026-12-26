package com.bydmate.app.data.automation

import com.bydmate.app.R
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.util.AppStrings

/**
 * [constraint] worded as the state it wants («интернета нет», «В месте «Дача»»), for the reason a
 * rule was refused. The text reaches the journal, the dump and the assistant, so it never carries
 * a Bluetooth address.
 */
internal fun constraintStateText(constraint: TriggerDef, strings: AppStrings): String {
    val text = when (constraint.kind) {
        AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED -> strings.get(
            if (RuleConstraints.wantsOnline(constraint)) R.string.auto_ui_phrase_internet_online
            else R.string.auto_ui_phrase_internet_offline,
        )
        "place_enter", "place_exit" -> placeStateText(constraint, strings)
        AutomationEngine.TRIGGER_KIND_BT_CONNECTED -> bluetoothStateText(
            constraint, strings, R.string.auto_ui_phrase_bt_is_connected, R.string.auto_ui_constraint_type_bt_connected,
        )
        AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED -> bluetoothStateText(
            constraint, strings, R.string.auto_ui_phrase_bt_is_disconnected, R.string.auto_ui_constraint_type_bt_disconnected,
        )
        else -> storedName(constraint)
    }
    return BtMacRedaction.redactAll(text)
}

private fun storedName(constraint: TriggerDef): String = constraint.displayName.ifBlank { constraint.param }

private fun placeStateText(constraint: TriggerDef, strings: AppStrings): String {
    val name = constraint.placeName
    if (name.isNullOrBlank()) return storedName(constraint)
    val inside = constraint.kind == "place_enter"
    val prefix = strings.get(if (inside) R.string.auto_ui_constraint_place_in else R.string.auto_ui_constraint_place_out)
    return "$prefix «$name»"
}

/** A device without a name is stored under its address: then only the state is named. */
private fun bluetoothStateText(constraint: TriggerDef, strings: AppStrings, named: Int, unnamed: Int): String {
    val name = constraint.displayName
    return if (name.isBlank() || BtMacRedaction.isMac(name)) strings.get(unnamed) else strings.get(named, name)
}
