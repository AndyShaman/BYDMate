package com.bydmate.app.ui.range

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.bydmate.app.R
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.RedesignPx
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import com.bydmate.app.ui.theme.mockPx
import com.bydmate.app.ui.theme.mockSp

private const val SECONDARY_BORDER_COLOR = 0xFF4A4E55

/** Modal sheet holding the Range setup form. Not now and swipe-away both count as "Not now". */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RangeSetupSheet(
    viewModel: RangeSetupViewModel = hiltViewModel(),
    onDismissed: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    val currentOnDismissed by rememberUpdatedState(onDismissed)
    LaunchedEffect(state.saved) { if (state.saved) currentOnDismissed() }

    val notNow = {
        viewModel.dismiss()
        onDismissed()
    }
    ModalBottomSheet(
        onDismissRequest = notNow,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = CardSurface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = mockPx(RedesignPx.CARD_PADDING), vertical = mockPx(RedesignPx.GAP)),
            verticalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)),
        ) {
            if (state.askSameCar) {
                SameCarQuestion(
                    onSame = { viewModel.answerSameCar(true) },
                    onDifferent = { viewModel.answerSameCar(false) },
                )
            } else {
                Text(
                    stringResource(R.string.range_setup_title),
                    color = TextPrimary,
                    fontSize = mockSp(RedesignPx.TITLE),
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    stringResource(R.string.range_setup_intro),
                    color = TextSecondary,
                    fontSize = mockSp(RedesignPx.BODY),
                    lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
                )
                RangeSetupFormContent(
                    state = state,
                    onEngineStart = viewModel::setEngineStart,
                    onTank = viewModel::setTank,
                    onFullBatteryKm = viewModel::setFullBatteryKm,
                    onFullTankKm = viewModel::setFullTankKm,
                    onSave = viewModel::save,
                )
                SecondaryButton(stringResource(R.string.range_setup_not_now), onClick = notNow)
            }
        }
    }
}

@Composable
private fun SameCarQuestion(onSame: () -> Unit, onDifferent: () -> Unit) {
    Text(
        stringResource(R.string.range_setup_same_car_title),
        color = TextPrimary,
        fontSize = mockSp(RedesignPx.TITLE),
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        stringResource(R.string.range_setup_same_car_body),
        color = TextSecondary,
        fontSize = mockSp(RedesignPx.BODY),
        lineHeight = mockSp(RedesignPx.BODY) * 1.35f,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(mockPx(RedesignPx.GAP)), modifier = Modifier.fillMaxWidth()) {
        PrimaryButton(stringResource(R.string.range_setup_same_car_yes), enabled = true, onClick = onSame, modifier = Modifier.weight(1f))
        SecondaryButton(stringResource(R.string.range_setup_same_car_no), onClick = onDifferent, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = maxOf(mockPx(64), 48.dp))
            .border(2.dp, androidx.compose.ui.graphics.Color(SECONDARY_BORDER_COLOR), RoundedCornerShape(mockPx(16)))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = mockPx(RedesignPx.GAP)),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = TextPrimary, fontSize = mockSp(RedesignPx.BODY), fontWeight = FontWeight.Medium)
    }
}
