package com.bydmate.app.ui.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.ScheduleSpec
import com.bydmate.app.data.automation.minuteToHHmm
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.ui.theme.BydTheme

private fun constraintIcon(kind: String): ImageVector = when (kind) {
    AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED -> Icons.Outlined.Wifi
    else -> triggerIcon(kind)
}

@Composable
internal fun constraintTitle(kind: String): String = stringResource(
    when (kind) {
        AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED -> R.string.auto_ui_constraint_type_internet
        AutomationEngine.TRIGGER_KIND_BT_CONNECTED -> R.string.auto_ui_constraint_type_bt_connected
        AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED -> R.string.auto_ui_constraint_type_bt_disconnected
        "place_enter", "place_exit" -> R.string.auto_ui_constraint_type_place
        "time_of_day" -> R.string.automation_trigger_type_time_of_day
        "time_range" -> R.string.auto_ui_constraint_type_time_range
        else -> R.string.auto_ui_constraint_type_param
    },
)

/** One state constraint row with blue accent, state-specific controls and a live condition badge. */
@Composable
internal fun ConstraintRow(
    index: Int,
    constraint: TriggerDef,
    places: List<PlaceEntity>,
    missing: List<Missing>,
    liveSnapshot: EditorLiveSnapshot,
    showArrows: Boolean,
    onUpdate: (TriggerDef) -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    val n = index + 1
    val hasExactError = Missing.ExactSchedule(n) in missing
    val liveEval = remember(constraint, liveSnapshot, context) {
        evaluateLiveCondition(constraint, liveSnapshot, context)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.cardSurface, FIELD_SHAPE)
            .border(
                width = if (hasExactError) 1.5.dp else 1.dp,
                color = if (hasExactError) colors.accentOrange else colors.accentBlue.copy(alpha = 0.55f),
                shape = FIELD_SHAPE,
            )
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "$n",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = colors.accentBlue,
                modifier = Modifier.width(24.dp),
            )
            Box(Modifier.weight(1f)) {
                if (constraint.kind == "param") {
                    StateParamDropdown(constraint, highlight = Missing.Param(n, isConstraint = true) in missing, onUpdate = onUpdate)
                } else {
                    Row(Modifier.heightIn(min = MIN_TOUCH), verticalAlignment = Alignment.CenterVertically) {
                        Icon(constraintIcon(constraint.kind), null, tint = colors.accentBlue, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(constraintTitle(constraint.kind), fontSize = EDITOR_TEXT, color = colors.textPrimary)
                    }
                }
            }
            RowButtons(showArrows, onMoveUp, onMoveDown, onDelete)
        }

        Column(
            modifier = Modifier.padding(start = 24.dp, end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StateConditionControls(
                n, constraint, places, missing,
                exactError = if (hasExactError) stringResource(R.string.auto_ui_miss_constraint_exact_schedule, n) else null,
                onUpdate = onUpdate,
            )
            LiveConditionBadge(eval = liveEval)
        }
    }
}

/** The parameter of a «param» state: the same catalog as in «Когда». */
@Composable
internal fun StateParamDropdown(condition: TriggerDef, highlight: Boolean, onUpdate: (TriggerDef) -> Unit) {
    val context = LocalContext.current
    CatalogDropdown(
        selected = TRIGGER_PARAMS.find { it.param == condition.param }?.localizedName(context) ?: "",
        placeholder = stringResource(R.string.auto_ui_pick_param),
        highlight = highlight,
        items = TRIGGER_PARAMS.map { it.localizedName(context) },
        categories = TRIGGER_PARAMS.map { it.localizedCategory(context) },
        modifier = Modifier.fillMaxWidth(),
        onSelect = { idx -> onUpdate(withParam(condition, TRIGGER_PARAMS[idx], context)) },
    )
}

/**
 * The controls of one state, shared by «Только если» and «Ждать условие». [missing] names what the
 * state numbered [number] still needs; [exactError] is the line under a schedule of one exact minute.
 */
@Composable
internal fun StateConditionControls(
    number: Int,
    condition: TriggerDef,
    places: List<PlaceEntity>,
    missing: List<Missing>,
    exactError: String?,
    onUpdate: (TriggerDef) -> Unit,
) {
    when (condition.kind) {
        AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED ->
            InternetConstraintControls(condition, onUpdate)
        AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
        AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED ->
            BluetoothConstraintControls(
                constraint = condition,
                highlight = Missing.BluetoothDevice(number, isConstraint = true) in missing,
                onUpdate = onUpdate,
            )
        "place_enter", "place_exit" ->
            PlaceConstraintControls(
                constraint = condition,
                places = places,
                highlight = Missing.Place(number, isConstraint = true) in missing,
                onUpdate = onUpdate,
            )
        "time_of_day" ->
            TimeOfDayTriggerControls(condition, onUpdate)
        "time_range" ->
            ScheduleConstraintControls(condition, exactError = exactError, onUpdate = onUpdate)
        else -> TRIGGER_PARAMS.find { it.param == condition.param }?.let { option ->
            ParamTriggerControls(
                trigger = condition,
                option = option,
                valueMissing = Missing.Value(number, isConstraint = true) in missing,
                numberMissing = Missing.Number(number, isConstraint = true) in missing,
                onUpdate = onUpdate,
            )
        }
    }
}

/** Blue-accent selectable chip for constraint state toggles (40dp visible, 48dp touch). */
@Composable
internal fun BlueChoiceChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = BydTheme.colors
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = FIELD_HEIGHT)
            .clip(FIELD_SHAPE)
            .background(if (selected) colors.accentBlue else colors.cardSurface)
            .border(if (selected) 0.dp else 1.dp, colors.cardBorder, FIELD_SHAPE)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = EDITOR_TEXT,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) colors.onAccent else colors.textSecondary,
        )
    }
}

@Composable
private fun InternetConstraintControls(constraint: TriggerDef, onUpdate: (TriggerDef) -> Unit) {
    val wantOnline = (constraint.value != "0") xor (constraint.operator == "!=")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BlueChoiceChip(stringResource(R.string.auto_ui_internet_yes), wantOnline) {
            onUpdate(constraint.copy(operator = "==", value = "1"))
        }
        BlueChoiceChip(stringResource(R.string.auto_ui_internet_no), !wantOnline) {
            onUpdate(constraint.copy(operator = "==", value = "0"))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BluetoothConstraintControls(
    constraint: TriggerDef,
    highlight: Boolean,
    onUpdate: (TriggerDef) -> Unit,
) {
    val wantConnected = constraint.kind == AutomationEngine.TRIGGER_KIND_BT_CONNECTED
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BlueChoiceChip(stringResource(R.string.auto_ui_constraint_bt_connected), wantConnected) {
            onUpdate(constraint.copy(kind = AutomationEngine.TRIGGER_KIND_BT_CONNECTED))
        }
        BlueChoiceChip(stringResource(R.string.auto_ui_constraint_bt_disconnected), !wantConnected) {
            onUpdate(constraint.copy(kind = AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED))
        }
    }
    BluetoothTriggerControls(trigger = constraint, highlight = highlight, onUpdate = onUpdate)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaceConstraintControls(
    constraint: TriggerDef,
    places: List<PlaceEntity>,
    highlight: Boolean,
    onUpdate: (TriggerDef) -> Unit,
) {
    val colors = BydTheme.colors
    val notPicked = constraint.placeId == null
    val problem = when {
        notPicked && places.isEmpty() -> R.string.automation_trigger_type_place_empty_hint
        !notPicked && places.none { it.id == constraint.placeId } -> R.string.automation_trigger_place_deleted
        else -> null
    }
    val inLabel = stringResource(R.string.auto_ui_constraint_place_in)
    val outLabel = stringResource(R.string.auto_ui_constraint_place_out)

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BlueChoiceChip(inLabel, constraint.kind == "place_enter") {
            onUpdate(constraint.copy(kind = "place_enter", displayName = "$inLabel «${constraint.placeName ?: "?"}»"))
        }
        BlueChoiceChip(outLabel, constraint.kind == "place_exit") {
            onUpdate(constraint.copy(kind = "place_exit", displayName = "$outLabel «${constraint.placeName ?: "?"}»"))
        }
        if (problem != null) {
            Box(Modifier.heightIn(min = MIN_TOUCH), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(problem),
                    fontSize = EDITOR_TEXT,
                    color = colors.socRed,
                    modifier = Modifier
                        .background(colors.socRedBg, FIELD_SHAPE)
                        .border(1.dp, colors.socRedBorder, FIELD_SHAPE)
                        .padding(12.dp, 8.dp),
                )
            }
        } else {
            DropdownField(
                text = if (notPicked) {
                    stringResource(R.string.auto_ui_pick_place)
                } else {
                    constraint.placeName ?: stringResource(R.string.automation_trigger_place_deleted_placeholder)
                },
                highlight = highlight,
                items = places.map { it.name },
                onSelect = { i ->
                    val place = places[i]
                    val prefix = if (constraint.kind == "place_enter") inLabel else outLabel
                    onUpdate(constraint.copy(placeId = place.id, placeName = place.name, displayName = "$prefix «${place.name}»"))
                },
            )
        }
    }
}

/** Range-only schedule controls for constraints (no exact-minute mode). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleConstraintControls(
    constraint: TriggerDef,
    exactError: String?,
    onUpdate: (TriggerDef) -> Unit,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    val spec = remember(constraint.value) {
        ScheduleSpec.fromJson(constraint.value) ?: ScheduleSpec(8 * 60, 10 * 60, emptySet())
    }
    var pickingSlot by remember { mutableStateOf<String?>(null) }

    fun push(newSpec: ScheduleSpec) {
        onUpdate(constraint.copy(value = newSpec.toJson(), displayName = scheduleDisplayName(context, newSpec)))
    }

    val dayLabels = DAY_NAMES.mapIndexed { i, name -> i + 1 to stringResource(name) }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.heightIn(min = MIN_TOUCH), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.automation_schedule_from), fontSize = EDITOR_TEXT, color = colors.textSecondary)
                Spacer(Modifier.width(8.dp))
                TimeChip(minuteToHHmm(spec.fromMinute)) { pickingSlot = "from" }
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.automation_schedule_to), fontSize = EDITOR_TEXT, color = colors.textSecondary)
                Spacer(Modifier.width(8.dp))
                TimeChip(minuteToHHmm(spec.toMinute)) { pickingSlot = "to" }
            }
        }
        if (exactError != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.WarningAmber, null, tint = colors.accentOrange, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    exactError,
                    fontSize = 14.sp,
                    color = colors.accentOrange,
                )
            }
        }
        Text(stringResource(R.string.automation_schedule_days_label), fontSize = 14.sp, color = colors.textSecondary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            dayLabels.forEach { (d, label) ->
                DayChip(
                    label = label,
                    selected = d in spec.days,
                    onClick = {
                        val newDays = if (d in spec.days) spec.days - d else spec.days + d
                        push(spec.copy(days = newDays))
                    },
                )
            }
        }
    }

    pickingSlot?.let { slot ->
        val currentMinute = if (slot == "to") spec.toMinute else spec.fromMinute
        AutomationTimePickerDialog(
            initialHour = currentMinute / 60,
            initialMinute = currentMinute % 60,
            onConfirm = { h, m ->
                val minutes = h * 60 + m
                when (slot) {
                    "from" -> push(spec.copy(fromMinute = minutes))
                    "to" -> push(spec.copy(toMinute = minutes))
                }
                pickingSlot = null
            },
            onDismiss = { pickingSlot = null },
        )
    }
}
