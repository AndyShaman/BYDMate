package com.bydmate.app.ui.range

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.collectAsState
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.data.repository.ProfileCase
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.CardSurfaceElevated
import com.bydmate.app.ui.theme.ChartGrid
import com.bydmate.app.ui.theme.RedesignPx
import com.bydmate.app.ui.theme.SocRed
import com.bydmate.app.ui.theme.TabularNumbers
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.ui.theme.mockPx
import com.bydmate.app.ui.theme.mockSp
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Mockup px (Settings.dc.html) that are not design tokens.
private const val SECTION_TITLE_PX = 36
private const val INNER_CARD_RADIUS_PX = 16
private const val INNER_CARD_PADDING_PX = 24
private const val BUTTON_HEIGHT_PX = 64
private const val BUTTON_RADIUS_PX = 16
private const val BUTTON_PADDING_PX = 24
private const val OUTLINE_PX = 2
private const val OUTLINE_COLOR = 0xFF4A4E55
private const val TEXT_LINE = 1.35f

/** Smallest touch target, whatever the head-unit density. */
private val MIN_TOUCH = 48.dp

class RangeFormCallbacks(
    val onEngineStart: (Int) -> Unit,
    val onTank: (Double) -> Unit,
    val onFullBatteryKm: (Double) -> Unit,
    val onFullTankKm: (Double) -> Unit,
    val onSave: () -> Unit,
)

class RangeSettingsCallbacks(
    val form: RangeFormCallbacks,
    val onSameCar: (Boolean) -> Unit,
    val onResetLearning: () -> Unit,
    val onCopyDiagnostics: (String) -> Unit,
)

/** The first Settings section: the Range setup form, what was learned, Reset learning and diagnostics. */
@Composable
fun RangeSettingsSection(
    formViewModel: RangeSetupViewModel = hiltViewModel(),
    learnedViewModel: LearnedSoFarViewModel = hiltViewModel(),
) {
    val form by formViewModel.uiState.collectAsState()
    val learned by learnedViewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val metrics = context.resources.displayMetrics
    val screen = ScreenMetrics(
        widthPx = metrics.widthPixels,
        heightPx = metrics.heightPixels,
        density = metrics.density,
        densityDpi = metrics.densityDpi,
        fontScale = configuration.fontScale,
    )
    val lines = learned.diagnostics(screen, System.currentTimeMillis())
    val copyLabel = stringResource(R.string.range_settings_diagnostics_copy_label)
    val callbacks = RangeSettingsCallbacks(
        form = RangeFormCallbacks(
            onEngineStart = formViewModel::setEngineStart,
            onTank = formViewModel::setTank,
            onFullBatteryKm = formViewModel::setFullBatteryKm,
            onFullTankKm = formViewModel::setFullTankKm,
            onSave = formViewModel::save,
        ),
        onSameCar = formViewModel::answerSameCar,
        onResetLearning = { learnedViewModel.resetLearning() },
        onCopyDiagnostics = { text ->
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(copyLabel, text))
        },
    )
    RangeSettingsSectionContent(form = form, learned = learned, diagnosticsLines = lines, callbacks = callbacks)
}

@Composable
fun RangeSettingsSectionContent(
    form: RangeSetupUiState,
    learned: LearnedSoFarUiState,
    diagnosticsLines: List<String>,
    callbacks: RangeSettingsCallbacks,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(CardSurface, RoundedCornerShape(mockPx(RedesignPx.CARD_RADIUS)))
            .padding(horizontal = mockPx(40), vertical = mockPx(RedesignPx.CARD_PADDING)),
        verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP / 3))) {
            Text(
                stringResource(R.string.range_setup_title),
                color = TextPrimary,
                fontSize = mockSp(SECTION_TITLE_PX),
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                stringResource(R.string.range_setup_intro),
                color = TextSecondary,
                fontSize = mockSp(RedesignPx.BODY),
                lineHeight = mockSp(RedesignPx.BODY) * TEXT_LINE,
            )
        }
        if (form.askSameCar) {
            SameCarQuestion(callbacks.onSameCar)
        }
        RangeSetupFormContent(
            state = form,
            onEngineStart = callbacks.form.onEngineStart,
            onTank = callbacks.form.onTank,
            onFullBatteryKm = callbacks.form.onFullBatteryKm,
            onFullTankKm = callbacks.form.onFullTankKm,
            onSave = callbacks.form.onSave,
        )
        LearnedSoFarCard(learned, callbacks.onResetLearning)
        DiagnosticsBlock(diagnosticsLines, callbacks.onCopyDiagnostics)
    }
}

/** Shown when the stored profile came from another installation; Save stays off until it is answered. */
@Composable
private fun SameCarQuestion(onAnswer: (Boolean) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(CardSurfaceElevated, RoundedCornerShape(mockPx(INNER_CARD_RADIUS_PX)))
            .padding(mockPx(INNER_CARD_PADDING_PX)),
        verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP / 2)),
    ) {
        Text(
            stringResource(R.string.range_setup_same_car_title),
            color = TextPrimary,
            fontSize = mockSp(RedesignPx.LABEL),
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            stringResource(R.string.range_setup_same_car_body),
            color = TextSecondary,
            fontSize = mockSp(RedesignPx.BODY),
            lineHeight = mockSp(RedesignPx.BODY) * TEXT_LINE,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP / 2))) {
            OutlinedAction(stringResource(R.string.range_setup_same_car_yes)) { onAnswer(true) }
            OutlinedAction(stringResource(R.string.range_setup_same_car_no)) { onAnswer(false) }
        }
    }
}

@Composable
private fun LearnedSoFarCard(learned: LearnedSoFarUiState, onResetLearning: () -> Unit) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(CardSurfaceElevated, RoundedCornerShape(mockPx(INNER_CARD_RADIUS_PX)))
            .padding(mockPx(INNER_CARD_PADDING_PX)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                stringResource(R.string.range_settings_learned_title),
                color = TextPrimary,
                fontSize = mockSp(RedesignPx.LABEL),
                fontWeight = FontWeight.SemiBold,
            )
            val summary = learned.learned
            val body = if (summary == null || (summary.km == 0 && summary.drives == 0)) {
                stringResource(R.string.range_settings_learned_empty)
            } else {
                learnedText(summary)
            }
            Text(
                body,
                color = TextSecondary,
                style = TabularNumbers,
                fontSize = mockSp(RedesignPx.BODY),
                lineHeight = mockSp(RedesignPx.BODY) * TEXT_LINE,
            )
            learned.seedTrips?.let { trips ->
                Text(
                    pluralStringResource(R.plurals.range_settings_seed_line, trips, trips),
                    color = TextMuted,
                    fontSize = mockSp(RedesignPx.TEXT_MIN),
                    lineHeight = mockSp(RedesignPx.TEXT_MIN) * TEXT_LINE,
                )
            }
        }
        OutlinedAction(stringResource(R.string.range_settings_reset_button)) { confirming = true }
    }
    if (confirming) {
        AppAlertDialog(
            onDismissRequest = { confirming = false },
            containerColor = CardSurface,
            title = { Text(stringResource(R.string.range_settings_reset_title), color = TextPrimary) },
            text = { Text(stringResource(R.string.range_settings_reset_body), color = TextSecondary) },
            confirmButton = {
                DialogAction(stringResource(R.string.range_settings_reset_confirm), SocRed) {
                    confirming = false
                    onResetLearning()
                }
            },
            dismissButton = {
                DialogAction(stringResource(R.string.range_settings_reset_cancel), TextPrimary) { confirming = false }
            },
        )
    }
}

@Composable
private fun learnedText(summary: LearnedSoFar): String {
    val locale = Locale.getDefault()
    val context = LocalContext.current
    val since = remember(summary.sinceMs, locale) {
        SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "d MMM"), locale).format(Date(summary.sinceMs))
    }
    val km = NumberFormat.getIntegerInstance(locale).format(summary.km)
    val first = pluralStringResource(R.plurals.range_settings_learned_summary, summary.drives, km, summary.drives, since)
    val battery = summary.batteryKmPerPercent
    val petrol = summary.petrolLitresPer100Km
    if (battery == null || petrol == null) return first
    val rates = context.getString(
        R.string.range_settings_learned_rates,
        String.format(locale, "%.2f", battery),
        String.format(locale, "%.1f", petrol),
    )
    return "$first $rates"
}

@Composable
private fun DiagnosticsBlock(lines: List<String>, onCopy: (String) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    val currentLines by rememberUpdatedState(lines)
    LaunchedEffect(copied) {
        if (copied) {
            delay(COPIED_MS)
            copied = false
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP / 2))) {
        val title = stringResource(R.string.range_settings_diagnostics_title)
        val toggleState = stringResource(
            if (expanded) R.string.range_settings_diagnostics_hide else R.string.range_settings_diagnostics_show,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = maxOf(mockPx(BUTTON_HEIGHT_PX), MIN_TOUCH))
                .clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = toggleState },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP / 3)),
        ) {
            Text(title, color = TextSecondary, fontSize = mockSp(RedesignPx.BODY), fontWeight = FontWeight.Medium)
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = TextSecondary,
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CardSurfaceElevated, RoundedCornerShape(mockPx(INNER_CARD_RADIUS_PX)))
                    .padding(mockPx(INNER_CARD_PADDING_PX)),
                verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP / 2)),
            ) {
                Text(
                    currentLines.joinToString("\n"),
                    color = TextSecondary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = mockSp(RedesignPx.TEXT_MIN),
                    lineHeight = mockSp(RedesignPx.TEXT_MIN) * TEXT_LINE,
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(ChartGrid))
                OutlinedAction(
                    stringResource(
                        if (copied) R.string.range_settings_diagnostics_copied else R.string.range_settings_diagnostics_copy,
                    ),
                ) {
                    onCopy(currentLines.joinToString("\n"))
                    copied = true
                }
            }
        }
    }
}

private const val COPIED_MS = 2_000L

/** Secondary action: outlined, never filled, so the one green Save stays the primary action. */
@Composable
private fun OutlinedAction(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .heightIn(min = maxOf(mockPx(BUTTON_HEIGHT_PX), MIN_TOUCH))
            .border(mockPx(OUTLINE_PX), Color(OUTLINE_COLOR), RoundedCornerShape(mockPx(BUTTON_RADIUS_PX)))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = mockPx(BUTTON_PADDING_PX)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = TextPrimary, fontSize = mockSp(RedesignPx.BODY), fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun DialogAction(text: String, color: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .heightIn(min = MIN_TOUCH)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = mockPx(BUTTON_PADDING_PX)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = color, fontSize = mockSp(RedesignPx.BODY), fontWeight = FontWeight.SemiBold)
    }
}
