package com.bydmate.app.ui.welcome

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.bydmate.app.ui.components.AppAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import com.bydmate.app.R
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.data.autoservice.AdbRestoreManager
import com.bydmate.app.ui.components.AdbEnableSteps
import com.bydmate.app.ui.settings.CurrencyPicker
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.util.APP_LANGUAGES

@Composable
fun WelcomeScreen(
    viewModel: WelcomeViewModel = hiltViewModel(),
    onComplete: (openAssistantSetup: Boolean) -> Unit,
    onRestoreFromBackup: () -> Unit = {},
) {
    val colors = BydTheme.colors
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(state.isComplete) {
        if (state.isComplete) onComplete(state.openAssistantSetup)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Welcome to BYDMate!",
            color = colors.accentGreen,
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            stringResource(R.string.welcome_step_indicator, state.step, WelcomeViewModel.TOTAL_STEPS),
            color = colors.textSecondary,
            fontSize = 14.sp
        )
        Spacer(modifier = Modifier.height(16.dp))

        when (state.step) {
            1 -> LanguageStep(state, viewModel, onRestoreFromBackup)
            2 -> TariffStep(state, viewModel)
            3 -> AdbStep(state, viewModel)
            4 -> AutoStartStep(state, viewModel)
        }
    }
}

@Composable
private fun LanguageStep(
    state: WelcomeUiState,
    viewModel: WelcomeViewModel,
    onRestoreFromBackup: () -> Unit,
) {
    val colors = BydTheme.colors
    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionCard(stringResource(R.string.welcome_language_title)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                ) {
                    APP_LANGUAGES.forEach { (code, label) ->
                        WelcomeChip(
                            label = label,
                            selected = state.language == code,
                            onClick = { if (state.language != code) viewModel.setLanguage(code) }
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button, onClick = onRestoreFromBackup)
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = stringResource(R.string.welcome_restore_backup_link),
                    color = colors.accentBlue,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        Button(
            onClick = { viewModel.nextStep() },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.accentGreen,
                contentColor = colors.onAccent,
            )
        ) {
            Text(stringResource(R.string.welcome_next_button), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun TariffStep(state: WelcomeUiState, viewModel: WelcomeViewModel) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        // LEFT: Battery & Currency
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionCard(stringResource(R.string.welcome_battery_section_title)) {
                WelcomeTextField(
                    label = stringResource(R.string.settings_battery_capacity_label),
                    value = state.batteryCapacity,
                    onValueChange = { viewModel.setBatteryCapacity(it) }
                )
                Text(
                    stringResource(R.string.welcome_battery_capacity_hint),
                    color = colors.textMuted,
                    fontSize = 11.sp
                )
            }

            SectionCard(stringResource(R.string.settings_app_currency_label)) {
                CurrencyPicker(
                    currencyCode = state.currency,
                    currencySymbol = state.currencySymbol,
                    onSelectCurrency = { viewModel.setCurrency(it) },
                    onSaveCustomCurrency = { viewModel.setCustomCurrency(it) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // RIGHT: Tariffs
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SectionCard(stringResource(R.string.welcome_tariff_section_title)) {
                    WelcomeTextField(
                        label = stringResource(R.string.welcome_tariff_home_label, state.currencySymbol),
                        value = state.homeTariff,
                        onValueChange = { viewModel.setHomeTariff(it) }
                    )
                    WelcomeTextField(
                        label = stringResource(R.string.welcome_tariff_dc_label, state.currencySymbol),
                        value = state.dcTariff,
                        onValueChange = { viewModel.setDcTariff(it) }
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = { viewModel.prevStep() },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(stringResource(R.string.welcome_back_button), color = colors.textSecondary, fontSize = 14.sp)
                }
                Button(
                    onClick = { viewModel.nextStep() },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accentGreen,
                        contentColor = colors.onAccent,
                    )
                ) {
                    Text(stringResource(R.string.welcome_next_button), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun AdbStep(state: WelcomeUiState, viewModel: WelcomeViewModel) {
    val colors = BydTheme.colors
    var helpOpen by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        // LEFT: Instructions
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionCard(stringResource(R.string.welcome_adb_title)) {
                Text(stringResource(R.string.welcome_adb_intro), color = colors.textSecondary, fontSize = 13.sp)
                Spacer(modifier = Modifier.height(4.dp))
                AdbEnableSteps()
                Spacer(modifier = Modifier.height(4.dp))
                Text(stringResource(R.string.welcome_adb_gives), color = colors.textMuted, fontSize = 11.sp)
            }
        }

        // RIGHT: Check + instructions + navigation
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SectionCard(stringResource(R.string.welcome_adb_check_title)) {
                    val (dotColor, stateText) = when (state.adbCheck) {
                        AdbCheck.Ok -> colors.accentGreen to stringResource(R.string.welcome_adb_state_ok)
                        AdbCheck.Failed -> colors.socRed to stringResource(R.string.welcome_adb_state_failed)
                        else -> colors.textMuted to stringResource(R.string.welcome_adb_state_not_checked)
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(modifier = Modifier.size(14.dp).clip(CircleShape).background(dotColor))
                        Text(stateText, color = colors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                    if (state.adbCheck == AdbCheck.Ok) {
                        Text(stringResource(R.string.welcome_adb_ok_hint), color = colors.textSecondary, fontSize = 13.sp)
                    } else {
                        Button(
                            onClick = { viewModel.checkAdb() },
                            enabled = state.adbCheck != AdbCheck.Checking,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accentBlue,
                                contentColor = colors.onAccent,
                                disabledContainerColor = colors.accentBlue.copy(alpha = 0.6f),
                                disabledContentColor = colors.onAccent,
                            )
                        ) {
                            if (state.adbCheck == AdbCheck.Checking) {
                                CircularProgressIndicator(
                                    color = colors.onAccent,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.welcome_adb_checking), color = colors.onAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            } else {
                                Text(
                                    stringResource(
                                        if (state.adbCheck == AdbCheck.Failed) R.string.welcome_adb_check_again_button
                                        else R.string.welcome_adb_check_button
                                    ),
                                    color = colors.onAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        Text(stringResource(R.string.welcome_adb_check_hint), color = colors.textMuted, fontSize = 11.sp)
                    }
                }

                // Restore runs on wireless debugging, which Android 10 does not have: nothing to explain there.
                if (AdbRestoreManager.isSupportedOn(Build.VERSION.SDK_INT)) {
                    SectionCard(stringResource(R.string.welcome_adb_instruction_title)) {
                        OutlinedButton(
                            onClick = { helpOpen = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(stringResource(R.string.welcome_adb_instruction_button), color = colors.textSecondary, fontSize = 14.sp)
                        }
                    }
                }
            }

            // «Далее» stays enabled: the check is advisory, the user may skip it.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = { viewModel.prevStep() },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(stringResource(R.string.welcome_back_button), color = colors.textSecondary, fontSize = 14.sp)
                }
                Button(
                    onClick = { viewModel.nextStep() },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accentGreen,
                        contentColor = colors.onAccent,
                    )
                ) {
                    Text(stringResource(R.string.welcome_next_button), fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    // Same long explanation as the Settings ADB-restore help.
    if (helpOpen) {
        AppAlertDialog(
            onDismissRequest = { helpOpen = false },
            containerColor = colors.cardSurface,
            title = {
                Text(stringResource(R.string.settings_adb_restore_help_title), color = colors.textPrimary)
            },
            text = {
                Text(
                    stringResource(R.string.settings_adb_restore_help_body),
                    color = colors.textSecondary, fontSize = 14.sp, lineHeight = 19.sp,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { helpOpen = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.nav_autostart_dialog_button), color = colors.accentGreen)
                }
            },
        )
    }
}

@Composable
private fun AutoStartStep(state: WelcomeUiState, viewModel: WelcomeViewModel) {
    val colors = BydTheme.colors
    val context = LocalContext.current

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        // LEFT: Instructions
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionCard(stringResource(R.string.welcome_autostart_step_title)) {
                Text(
                    stringResource(R.string.welcome_autostart_step_description),
                    color = colors.textSecondary,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(stringResource(R.string.welcome_autostart_instruction_1), color = colors.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(stringResource(R.string.welcome_autostart_instruction_2), color = colors.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(stringResource(R.string.welcome_autostart_instruction_3), color = colors.accentGreen, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    stringResource(R.string.welcome_autostart_off_note),
                    color = colors.textMuted,
                    fontSize = 11.sp
                )
                Text(
                    stringResource(R.string.welcome_autostart_apk_update_warning),
                    color = colors.socYellow,
                    fontSize = 12.sp
                )
            }

            SectionCard(stringResource(R.string.welcome_autostart_dilink_section_title)) {
                Text(
                    stringResource(R.string.welcome_autostart_dilink_hint),
                    color = colors.textSecondary,
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(stringResource(R.string.welcome_autostart_dilink_instruction), color = colors.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Spacer(modifier = Modifier.height(2.dp))
                val dilinkCommand = "打开应用com.bydmate.app"
                val copiedToast = stringResource(R.string.welcome_autostart_command_copied_toast)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("DiLink+ command", dilinkCommand))
                            Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                        },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        dilinkCommand,
                        color = colors.accentGreen,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    stringResource(R.string.welcome_autostart_command_explanation),
                    color = colors.textMuted,
                    fontSize = 10.sp
                )
            }
        }

        // RIGHT: Buttons
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val openSettingsError = stringResource(R.string.welcome_autostart_open_settings_error)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SectionCard(stringResource(R.string.welcome_system_settings_section_title)) {
                    Button(
                        onClick = {
                            val opened = runCatching {
                                val intent = Intent(Intent.ACTION_MAIN).apply {
                                    setClassName(
                                        "com.byd.appstartmanagement",
                                        "com.byd.appstartmanagement.frame.AppStartManagement"
                                    )
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            }.isSuccess
                            if (!opened) {
                                runCatching {
                                    val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                        data = android.net.Uri.parse("package:${context.packageName}")
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(fallback)
                                }
                                Toast.makeText(
                                    context,
                                    openSettingsError,
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accentBlue,
                            contentColor = colors.onAccent,
                        )
                    ) {
                        Text(stringResource(R.string.welcome_autostart_open_settings_button), color = colors.onAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (state.isLoading) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    CircularProgressIndicator(color = colors.accentGreen)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(state.importStatus ?: stringResource(R.string.welcome_loading_default), color = colors.textSecondary, fontSize = 14.sp)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { viewModel.prevStep() },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            stringResource(R.string.welcome_back_button),
                            color = colors.textSecondary,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    OutlinedButton(
                        onClick = { viewModel.startBydMate(openAssistantSetup = false) },
                        shape = RoundedCornerShape(12.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            stringResource(R.string.welcome_finish_done),
                            color = colors.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = { viewModel.startBydMate(openAssistantSetup = true) },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accentGreen,
                            contentColor = colors.onAccent,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text(
                            stringResource(R.string.welcome_setup_assistant),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    val colors = BydTheme.colors
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurface)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(title, color = colors.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun WelcomeTextField(label: String, value: String, onValueChange: (String) -> Unit) {
    val colors = BydTheme.colors
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = colors.textPrimary,
            unfocusedTextColor = colors.textPrimary,
            focusedBorderColor = colors.accentGreen,
            unfocusedBorderColor = colors.cardBorder,
            focusedLabelColor = colors.accentGreen,
            unfocusedLabelColor = colors.textSecondary,
            cursorColor = colors.accentGreen
        )
    )
}

@Composable
private fun WelcomeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = BydTheme.colors
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontSize = 13.sp) },
        shape = RoundedCornerShape(8.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = colors.accentGreen,
            selectedLabelColor = colors.onAccent,
            containerColor = colors.cardSurfaceElevated,
            labelColor = colors.textSecondary
        ),
        border = FilterChipDefaults.filterChipBorder(
            borderColor = Color.Transparent,
            selectedBorderColor = Color.Transparent,
            enabled = true,
            selected = selected
        )
    )
}
