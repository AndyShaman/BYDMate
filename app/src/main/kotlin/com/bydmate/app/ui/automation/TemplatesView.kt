@file:Suppress("TooManyFunctions") // one screen: gallery, card, Warm start dialog and its small controls
package com.bydmate.app.ui.automation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AcUnit
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Eco
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material.icons.outlined.WbTwilight
import androidx.compose.material.icons.outlined.Window
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bydmate.app.R
import com.bydmate.app.data.local.entity.RuleEntity
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.NavyDeep
import com.bydmate.app.ui.theme.RedesignPx
import com.bydmate.app.ui.theme.TabularNumbers
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.ui.theme.mockPx
import com.bydmate.app.ui.theme.mockSp

// Mockup colors with no token in Color.kt (Automate.dc.html, TemplateAdd.dc.html).
private val SelectedSegment = Color(0xFF3A3E44)
private val AddButtonSurface = Color(0xFF2A3531)
private val StepperSurface = Color(0xFF34373D)
private val SwitchOffTrack = Color(0xFF4A4E55)
private val DividerColor = Color(0xFF34373D)

private const val CARD_MIN_WIDTH_PX = 360
private const val CARD_ICON_PX = 40
private const val DIALOG_WIDTH_PX = 960
private const val CARD_BODY_LINE = 1.4f
private const val CABIN_MIN_C = 0
private const val CABIN_MAX_C = 30
private const val SEAT_MAX_LEVEL = 5

/** The "Your rules (n) · Templates" switch in the Automate header. */
@Composable
internal fun AutomateViewSwitch(ruleCount: Int, showTemplates: Boolean, onSelect: (templates: Boolean) -> Unit) {
    Row(
        Modifier
            .clip(RoundedCornerShape(mockPx(20)))
            .background(CardSurface)
            .padding(mockPx(RedesignPx.GRID)),
        horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GRID)),
    ) {
        SwitchSegment(stringResource(R.string.auto_tpl_view_rules, ruleCount), !showTemplates) { onSelect(false) }
        SwitchSegment(stringResource(R.string.auto_tpl_view_templates), showTemplates) { onSelect(true) }
    }
}

@Composable
private fun SwitchSegment(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(mockPx(56))
            .clip(RoundedCornerShape(mockPx(16)))
            .background(if (selected) SelectedSegment else Color.Transparent)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = mockPx(24)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = mockSp(RedesignPx.BODY),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) TextPrimary else TextSecondary,
        )
    }
}

/** The template gallery. Stateless apart from the open Warm start dialog. */
@Composable
internal fun TemplatesView(
    rules: List<RuleEntity>,
    cards: List<TemplateCard>,
    onAdd: (TemplateCard) -> Unit,
    onTurnOn: (Long) -> Unit,
    onAddWarmStart: (cabinBelowC: Int, driverSeatLevel: Int, passengerSeat: Boolean, wheelHeat: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var warmStartOpen by rememberSaveable { mutableStateOf(false) }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(mockPx(CARD_MIN_WIDTH_PX)),
        horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
        verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
        modifier = modifier.fillMaxSize(),
    ) {
        items(cards, key = { it.key }) { card ->
            TemplateCardView(
                card = card,
                status = templateStatus(card, rules),
                onAdd = { if (card.key == "warm_start") warmStartOpen = true else onAdd(card) },
                onTurnOn = onTurnOn,
            )
        }
    }
    if (warmStartOpen) {
        WarmStartDialog(
            onDismiss = { warmStartOpen = false },
            onConfirm = { cabin, level, passenger, wheel ->
                warmStartOpen = false
                onAddWarmStart(cabin, level, passenger, wheel)
            },
        )
    }
}

@Composable
private fun TemplateCardView(
    card: TemplateCard,
    status: TemplateStatus,
    onAdd: () -> Unit,
    onTurnOn: (Long) -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(mockPx(RedesignPx.CARD_RADIUS)))
            .background(CardSurface)
            .padding(mockPx(RedesignPx.CARD_PADDING)),
        verticalArrangement = Arrangement.spacedBy(mockPx(16)),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Icon(cardIcon(card.key), null, tint = TextSecondary, modifier = Modifier.size(mockPx(CARD_ICON_PX)))
            if (card.key == "warm_start" && status == TemplateStatus.NotAdded) {
                Text(
                    stringResource(R.string.auto_tpl_new_badge),
                    fontSize = mockSp(RedesignPx.TEXT_MIN),
                    fontWeight = FontWeight.SemiBold,
                    color = NavyDeep,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(AccentGreen)
                        .padding(horizontal = mockPx(12), vertical = mockPx(RedesignPx.GRID)),
                )
            }
        }
        Text(card.rule.name, fontSize = mockSp(28), lineHeight = mockSp(34), fontWeight = FontWeight.SemiBold, color = TextPrimary)
        Text(
            stringResource(card.descriptionRes),
            fontSize = mockSp(RedesignPx.BODY),
            lineHeight = mockSp((RedesignPx.BODY * CARD_BODY_LINE).toInt()),
            color = TextSecondary,
        )
        when (status) {
            TemplateStatus.NotAdded -> CardAction(
                stringResource(R.string.auto_tpl_add), stringResource(R.string.auto_tpl_add_card, card.rule.name), onAdd,
            )
            is TemplateStatus.InRulesDisabled -> CardAction(
                stringResource(R.string.auto_tpl_turn_on), stringResource(R.string.auto_tpl_turn_on_card, card.rule.name),
            ) { onTurnOn(status.ruleId) }
            TemplateStatus.InRulesEnabled -> Row(
                Modifier.height(mockPx(56)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(mockPx(8)),
            ) {
                Icon(Icons.Outlined.Check, null, tint = TextSecondary, modifier = Modifier.size(mockPx(RedesignPx.BODY)))
                Text(stringResource(R.string.auto_tpl_in_rules), fontSize = mockSp(RedesignPx.BODY), color = TextSecondary)
            }
        }
    }
}

@Composable
private fun CardAction(label: String, description: String, onClick: () -> Unit) {
    Box(
        Modifier
            .heightIn(min = mockPx(56))
            .clip(RoundedCornerShape(mockPx(16)))
            .background(AddButtonSurface)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = mockPx(24)),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = mockSp(RedesignPx.BODY), fontWeight = FontWeight.SemiBold, color = AccentGreen)
    }
}

private fun cardIcon(key: String): ImageVector = when (key) {
    "warm_start" -> Icons.Outlined.Thermostat
    "close_windows_highway" -> Icons.Outlined.Window
    "winter_start" -> Icons.Outlined.AcUnit
    "eco_low_soc" -> Icons.Outlined.Eco
    "summer_cooling" -> Icons.Outlined.WbSunny
    "sunshade_driving" -> Icons.Outlined.WbTwilight
    "climate_charging" -> Icons.Outlined.BatteryChargingFull
    "tg_where_car" -> Icons.Outlined.Place
    else -> Icons.AutoMirrored.Outlined.Send
}

/** Warm start: the values the driver may change before the rule is added. */
@Composable
internal fun WarmStartDialog(
    onDismiss: () -> Unit,
    onConfirm: (cabinBelowC: Int, driverSeatLevel: Int, passengerSeat: Boolean, wheelHeat: Boolean) -> Unit,
) {
    var cabin by rememberSaveable { mutableIntStateOf(6) }
    var level by rememberSaveable { mutableIntStateOf(3) }
    var passenger by rememberSaveable { mutableStateOf(false) }
    var wheel by rememberSaveable { mutableStateOf(true) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .width(mockPx(DIALOG_WIDTH_PX))
                .clip(RoundedCornerShape(mockPx(RedesignPx.CARD_RADIUS)))
                .background(CardSurface)
                .verticalScroll(rememberScrollState())
                .padding(mockPx(40)),
            verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(mockPx(8))) {
                Text(stringResource(R.string.auto_tpl_warm_title), fontSize = mockSp(36), lineHeight = mockSp(43), fontWeight = FontWeight.SemiBold, color = TextPrimary)
                Text(stringResource(R.string.auto_tpl_warm_intro), fontSize = mockSp(RedesignPx.BODY), lineHeight = mockSp(32), color = TextSecondary)
            }
            DialogGroup(stringResource(R.string.auto_tpl_warm_when)) {
                DialogRow {
                    Text(stringResource(R.string.auto_tpl_warm_car_starts), fontSize = mockSp(RedesignPx.LABEL), color = TextPrimary, modifier = Modifier.weight(1f).heightIn(min = mockPx(56)))
                }
                DialogRow {
                    RowLabel(stringResource(R.string.auto_tpl_warm_cabin_below))
                    Stepper(
                        value = stringResource(R.string.auto_tpl_warm_cabin_value, cabin),
                        lowerLabel = stringResource(R.string.auto_tpl_warm_cabin_lower),
                        raiseLabel = stringResource(R.string.auto_tpl_warm_cabin_raise),
                        onLower = { if (cabin > CABIN_MIN_C) cabin-- },
                        onRaise = { if (cabin < CABIN_MAX_C) cabin++ },
                    )
                }
            }
            DialogGroup(stringResource(R.string.auto_tpl_warm_do)) {
                DialogRow {
                    RowLabel(stringResource(R.string.auto_tpl_warm_driver_seat))
                    Stepper(
                        value = if (level == 0) stringResource(R.string.auto_tpl_warm_driver_off)
                        else stringResource(R.string.auto_tpl_warm_driver_level, level),
                        lowerLabel = stringResource(R.string.auto_tpl_warm_driver_lower),
                        raiseLabel = stringResource(R.string.auto_tpl_warm_driver_raise),
                        onLower = { if (level > 0) level-- },
                        onRaise = { if (level < SEAT_MAX_LEVEL) level++ },
                    )
                }
                SwitchRow(stringResource(R.string.auto_tpl_warm_passenger_seat), passenger) { passenger = it }
                SwitchRow(stringResource(R.string.auto_tpl_warm_wheel), wheel) { wheel = it }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(mockPx(12), Alignment.End)) {
                DialogButton(stringResource(R.string.auto_tpl_warm_cancel), filled = false, onClick = onDismiss)
                DialogButton(stringResource(R.string.auto_tpl_warm_confirm), filled = true) { onConfirm(cabin, level, passenger, wheel) }
            }
        }
    }
}

@Composable
private fun DialogGroup(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(mockPx(8))) {
        Text(title, fontSize = mockSp(RedesignPx.LABEL), lineHeight = mockSp(34), fontWeight = FontWeight.SemiBold, color = TextSecondary)
        content()
    }
}

@Composable
private fun DialogRow(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Column {
        Row(
            Modifier.fillMaxWidth().padding(vertical = mockPx(8)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
            content = content,
        )
        Box(Modifier.fillMaxWidth().height(mockPx(1)).background(DividerColor))
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.RowLabel(text: String) {
    Text(text, fontSize = mockSp(RedesignPx.LABEL), color = TextPrimary, modifier = Modifier.weight(1f))
}

@Composable
private fun Stepper(value: String, lowerLabel: String, raiseLabel: String, onLower: () -> Unit, onRaise: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(mockPx(8))) {
        StepButton("−", lowerLabel, onLower)
        Text(
            value,
            style = TabularNumbers.copy(fontSize = mockSp(RedesignPx.TITLE), fontWeight = FontWeight.SemiBold, color = TextPrimary, textAlign = TextAlign.Center),
            modifier = Modifier.width(mockPx(112)),
        )
        StepButton("+", raiseLabel, onRaise)
    }
}

@Composable
private fun StepButton(glyph: String, description: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(mockPx(56))
            .clip(RoundedCornerShape(mockPx(16)))
            .background(StepperSurface)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(glyph, fontSize = mockSp(32), color = TextPrimary)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Column(Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onChange)) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = mockPx(8)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
        ) {
            RowLabel(label)
            Box(
                Modifier
                    .padding(vertical = mockPx(8))
                    .size(mockPx(72), mockPx(40))
                    .clip(RoundedCornerShape(mockPx(20)))
                    .background(if (checked) AccentGreen else SwitchOffTrack),
                contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Box(Modifier.padding(mockPx(RedesignPx.GRID)).size(mockPx(32)).clip(CircleShape).background(TextPrimary))
            }
        }
        Box(Modifier.fillMaxWidth().height(mockPx(1)).background(DividerColor))
    }
}

@Composable
private fun DialogButton(label: String, filled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(mockPx(64))
            .clip(RoundedCornerShape(mockPx(16)))
            .background(if (filled) AccentGreen else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = mockPx(28)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            fontSize = mockSp(RedesignPx.BODY),
            fontWeight = if (filled) FontWeight.SemiBold else FontWeight.Medium,
            color = if (filled) NavyDeep else TextPrimary,
        )
    }
}
