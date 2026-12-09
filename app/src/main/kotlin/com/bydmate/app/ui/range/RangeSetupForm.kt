package com.bydmate.app.ui.range

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.collectAsState
import androidx.hilt.navigation.compose.hiltViewModel
import com.bydmate.app.R
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.CardSurfaceElevated
import com.bydmate.app.ui.theme.ChartGrid
import com.bydmate.app.ui.theme.NavyDeep
import com.bydmate.app.ui.theme.RedesignPx
import com.bydmate.app.ui.theme.SocRed
import com.bydmate.app.ui.theme.TabularNumbers
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.ui.theme.mockPx
import com.bydmate.app.ui.theme.mockSp
import kotlin.math.roundToInt

private const val ENGINE_STEP = 5
private const val TANK_STEP = 1.0
private const val BATTERY_STEP = 5.0
private const val FUEL_STEP = 50.0

// Mockup px (Settings.dc.html) that are not design tokens.
private const val STEPPER_BUTTON_PX = 64
private const val STEPPER_VALUE_WIDTH_PX = 120
private const val STEPPER_RADIUS_PX = 16
private const val STEPPER_VALUE_SP_PX = 32
private const val ROW_PADDING_PX = 16
private const val ROW_GAP_PX = 24
private const val STEPPER_GAP_PX = 8

/** Smallest touch target the form allows, whatever the head-unit density. */
private val MIN_TOUCH = 48.dp

/**
 * Extra battery kilometres the "20%" daily-driving advice gives, from the plan formula
 * `round(10 × kmPerPercent)`. Null (hint hidden) when the engine start level is not above 20%
 * or the rate is unusable.
 */
/** Extra battery km if the engine started at 20% instead of [engineStart]; null at 20% or below. */
internal fun engineStartGainKm(engineStart: Int, kmPerPercent: Double): Int? {
    if (engineStart <= 20) return null
    if (!kmPerPercent.isFinite() || kmPerPercent <= 0.0) return null
    return ((engineStart - 20) * kmPerPercent).roundToInt()
}

/** Km per 1% battery from the user's full-battery estimate, which covers 100% down to the engine start level. */
internal fun setupKmPerPercent(fullBatteryKm: Double, engineStart: Int): Double? =
    if (engineStart >= 100) null else fullBatteryKm / (100 - engineStart)

private fun formatLitres(v: Double): String =
    if (v == v.roundToInt().toDouble()) v.roundToInt().toString() else "%.1f".format(v)

@Composable
fun RangeSetupFormContent(
    state: RangeSetupUiState,
    onEngineStart: (Int) -> Unit,
    onTank: (Double) -> Unit,
    onFullBatteryKm: (Double) -> Unit,
    onFullTankKm: (Double) -> Unit,
    onSave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val v = state.values
    // The seed battery estimate is the only per-percent rate the form knows before anything is learned.
    val gain = setupKmPerPercent(v.fullBatteryKm, v.engineStartPercent)?.let { engineStartGainKm(v.engineStartPercent, it) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP))) {
        Column {
            StepperRow(
                label = stringResource(R.string.range_setup_engine_label),
                hint = stringResource(R.string.range_setup_engine_hint),
                extraHint = gain?.let { stringResource(R.string.range_setup_engine_gain, it) },
                value = stringResource(R.string.range_setup_engine_value, v.engineStartPercent),
                lowerDescription = stringResource(R.string.range_setup_engine_lower),
                raiseDescription = stringResource(R.string.range_setup_engine_raise),
                onLower = { onEngineStart(v.engineStartPercent - ENGINE_STEP) },
                onRaise = { onEngineStart(v.engineStartPercent + ENGINE_STEP) },
            )
            StepperRow(
                label = stringResource(R.string.range_setup_tank_label),
                hint = stringResource(R.string.range_setup_tank_hint),
                value = stringResource(R.string.range_setup_tank_value, formatLitres(v.tankLitres)),
                lowerDescription = stringResource(R.string.range_setup_tank_smaller),
                raiseDescription = stringResource(R.string.range_setup_tank_larger),
                onLower = { onTank(v.tankLitres - TANK_STEP) },
                onRaise = { onTank(v.tankLitres + TANK_STEP) },
            )
            StepperRow(
                label = stringResource(R.string.range_setup_battery_label),
                hint = stringResource(R.string.range_setup_battery_hint),
                value = stringResource(R.string.range_setup_km_value, v.fullBatteryKm.roundToInt()),
                lowerDescription = stringResource(R.string.range_setup_battery_lower),
                raiseDescription = stringResource(R.string.range_setup_battery_raise),
                onLower = { onFullBatteryKm(v.fullBatteryKm - BATTERY_STEP) },
                onRaise = { onFullBatteryKm(v.fullBatteryKm + BATTERY_STEP) },
            )
            StepperRow(
                label = stringResource(R.string.range_setup_fuel_label),
                hint = stringResource(R.string.range_setup_fuel_hint),
                value = stringResource(R.string.range_setup_km_value, v.fullTankKm.roundToInt()),
                lowerDescription = stringResource(R.string.range_setup_fuel_lower),
                raiseDescription = stringResource(R.string.range_setup_fuel_raise),
                onLower = { onFullTankKm(v.fullTankKm - FUEL_STEP) },
                onRaise = { onFullTankKm(v.fullTankKm + FUEL_STEP) },
                last = true,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP / 2))) {
            Text(
                text = stringResource(R.string.range_setup_confirm_note),
                color = TextSecondary,
                fontSize = mockSp(RedesignPx.BODY),
                lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
            )
            PrimaryButton(
                text = stringResource(if (state.saving) R.string.range_setup_saving else R.string.range_setup_save),
                enabled = !state.saving && !state.askSameCar,
                onClick = onSave,
            )
            state.error?.let { message ->
                Text(
                    text = message.ifBlank { stringResource(R.string.range_setup_error_fallback) },
                    color = SocRed,
                    fontSize = mockSp(RedesignPx.BODY),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

@Composable
fun RangeSetupForm(
    viewModel: RangeSetupViewModel = hiltViewModel(),
    onSaved: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsState()
    val currentOnSaved by rememberUpdatedState(onSaved)
    LaunchedEffect(state.saved) { if (state.saved) currentOnSaved() }
    RangeSetupFormContent(
        state = state,
        onEngineStart = viewModel::setEngineStart,
        onTank = viewModel::setTank,
        onFullBatteryKm = viewModel::setFullBatteryKm,
        onFullTankKm = viewModel::setFullTankKm,
        onSave = viewModel::save,
        modifier = modifier,
    )
}

@Composable
private fun StepperRow(
    label: String,
    hint: String,
    value: String,
    lowerDescription: String,
    raiseDescription: String,
    onLower: () -> Unit,
    onRaise: () -> Unit,
    extraHint: String? = null,
    last: Boolean = false,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = mockPx(ROW_PADDING_PX)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(mockPx(ROW_GAP_PX)),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, color = TextPrimary, fontSize = mockSp(RedesignPx.LABEL), fontWeight = FontWeight.Medium)
                Text(hint, color = TextMuted, fontSize = mockSp(RedesignPx.TEXT_MIN), lineHeight = mockSp(RedesignPx.TEXT_MIN) * 1.3f)
                if (extraHint != null) {
                    Text(extraHint, color = TextMuted, fontSize = mockSp(RedesignPx.TEXT_MIN), lineHeight = mockSp(RedesignPx.TEXT_MIN) * 1.3f)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(mockPx(STEPPER_GAP_PX))) {
                StepperButton("−", lowerDescription, onLower)
                Text(
                    text = value,
                    color = TextPrimary,
                    style = TabularNumbers,
                    fontSize = mockSp(STEPPER_VALUE_SP_PX),
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.width(mockPx(STEPPER_VALUE_WIDTH_PX)),
                )
                StepperButton("+", raiseDescription, onRaise)
            }
        }
        if (!last) Box(Modifier.fillMaxWidth().size(width = Dp.Unspecified, height = 1.dp).background(ChartGrid))
    }
}

@Composable
private fun StepperButton(glyph: String, description: String, onClick: () -> Unit) {
    val side = maxOf(mockPx(STEPPER_BUTTON_PX), MIN_TOUCH)
    Box(
        modifier = Modifier
            .size(side)
            .background(CardSurfaceElevated, RoundedCornerShape(mockPx(STEPPER_RADIUS_PX)))
            .clickable(onClick = onClick)
            .semantics { contentDescription = description; role = Role.Button },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            glyph,
            color = TextPrimary,
            fontSize = mockSp(STEPPER_VALUE_SP_PX),
            modifier = Modifier.clearAndSetSemantics { },
        )
    }
}

/** The one filled action of a view: dark text on the battery green, per the redesign palette. */
@Composable
internal fun PrimaryButton(text: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = maxOf(mockPx(STEPPER_BUTTON_PX), MIN_TOUCH))
            .background(if (enabled) AccentGreen else AccentGreen.copy(alpha = 0.4f), RoundedCornerShape(mockPx(STEPPER_RADIUS_PX)))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = mockPx(RedesignPx.GAP)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = NavyDeep, fontSize = mockSp(RedesignPx.LABEL), fontWeight = FontWeight.SemiBold)
    }
}
