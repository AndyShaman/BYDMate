package com.bydmate.app.ui.setup

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HourglassTop
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.diagnostics.Trace
import com.bydmate.app.diagnostics.TraceArea
import com.bydmate.app.keypage.EndReason
import com.bydmate.app.keypage.KeyEntryResult
import com.bydmate.app.keypage.KeySlot
import com.bydmate.app.ui.components.QrCode
import com.bydmate.app.ui.theme.BydTheme

/**
 * Reusable key-entry panel shared between the setup wizard's KEY step and the manual connection
 * settings pages. Shows a phone QR session on the left and direct in-car entry on the right.
 */
@Composable
fun KeyEntryPanel(
    slot: KeySlot,
    keyEntryVm: KeyEntryViewModel,
    savedKey: String,
    isConfigured: Boolean,
    savedModelLabel: String?,
    onStored: () -> Unit,
    modifier: Modifier = Modifier,
    savedBaseUrl: String = "",
    savedModel: String = "",
    connTestRunning: Boolean = false,
    connTestResult: String? = null,
    onTestSaved: (() -> Unit)? = null,
    showManualFallback: Boolean = true,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val keyState by keyEntryVm.state.collectAsStateWithLifecycle()
    val colors = BydTheme.colors

    DisposableEffect(keyEntryVm, onStored) {
        keyEntryVm.onStored = onStored
        onDispose {
            if (keyEntryVm.onStored === onStored) keyEntryVm.onStored = null
        }
    }

    DisposableEffect(slot, keyEntryVm) {
        keyEntryVm.open(slot)
        onDispose { keyEntryVm.close() }
    }

    DisposableEffect(lifecycleOwner, keyEntryVm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                keyEntryVm.refreshAddress()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var keyInput by remember(slot) { mutableStateOf("") }
    var urlInput by remember(slot) { mutableStateOf(savedBaseUrl) }
    var modelInput by remember(slot) { mutableStateOf(savedModel) }
    var keyRevealed by remember(slot) { mutableStateOf(false) }

    // Sync custom URL/model if they arrived from the phone while the user has not typed them locally.
    LaunchedEffect(savedBaseUrl, savedModel) {
        if (urlInput.isBlank() && savedBaseUrl.isNotBlank()) urlInput = savedBaseUrl
        if (modelInput.isBlank() && savedModel.isNotBlank()) modelInput = savedModel
    }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
        verticalAlignment = Alignment.Top,
    ) {
        KeyQrColumn(
            keyState = keyState,
            onReopen = {
                Trace.event(TraceArea.USER, "setup_key_reopen", "slot" to slot.name)
                keyEntryVm.open(slot)
            },
            onRefresh = {
                Trace.event(TraceArea.USER, "setup_key_refresh", "slot" to slot.name)
                keyEntryVm.refreshAddress()
            },
            modifier = Modifier.width(220.dp),
        )

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!keyState.noWifi && !keyState.startFailed) {
                SetupSectionCaption(stringResource(R.string.setup_key_from_phone_heading))
                Text(
                    text = stringResource(R.string.setup_key_from_phone_desc),
                    color = colors.textPrimary,
                    fontSize = 16.sp,
                    lineHeight = 23.sp,
                )
            }

            val isPlainUrlSlot = slot == KeySlot.WEBHOOK_URL
            val maskedSaved = remember(savedKey, isPlainUrlSlot) {
                if (isPlainUrlSlot) savedKey else maskApiKey(savedKey)
            }

            if (showManualFallback) {
                SetupSectionCaption(
                    text = stringResource(R.string.setup_key_in_car_heading),
                    modifier = Modifier.padding(top = if (keyState.noWifi || keyState.startFailed) 0.dp else 4.dp),
                )

                if (slot == KeySlot.CUSTOM) {
                    KeyPanelTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = stringResource(R.string.keypage_url_label),
                        placeholder = stringResource(R.string.setup_key_url_placeholder),
                        keyboardType = KeyboardType.Uri,
                    )
                    KeyPanelTextField(
                        value = modelInput,
                        onValueChange = { modelInput = it },
                        label = stringResource(R.string.keypage_model_label),
                        placeholder = null,
                        keyboardType = KeyboardType.Text,
                    )
                }

                val hasCustomEdits = slot == KeySlot.CUSTOM &&
                    (urlInput.trim() != savedBaseUrl.trim() || modelInput.trim() != savedModel.trim())
                val useSavedTest = isConfigured && keyInput.isBlank() && !hasCustomEdits && onTestSaved != null
                val placeholderRes = when (slot) {
                    KeySlot.WEBHOOK_URL -> R.string.setup_key_url_placeholder
                    KeySlot.TELEGRAM_BOT, KeySlot.ABRP_TOKEN -> R.string.setup_key_token_placeholder
                    else -> R.string.setup_key_input_placeholder
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = keyInput,
                        onValueChange = { keyInput = it },
                        placeholder = {
                            Text(
                                text = if (maskedSaved.isNotEmpty()) maskedSaved
                                else stringResource(placeholderRes),
                                color = if (maskedSaved.isNotEmpty()) colors.textSecondary else colors.textMuted,
                                maxLines = 1,
                            )
                        },
                        singleLine = true,
                        visualTransformation = if (isPlainUrlSlot || keyRevealed) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        keyboardOptions = KeyboardOptions(
                            keyboardType = if (isPlainUrlSlot) KeyboardType.Uri else KeyboardType.Password,
                        ),
                        trailingIcon = if (!isPlainUrlSlot && keyInput.isNotEmpty()) {
                            {
                                IconButton(
                                    onClick = { keyRevealed = !keyRevealed },
                                    modifier = Modifier.size(48.dp),
                                ) {
                                    Icon(
                                        imageVector = if (keyRevealed) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                        contentDescription = stringResource(
                                            if (keyRevealed) R.string.settings_secret_hide
                                            else R.string.settings_secret_show,
                                        ),
                                        tint = colors.textSecondary,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            }
                        } else null,
                        shape = RoundedCornerShape(10.dp),
                        colors = keyFieldColors(),
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                    )

                    SetupSecondaryButton(
                        text = stringResource(R.string.setup_key_paste),
                        icon = Icons.Outlined.ContentPaste,
                        onClick = {
                            Trace.event(TraceArea.USER, "setup_key_paste", "slot" to slot.name)
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val pasted = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                            if (!pasted.isNullOrEmpty()) keyInput = pasted
                        },
                    )

                    val isCheckableSlot = slot == KeySlot.OPENROUTER || slot == KeySlot.GOOGLE || slot == KeySlot.CUSTOM
                    SetupGhostButton(
                        text = stringResource(
                            if (isCheckableSlot) R.string.setup_key_check else R.string.setup_key_save,
                        ),
                        enabled = !keyState.busy && !connTestRunning,
                        onClick = {
                            Trace.event(TraceArea.USER, "setup_key_check", "slot" to slot.name)
                            if (useSavedTest) {
                                onTestSaved?.invoke()
                            } else {
                                val effectiveKey = keyInput.ifBlank { if (slot == KeySlot.CUSTOM) savedKey else "" }
                                val fields = if (slot == KeySlot.CUSTOM) {
                                    mapOf("key" to effectiveKey, "url" to urlInput, "model" to modelInput)
                                } else {
                                    mapOf("key" to effectiveKey)
                                }
                                keyEntryVm.submitManual(fields)
                            }
                        },
                    )
                }
            }

            KeyStatusBlock(
                keyState = keyState,
                isConfigured = isConfigured,
                maskedSaved = maskedSaved,
                savedModelLabel = savedModelLabel,
                connTestRunning = connTestRunning,
                connTestResult = connTestResult,
            )
        }
    }
}

@Composable
private fun KeyQrColumn(
    keyState: KeyEntryState,
    onReopen: () -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when {
            keyState.startFailed -> {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.navyMid,
                    border = BorderStroke(1.dp, colors.cardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = colors.accentOrange,
                            modifier = Modifier.size(24.dp),
                        )
                        Text(
                            text = stringResource(R.string.settings_log_qr_start_failed),
                            color = colors.textSecondary,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            textAlign = TextAlign.Center,
                        )
                        SetupSecondaryButton(
                            text = stringResource(R.string.settings_log_qr_refresh),
                            icon = Icons.Outlined.Refresh,
                            onClick = onRefresh,
                        )
                    }
                }
            }
            keyState.noWifi -> {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.navyMid,
                    border = BorderStroke(1.dp, colors.cardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WifiOff,
                            contentDescription = null,
                            tint = colors.socYellow,
                            modifier = Modifier.size(24.dp),
                        )
                        Text(
                            text = stringResource(R.string.setup_key_no_wifi),
                            color = colors.textSecondary,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
            keyState.qrUrl != null -> {
                QrCode(
                    text = keyState.qrUrl,
                    modifier = Modifier.size(200.dp),
                )
                Text(
                    text = stringResource(R.string.setup_key_wifi_caption),
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = stringResource(R.string.setup_key_qr_troubleshoot_hint),
                    color = colors.textMuted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    textAlign = TextAlign.Center,
                )
            }
            keyState.ended == EndReason.ACCEPTED -> {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.accentGreenBg,
                    border = BorderStroke(1.dp, colors.accentGreen),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            tint = colors.accentGreen,
                            modifier = Modifier.size(24.dp),
                        )
                        SetupSecondaryButton(
                            text = stringResource(R.string.setup_key_new_qr),
                            icon = Icons.Outlined.Refresh,
                            onClick = onReopen,
                        )
                    }
                }
            }
            else -> {
                val endedText = when (keyState.ended) {
                    EndReason.TOO_MANY_WRONG -> stringResource(R.string.setup_key_session_blocked)
                    else -> stringResource(R.string.setup_key_session_expired)
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.navyMid,
                    border = BorderStroke(1.dp, colors.cardBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = endedText,
                            color = colors.textSecondary,
                            fontSize = 14.sp,
                            lineHeight = 19.sp,
                            textAlign = TextAlign.Center,
                        )
                        SetupSecondaryButton(
                            text = stringResource(R.string.setup_key_new_qr),
                            icon = Icons.Outlined.Refresh,
                            onClick = onReopen,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyStatusBlock(
    keyState: KeyEntryState,
    isConfigured: Boolean,
    maskedSaved: String,
    savedModelLabel: String?,
    connTestRunning: Boolean,
    connTestResult: String?,
) {
    val colors = BydTheme.colors
    val entryResult = keyState.result
    when {
        keyState.busy || connTestRunning -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = colors.accentGreen,
                )
                Text(
                    text = stringResource(R.string.setup_key_checking),
                    color = colors.textSecondary,
                    fontSize = 15.sp,
                )
            }
        }
        entryResult != null -> {
            when (entryResult) {
                KeyEntryResult.Working -> SetupStatusBanner(
                    icon = Icons.Outlined.CheckCircle,
                    title = stringResource(R.string.setup_key_working),
                    subtitle = savedModelLabel?.takeIf { it.isNotBlank() }?.let {
                        stringResource(R.string.setup_key_model_line, it)
                    },
                    tone = SetupBannerTone.Positive,
                )
                KeyEntryResult.Saved -> SetupStatusBanner(
                    icon = Icons.Outlined.CheckCircle,
                    title = stringResource(R.string.setup_key_saved),
                    tone = SetupBannerTone.Positive,
                )
                is KeyEntryResult.SavedUnchecked -> SetupStatusBanner(
                    icon = Icons.Outlined.Info,
                    title = stringResource(R.string.setup_key_saved),
                    subtitle = entryResult.reason,
                    tone = SetupBannerTone.Warning,
                )
                is KeyEntryResult.Rejected -> SetupStatusBanner(
                    icon = Icons.Outlined.ErrorOutline,
                    title = entryResult.reason,
                    tone = SetupBannerTone.Error,
                )
            }
        }
        isConfigured -> {
            val subtitle = when {
                !connTestResult.isNullOrBlank() -> connTestResult
                maskedSaved.isNotEmpty() && !savedModelLabel.isNullOrBlank() -> "$maskedSaved · $savedModelLabel"
                maskedSaved.isNotEmpty() -> maskedSaved
                else -> savedModelLabel
            }
            SetupStatusBanner(
                icon = Icons.Outlined.CheckCircle,
                title = stringResource(R.string.setup_key_saved),
                subtitle = subtitle,
                tone = SetupBannerTone.Positive,
            )
        }
        !keyState.noWifi && !keyState.startFailed && keyState.qrUrl != null -> {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.HourglassTop,
                    contentDescription = null,
                    tint = colors.textSecondary,
                    modifier = Modifier.size(24.dp),
                )
                Text(
                    text = stringResource(R.string.setup_key_waiting),
                    color = colors.textSecondary,
                    fontSize = 15.sp,
                )
            }
        }
    }
}

@Composable
private fun KeyPanelTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String?,
    keyboardType: KeyboardType,
) {
    val colors = BydTheme.colors
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = placeholder?.let { p -> { Text(p, color = colors.textMuted) } },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        shape = RoundedCornerShape(10.dp),
        colors = keyFieldColors(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
    )
}

@Composable
private fun keyFieldColors() = BydTheme.colors.let { colors ->
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = colors.textPrimary,
        unfocusedTextColor = colors.textPrimary,
        focusedBorderColor = colors.accentGreen,
        unfocusedBorderColor = colors.cardBorder,
        focusedLabelColor = colors.accentGreen,
        unfocusedLabelColor = colors.textSecondary,
        cursorColor = colors.accentGreen,
        focusedContainerColor = colors.navyMid,
        unfocusedContainerColor = colors.navyMid,
    )
}
