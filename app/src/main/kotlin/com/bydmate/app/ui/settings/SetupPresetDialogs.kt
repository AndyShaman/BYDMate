package com.bydmate.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.setup.SetupChange
import com.bydmate.app.data.setup.SetupPresetCodec
import com.bydmate.app.data.setup.SetupPreview
import com.bydmate.app.data.setup.SetupSection
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.theme.AccentGreen
import com.bydmate.app.ui.theme.AccentOrange
import com.bydmate.app.ui.theme.CardBorder
import com.bydmate.app.ui.theme.CardSurfaceElevated
import com.bydmate.app.ui.theme.NavyDark
import com.bydmate.app.ui.theme.SocRed
import com.bydmate.app.ui.theme.TextMuted
import com.bydmate.app.ui.theme.TextPrimary
import com.bydmate.app.ui.theme.TextSecondary
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

/** Prompt for the preset name before exporting `bydmate_setup_*.json` to Download. */
@Composable
internal fun SavePresetNameDialog(
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("BYDMate") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardSurfaceElevated,
        title = { Text(stringResource(R.string.settings_preset_name_title), color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { raw ->
                        name = raw.replace('\n', ' ').take(SetupPresetCodec.MAX_NAME_CHARS)
                    },
                    label = { Text(stringResource(R.string.settings_preset_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedBorderColor = AccentGreen,
                        unfocusedBorderColor = CardBorder,
                        focusedLabelColor = AccentGreen,
                        unfocusedLabelColor = TextSecondary,
                        cursorColor = AccentGreen,
                    ),
                )
                Text(
                    stringResource(R.string.settings_preset_save_note),
                    color = TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name.trim().ifBlank { "BYDMate" }) }) {
                Text(stringResource(R.string.settings_config_save_button), color = PrimaryColor)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_cancel_button), color = TextSecondary)
            }
        },
    )
}

/** Confirmation shown after exporting a preset: file name in Download, privacy note, and Share. */
@Composable
internal fun SavedPresetDialog(
    file: File,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardSurfaceElevated,
        title = { Text(stringResource(R.string.settings_preset_saved_title), color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.settings_preset_saved_file, file.name),
                    color = TextPrimary,
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    stringResource(R.string.settings_preset_save_note),
                    color = TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_backup_close), color = PrimaryColor)
            }
        },
        dismissButton = {
            TextButton(onClick = onShare) {
                Text(stringResource(R.string.settings_backup_share), color = TextSecondary)
            }
        },
    )
}

/** Import step 1: `bydmate_setup_*.json` files in Download, newest first, with inline parse errors. */
@Composable
internal fun PresetPickerDialog(
    files: List<File>,
    error: String?,
    onPick: (File) -> Unit,
    onDismiss: () -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val dateFormat = remember(locale) { SimpleDateFormat("d MMM HH:mm", locale) }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardSurfaceElevated,
        title = { Text(stringResource(R.string.settings_preset_pick_title), color = TextPrimary) },
        text = {
            Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (files.isEmpty()) {
                    Text(
                        stringResource(R.string.settings_preset_pick_empty),
                        color = TextSecondary,
                        fontSize = 14.sp,
                    )
                }
                files.forEach { file ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(file) }
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                    ) {
                        Text(
                            file.name,
                            color = TextPrimary,
                            fontSize = 14.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            dateFormat.format(Date(file.lastModified())),
                            color = TextSecondary,
                            fontSize = 13.sp,
                        )
                    }
                }
                if (error != null) {
                    Text(
                        error,
                        color = SocRed,
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_backup_close), color = TextSecondary)
            }
        },
    )
}

/** Import step 2: precomputed diff grouped by section, warnings, and owner confirmation to apply. */
@Composable
internal fun PresetPreviewDialog(
    preview: SetupPreview,
    busy: Boolean,
    onApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val grouped = remember(preview) {
        val bySection = preview.applicableChanges.groupBy { it.field.section }
        SetupSection.entries.mapNotNull { section ->
            bySection[section]?.takeIf { it.isNotEmpty() }?.let { section to it }
        }
    }
    val title = preview.preset.name.ifBlank {
        stringResource(R.string.settings_preset_preview_title_fallback)
    }
    val canApply = preview.applicableChanges.isNotEmpty() && !busy

    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = CardSurfaceElevated,
        title = { Text(title, color = TextPrimary) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (preview.applicableChanges.isEmpty()) {
                        stringResource(R.string.settings_preset_preview_nothing)
                    } else {
                        stringResource(
                            R.string.settings_preset_preview_summary,
                            preview.applicableChanges.size,
                            preview.unchangedCount,
                        )
                    },
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                )

                if (preview.warnings.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                drawLine(
                                    AccentOrange,
                                    Offset(0f, 0f),
                                    Offset(0f, size.height),
                                    strokeWidth = 3.dp.toPx(),
                                )
                            }
                            .padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            stringResource(R.string.settings_preset_preview_warnings_title),
                            color = AccentOrange,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        preview.warnings.forEach { warning ->
                            Text(
                                "• ${SetupPresetLabels.formatWarning(context, warning)}",
                                color = AccentOrange,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                            )
                        }
                    }
                }

                grouped.forEach { (section, changes) ->
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            stringResource(SetupPresetLabels.sectionTitleRes(section)),
                            color = PrimaryColor,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        changes.forEach { change ->
                            PresetChangeRow(change = change)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onApply,
                enabled = canApply,
                colors = ButtonDefaults.textButtonColors(
                    containerColor = if (canApply) AccentGreen else CardBorder,
                    contentColor = if (canApply) NavyDark else TextMuted,
                ),
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    stringResource(R.string.settings_preset_preview_apply_button),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text(stringResource(R.string.settings_cancel_button), color = TextSecondary)
            }
        },
    )
}

@Composable
private fun PresetChangeRow(change: SetupChange) {
    val context = LocalContext.current
    val beforeText = remember(change, context) {
        SetupPresetLabels.formatValue(context, change.field, change.before)
    }
    val afterText = remember(change, context) {
        SetupPresetLabels.formatValue(context, change.field, change.after)
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(
            stringResource(SetupPresetLabels.fieldTitleRes(change.field)),
            color = TextPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(beforeText, color = TextSecondary, fontSize = 13.sp)
            Text("→", color = TextMuted, fontSize = 13.sp)
            Text(afterText, color = AccentGreen, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
}
