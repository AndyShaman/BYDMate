package com.bydmate.app.ui.automation

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.RuleConstraints
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent

/** Orange banner suggesting moving state triggers under AND into the «Только если» block. */
@Composable
internal fun SmartMoveConstraintBanner(onMove: () -> Unit, modifier: Modifier = Modifier) {
    val colors = BydTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.accentOrange.copy(alpha = 0.08f), FIELD_SHAPE)
            .border(1.dp, colors.accentOrange, FIELD_SHAPE)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Outlined.WarningAmber, null, tint = colors.accentOrange, modifier = Modifier.size(20.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    stringResource(R.string.auto_ui_smart_move_title),
                    fontSize = EDITOR_TEXT,
                    lineHeight = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                )
                Text(
                    stringResource(R.string.auto_ui_smart_move_hint),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = colors.textSecondary,
                )
            }
        }
        Button(
            onClick = onMove,
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = colors.accentBlueBg,
                contentColor = colors.accentBlue,
            ),
            border = BorderStroke(1.dp, colors.accentBlue),
            shape = FIELD_SHAPE,
            modifier = Modifier.heightIn(min = MIN_TOUCH),
        ) {
            Text(
                stringResource(R.string.auto_ui_smart_move_button),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/**
 * The «Только если» editor section. Empty state renders only a dashed blue button; populated state
 * shows the blue header, inline All/Any toggle (when 2+), state-only constraint rows with live badges,
 * and an add button up to [RuleConstraints.MAX_CONSTRAINTS].
 */
@Composable
internal fun ConstraintsSection(
    editing: EditingRule,
    places: List<PlaceEntity>,
    missing: List<Missing>,
    liveSnapshot: EditorLiveSnapshot,
    onUpdate: (EditingRule.() -> EditingRule) -> Unit,
    rowModifier: (Int) -> Modifier = { Modifier },
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth()) {
        if (editing.constraints.isEmpty()) {
            Box {
                DashedAddConstraintButton(onClick = { menuExpanded = true })
                AddConstraintMenu(
                    expanded = menuExpanded,
                    places = places,
                    onDismiss = { menuExpanded = false },
                    onAdd = { c ->
                        menuExpanded = false
                        onUpdate { copy(constraints = constraints + c, rawCorruptConstraints = null) }
                    },
                )
            }
        } else {
            ConstraintsHeader(
                showLogic = editing.constraints.size >= 2,
                logic = editing.constraintLogic,
                onLogicChange = { logic -> onUpdate { copy(constraintLogic = logic) } },
            )
            Spacer(Modifier.height(8.dp))

            editing.constraints.forEachIndexed { idx, constraint ->
                ConstraintRow(
                    index = idx,
                    constraint = constraint,
                    places = places,
                    missing = missing,
                    liveSnapshot = liveSnapshot,
                    showArrows = editing.constraints.size > 1,
                    onUpdate = { next ->
                        onUpdate {
                            copy(
                                constraints = constraints.toMutableList().apply { set(idx, next) },
                                rawCorruptConstraints = null,
                            )
                        }
                    },
                    onMoveUp = if (idx > 0) {
                        { onUpdate { copy(constraints = constraints.moveItem(idx, up = true)) } }
                    } else null,
                    onMoveDown = if (idx < editing.constraints.lastIndex) {
                        { onUpdate { copy(constraints = constraints.moveItem(idx, up = false)) } }
                    } else null,
                    onDelete = {
                        onUpdate {
                            copy(constraints = constraints.toMutableList().apply { removeAt(idx) })
                        }
                    },
                    modifier = rowModifier(idx),
                )
                Spacer(Modifier.height(8.dp))
            }

            if (editing.constraints.size < RuleConstraints.MAX_CONSTRAINTS) {
                Box {
                    OutlinedAddConstraintButton(onClick = { menuExpanded = true })
                    AddConstraintMenu(
                        expanded = menuExpanded,
                        places = places,
                        onDismiss = { menuExpanded = false },
                        onAdd = { c ->
                            menuExpanded = false
                            onUpdate { copy(constraints = constraints + c, rawCorruptConstraints = null) }
                        },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConstraintsHeader(
    showLogic: Boolean,
    logic: String,
    onLogicChange: (String) -> Unit,
) {
    val colors = BydTheme.colors
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.auto_ui_section_only_if),
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            color = colors.accentBlue,
            letterSpacing = 1.2.sp,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
        if (showLogic) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.align(Alignment.CenterVertically),
            ) {
                BlueChoiceChip(
                    label = stringResource(R.string.auto_ui_constraint_logic_all),
                    selected = logic != "OR",
                    onClick = { onLogicChange("AND") },
                )
                BlueChoiceChip(
                    label = stringResource(R.string.auto_ui_constraint_logic_any),
                    selected = logic == "OR",
                    onClick = { onLogicChange("OR") },
                )
            }
        }
    }
}

@Composable
private fun DashedAddConstraintButton(onClick: () -> Unit) {
    val colors = BydTheme.colors
    val dashColor = colors.accentBlue
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MIN_TOUCH)
            .clip(FIELD_SHAPE)
            .background(colors.accentBlueBg)
            .drawBehind {
                val strokeWidth = 1.5.dp.toPx()
                val radius = 8.dp.toPx()
                drawRoundRect(
                    color = dashColor,
                    cornerRadius = CornerRadius(radius, radius),
                    style = Stroke(
                        width = strokeWidth,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f),
                    ),
                )
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Add, null, tint = colors.accentBlue, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(R.string.auto_ui_add_only_if),
            fontSize = EDITOR_TEXT,
            fontWeight = FontWeight.Medium,
            color = colors.accentBlue,
        )
    }
}

@Composable
private fun OutlinedAddConstraintButton(onClick: () -> Unit) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MIN_TOUCH)
            .clip(FIELD_SHAPE)
            .background(colors.accentBlueBg)
            .border(1.dp, colors.accentBlue, FIELD_SHAPE)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Add, null, tint = colors.accentBlue, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(R.string.auto_ui_add_constraint),
            fontSize = EDITOR_TEXT,
            fontWeight = FontWeight.Medium,
            color = colors.accentBlue,
        )
    }
}

/** State-only picker dropdown containing strictly the 7 supported constraint types. */
@Composable
private fun AddConstraintMenu(
    expanded: Boolean,
    places: List<PlaceEntity>,
    onDismiss: () -> Unit,
    onAdd: (TriggerDef) -> Unit,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurfaceElevated,
    ) {
        ScaledDialogContent {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.auto_ui_constraint_type_param), fontSize = EDITOR_TEXT) },
                onClick = { onAdd(newParamTrigger()) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.auto_ui_constraint_type_internet), fontSize = EDITOR_TEXT) },
                onClick = { onAdd(newInternetConstraint(context)) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.auto_ui_constraint_type_bt_connected), fontSize = EDITOR_TEXT) },
                onClick = { onAdd(newBluetoothTrigger(AutomationEngine.TRIGGER_KIND_BT_CONNECTED)) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.auto_ui_constraint_type_bt_disconnected), fontSize = EDITOR_TEXT) },
                onClick = { onAdd(newBluetoothTrigger(AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED)) },
            )
            val firstPlace = places.firstOrNull()
            DropdownMenuItem(
                text = {
                    if (firstPlace != null) {
                        Text(stringResource(R.string.auto_ui_constraint_type_place), fontSize = EDITOR_TEXT)
                    } else {
                        Column {
                            Text(
                                stringResource(R.string.auto_ui_constraint_type_place),
                                fontSize = EDITOR_TEXT,
                                color = colors.textSecondary,
                            )
                            Text(
                                stringResource(R.string.automation_trigger_type_place_empty_hint),
                                fontSize = 14.sp,
                                color = colors.textSecondary,
                            )
                        }
                    }
                },
                onClick = { if (firstPlace != null) onAdd(newPlaceTrigger(firstPlace, context)) },
                enabled = firstPlace != null,
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.automation_trigger_type_time_of_day), fontSize = EDITOR_TEXT) },
                onClick = { onAdd(newTimeOfDayTrigger(context)) },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.auto_ui_constraint_type_time_range), fontSize = EDITOR_TEXT) },
                onClick = { onAdd(newScheduleTrigger()) },
            )
        }
    }
}
