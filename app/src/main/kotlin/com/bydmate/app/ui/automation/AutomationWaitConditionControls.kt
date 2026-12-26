package com.bydmate.app.ui.automation

import android.content.Context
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.automation.AutomationEngine
import com.bydmate.app.data.automation.HoldPresets
import com.bydmate.app.data.automation.WaitConditionAction
import com.bydmate.app.data.automation.WaitConditionSpec
import com.bydmate.app.data.local.entity.ActionDef
import com.bydmate.app.data.local.entity.PlaceEntity
import com.bydmate.app.data.local.entity.TriggerDef
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.appLocalizedContext

// --- «Ждать условие» and «держится N с» (#551) ---

/** A new wait: for the internet, 30 s, then the rule stops. */
internal fun newWaitConditionAction(context: Context): ActionDef = withCatalogName(
    ActionDef(
        command = "",
        displayName = "",
        kind = WaitConditionAction.KIND,
        payload = WaitConditionSpec(newInternetConstraint(context)).toJson(),
    ),
    context,
)

/** The states a wait can be set to, in the order of «Только если»; a place only when there is one. */
private fun waitConditionKinds(places: List<PlaceEntity>): List<String> = listOfNotNull(
    AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED,
    "param",
    AutomationEngine.TRIGGER_KIND_BT_CONNECTED,
    AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED,
    "place_enter".takeIf { places.isNotEmpty() },
    "time_of_day",
    "time_range",
)

private val BT_KINDS = setOf(AutomationEngine.TRIGGER_KIND_BT_CONNECTED, AutomationEngine.TRIGGER_KIND_BT_DISCONNECTED)

/** [current] switched to [kind]: a fresh state, except that a Bluetooth one keeps its device. */
private fun withStateKind(current: TriggerDef, kind: String, places: List<PlaceEntity>, context: Context): TriggerDef = when {
    current.kind == kind || (kind == "place_enter" && current.kind == "place_exit") -> current
    kind in BT_KINDS -> if (current.kind in BT_KINDS) current.copy(kind = kind) else newBluetoothTrigger(kind)
    kind == AutomationEngine.TRIGGER_KIND_INTERNET_CONNECTED -> newInternetConstraint(context)
    kind == "place_enter" -> newPlaceTrigger(places.first(), context)
    kind == "time_of_day" -> newTimeOfDayTrigger(context)
    kind == "time_range" -> newScheduleTrigger()
    else -> newParamTrigger()
}

/** The line under a schedule of one exact minute, which a wait cannot take; null for every other state. */
internal fun waitExactScheduleErrorRes(condition: TriggerDef): Int? =
    if (Missing.ExactSchedule(1) in missingInState(condition)) R.string.auto_ui_wait_exact_schedule else null

/** «Ждать условие»: the state, «до N с, иначе Остановить / Продолжить», and whether it holds right now. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WaitConditionActionControls(
    action: ActionDef,
    places: List<PlaceEntity>,
    liveSnapshot: EditorLiveSnapshot,
    onUpdate: (ActionDef) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    // Read as typed: a time still out of range must not drop the state picked above it.
    val spec = remember(action.payload, context) {
        WaitConditionSpec.parseRaw(action.payload) ?: WaitConditionSpec(newInternetConstraint(context))
    }
    val missing = remember(spec) { missingInState(spec.condition) }
    val eval = remember(spec, liveSnapshot, context) { evaluateLiveCondition(spec.condition, liveSnapshot, context) }
    fun push(next: WaitConditionSpec) = onUpdate(action.copy(payload = next.toJson()))
    val pushCondition: (TriggerDef) -> Unit = { push(spec.copy(condition = it)) }

    Column(modifier = modifier.padding(bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.heightIn(min = MIN_TOUCH), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.HourglassEmpty, null, tint = colors.accentTeal, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.auto_ui_action_wait_condition), fontSize = EDITOR_TEXT, color = colors.textPrimary)
        }
        val kinds = waitConditionKinds(places)
        DropdownField(
            text = constraintTitle(spec.condition.kind),
            fillWidth = true,
            items = kinds.map { constraintTitle(it) },
            onSelect = { i -> pushCondition(withStateKind(spec.condition, kinds[i], places, context)) },
            modifier = Modifier.fillMaxWidth(),
        )
        if (spec.condition.kind == "param") {
            StateParamDropdown(spec.condition, highlight = Missing.Param(1, isConstraint = true) in missing, onUpdate = pushCondition)
        }
        val exactError = waitExactScheduleErrorRes(spec.condition)?.let { stringResource(it) }
        StateConditionControls(1, spec.condition, places, missing, exactError = exactError, onUpdate = pushCondition)
        WaitLimitControls(spec, ::push)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                stringResource(R.string.auto_ui_wait_hint),
                fontSize = 14.sp, lineHeight = 18.sp, color = colors.textSecondary,
                modifier = Modifier.align(Alignment.CenterVertically),
            )
            LiveConditionBadge(eval, Modifier.align(Alignment.CenterVertically))
        }
    }
}

/** «до 30 с, иначе Остановить / Продолжить». */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WaitLimitControls(spec: WaitConditionSpec, onUpdate: (WaitConditionSpec) -> Unit) {
    val colors = BydTheme.colors
    // The field owns its text, an empty one is kept as 0; a value set from outside (a row moved
    // into this unkeyed slot) replaces it.
    var typed by remember { mutableStateOf(spec.timeoutSeconds.toString()) }
    val shown = if ((typed.toIntOrNull() ?: 0) == spec.timeoutSeconds) typed else spec.timeoutSeconds.toString()
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val centered = Modifier.align(Alignment.CenterVertically)
        Text(stringResource(R.string.auto_ui_wait_up_to), fontSize = EDITOR_TEXT, color = colors.textSecondary, modifier = centered)
        EditorField(
            value = shown,
            onValueChange = { v ->
                typed = v.filter { it.isDigit() }.take(MAX_TIMEOUT_DIGITS)
                onUpdate(spec.copy(timeoutSeconds = typed.toIntOrNull() ?: 0))
            },
            highlight = spec.timeoutSeconds !in WaitConditionAction.MIN_TIMEOUT_SECONDS..WaitConditionAction.MAX_TIMEOUT_SECONDS,
            keyboardType = KeyboardType.Number,
            centered = true,
            textStyle = TextStyle(fontSize = EDITOR_TEXT, color = colors.textPrimary, fontFamily = FontFamily.Monospace),
            modifier = centered.width(80.dp),
        )
        Text(stringResource(R.string.auto_ui_wait_otherwise), fontSize = EDITOR_TEXT, color = colors.textSecondary, modifier = centered)
        TealChoiceChip(stringResource(R.string.auto_ui_wait_stop), spec.onTimeout == WaitConditionAction.ON_TIMEOUT_STOP) {
            onUpdate(spec.copy(onTimeout = WaitConditionAction.ON_TIMEOUT_STOP))
        }
        TealChoiceChip(stringResource(R.string.auto_ui_wait_continue), spec.onTimeout == WaitConditionAction.ON_TIMEOUT_CONTINUE) {
            onUpdate(spec.copy(onTimeout = WaitConditionAction.ON_TIMEOUT_CONTINUE))
        }
    }
}

private const val MAX_TIMEOUT_DIGITS = 3

/** The accent of an action behind text: a light tint readable in both themes. */
private const val TEAL_TINT = 0.13f

/** A selectable chip of an action: teal frame and text when selected, 40dp to see, 48dp to touch. */
@Composable
private fun TealChoiceChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = BydTheme.colors
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = FIELD_HEIGHT)
            .clip(FIELD_SHAPE)
            .background(if (selected) colors.accentTeal.copy(alpha = TEAL_TINT) else colors.cardSurface)
            .border(1.dp, if (selected) colors.accentTeal else colors.cardBorder, FIELD_SHAPE)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, fontSize = EDITOR_TEXT, fontWeight = FontWeight.SemiBold,
            color = if (selected) colors.accentTeal else colors.textSecondary,
        )
    }
}

/** The test run stands at «Ждать условие»: what it waits for, the seconds left, skip the wait or stop the run. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TestWaitBannerBar(banner: TestWaitBanner, onSkip: () -> Unit, onCancel: () -> Unit) {
    val colors = BydTheme.colors
    HorizontalDivider(color = colors.accentTeal)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.accentTeal.copy(alpha = TEAL_TINT))
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Outlined.HourglassEmpty, null, tint = colors.accentTeal, modifier = Modifier.size(20.dp))
        FlowRow(
            modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                stringResource(R.string.auto_ui_test_wait, banner.step, banner.totalSteps, banner.conditionText),
                fontSize = EDITOR_TEXT, lineHeight = 22.sp, color = colors.textPrimary,
            )
            Text(
                stringResource(R.string.auto_ui_test_wait_left, banner.remainingSeconds),
                fontSize = EDITOR_TEXT, lineHeight = 22.sp, color = colors.accentTeal,
                fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
            )
            if (banner.requirePark) {
                Text(
                    stringResource(R.string.auto_ui_test_wait_park),
                    fontSize = EDITOR_TEXT, lineHeight = 22.sp, color = colors.textSecondary,
                )
            }
        }
        OutlinedEditorButton(stringResource(R.string.auto_ui_test_wait_skip), onClick = onSkip)
        OutlinedEditorButton(stringResource(R.string.automation_cancel_button), contentColor = colors.accentOrange, onClick = onCancel)
    }
}

/**
 * How long a parameter condition must stay true before it fires: a quiet clock while it fires at
 * once, a green pill with the time otherwise; a tap shows the choices. [leading] shares its line.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HoldDurationControl(holdSeconds: Int, onChange: (Int) -> Unit, leading: @Composable () -> Unit = {}) {
    val colors = BydTheme.colors
    val lc = LocalContext.current.appLocalizedContext()
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { leading() }
        val active = holdSeconds > 0
        Box(
            Modifier
                .heightIn(min = MIN_TOUCH)
                .clip(PILL_SHAPE)
                .clickable(role = Role.Button) { open = !open },
            contentAlignment = Alignment.Center,
        ) {
            Row(
                (if (active) {
                    Modifier
                        .background(colors.accentGreenBg, PILL_SHAPE)
                        .border(1.dp, colors.accentGreenBorder, PILL_SHAPE)
                } else {
                    Modifier
                }).heightIn(min = 36.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Outlined.Timer, stringResource(R.string.auto_ui_hold_label),
                    tint = if (active) colors.accentGreen else colors.textSecondary, modifier = Modifier.size(20.dp),
                )
                if (active) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        durationText(holdSeconds * 1000L, lc), fontSize = EDITOR_TEXT, color = colors.accentGreen,
                        fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
    if (open) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            HoldPresets.SECONDS.forEach { seconds ->
                ChoiceChip(
                    if (seconds == 0) stringResource(R.string.auto_ui_hold_now) else durationText(seconds * 1000L, lc),
                    selected = seconds == holdSeconds,
                    monospace = seconds > 0,
                ) {
                    open = false
                    onChange(seconds)
                }
            }
        }
    }
}

private val PILL_SHAPE = RoundedCornerShape(99.dp)
