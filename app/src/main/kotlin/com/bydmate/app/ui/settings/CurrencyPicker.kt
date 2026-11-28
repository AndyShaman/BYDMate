package com.bydmate.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import com.bydmate.app.R
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.CardBorder
import com.bydmate.app.ui.theme.CardSurface
import com.bydmate.app.ui.theme.CardSurfaceElevated
import com.bydmate.app.ui.theme.NavyDark
import com.bydmate.app.ui.theme.ScaledDialogContent
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary

/** Returns the active app locale from the Compose configuration. */
@Composable
internal fun activeLocale(): Locale {
    val locales = LocalConfiguration.current.locales
    return if (!locales.isEmpty) locales[0] else Locale.getDefault()
}

/**
 * Shared scrolling currency dropdown with «Своя валюта…» at the end, used in Settings and Welcome.
 */
@Composable
fun CurrencyPicker(
    currencyCode: String,
    currencySymbol: String,
    onSelectCurrency: (String) -> Unit,
    onSaveCustomCurrency: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val locale = activeLocale()
    var expanded by remember { mutableStateOf(false) }
    var showCustomDialog by remember { mutableStateOf(false) }

    val current = SettingsRepository.Currency(currencyCode, currencySymbol)
    val currentLabel = CurrencyLabel.of(current, locale)
    val shape = RoundedCornerShape(10.dp)
    // The list opens as wide as the field, so long names are not cut at large text.
    var fieldWidthPx by remember { mutableStateOf(0) }
    val fieldWidth = with(LocalDensity.current) { fieldWidthPx.toDp() }

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { fieldWidthPx = it.width }
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(CardSurface)
                .border(1.dp, if (expanded) AccentGreen else CardBorder, shape)
                .clickable { expanded = true }
                .padding(start = 12.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = currentLabel,
                color = TextPrimary,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = Icons.Outlined.KeyboardArrowDown,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(24.dp),
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = CardSurfaceElevated,
            modifier = Modifier.heightIn(max = 330.dp).widthIn(min = fieldWidth),
        ) {
            ScaledDialogContent {
                SettingsRepository.CURRENCIES.forEach { item ->
                    val isSelected = currencyCode == item.code
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = CurrencyLabel.of(item, locale),
                                color = if (isSelected) AccentGreen else TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        onClick = {
                            expanded = false
                            Trace.event(TraceArea.USER, "currency_pick", "code" to item.code)
                            onSelectCurrency(item.code)
                        },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .background(if (isSelected) AccentGreen.copy(alpha = 0.12f) else Color.Transparent),
                    )
                }
                val isCustomSelected = currencyCode == SettingsRepository.CUSTOM_CURRENCY_CODE
                HorizontalDivider(color = CardBorder)
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Outlined.Add,
                                contentDescription = null,
                                tint = AccentGreen,
                                modifier = Modifier.size(24.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.settings_currency_custom_item),
                                color = AccentGreen,
                                fontSize = 15.sp,
                                fontWeight = if (isCustomSelected) FontWeight.SemiBold else FontWeight.Medium,
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        showCustomDialog = true
                    },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .background(if (isCustomSelected) AccentGreen.copy(alpha = 0.12f) else Color.Transparent),
                )
            }
        }
    }

    if (showCustomDialog) {
        val initialText = if (currencyCode == SettingsRepository.CUSTOM_CURRENCY_CODE) currencySymbol else ""
        CustomCurrencyDialog(
            initialSymbol = initialText,
            fallbackPreview = currencySymbol.ifBlank { SettingsRepository.DEFAULT_CURRENCY },
            onDismiss = { showCustomDialog = false },
            onSave = { text ->
                Trace.event(TraceArea.USER, "currency_custom_save")
                onSaveCustomCurrency(text)
                showCustomDialog = false
            },
        )
    }
}

@Composable
private fun CustomCurrencyDialog(
    initialSymbol: String,
    fallbackPreview: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var input by remember(initialSymbol) {
        mutableStateOf(initialSymbol.take(SettingsRepository.CUSTOM_CURRENCY_MAX_CHARS))
    }
    val preview = input.trim().ifEmpty { fallbackPreview }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardSurface,
        title = {
            Text(
                text = stringResource(R.string.settings_currency_custom_title),
                color = TextPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.settings_currency_custom_hint),
                    color = TextSecondary,
                    fontSize = 14.sp,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { raw ->
                        input = raw.replace("\n", "").take(SettingsRepository.CUSTOM_CURRENCY_MAX_CHARS)
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedBorderColor = AccentGreen,
                        unfocusedBorderColor = CardBorder,
                        cursorColor = AccentGreen,
                    ),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                )
                Text(
                    text = stringResource(R.string.settings_currency_custom_example, preview),
                    color = TextMuted,
                    fontSize = 14.sp,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(input) },
                enabled = input.isNotBlank(),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = AccentGreen,
                    contentColor = NavyDark,
                    disabledContainerColor = AccentGreen.copy(alpha = 0.3f),
                    disabledContentColor = NavyDark.copy(alpha = 0.6f),
                ),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_currency_custom_save),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_cancel_button),
                    color = TextSecondary,
                    fontSize = 15.sp,
                )
            }
        },
    )
}
