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
import com.bydmate.app.ui.theme.BydTheme
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

/** Prompt for the preset name before exporting `bydmate_setup_*.json` to Download. */
@Composable
internal fun SavePresetNameDialog(
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    var name by remember { mutableStateOf("BYDMate") }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurfaceElevated,
        title = { Text(stringResource(R.string.settings_preset_name_title), color = colors.textPrimary) },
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
                        focusedTextColor = colors.textPrimary,
                        unfocusedTextColor = colors.textPrimary,
                        focusedBorderColor = colors.accentGreen,
                        unfocusedBorderColor = colors.cardBorder,
                        focusedLabelColor = colors.accentGreen,
                        unfocusedLabelColor = colors.textSecondary,
                        cursorColor = colors.accentGreen,
                    ),
                )
                Text(
                    stringResource(R.string.settings_preset_save_note),
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name.trim().ifBlank { "BYDMate" }) },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.settings_config_save_button), color = colors.accentGreen)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.settings_cancel_button), color = colors.textSecondary)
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
    val colors = BydTheme.colors
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurfaceElevated,
        title = { Text(stringResource(R.string.settings_preset_saved_title), color = colors.textPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(R.string.settings_preset_saved_file, file.name),
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    stringResource(R.string.settings_preset_save_note),
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_backup_close), color = colors.accentGreen)
            }
        },
        dismissButton = {
            TextButton(onClick = onShare, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_backup_share), color = colors.textSecondary)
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
    val colors = BydTheme.colors
    val locale = LocalConfiguration.current.locales[0]
    val dateFormat = remember(locale) { SimpleDateFormat("d MMM HH:mm", locale) }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurfaceElevated,
        title = { Text(stringResource(R.string.settings_preset_pick_title), color = colors.textPrimary) },
        text = {
            Column(modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (files.isEmpty()) {
                    Text(
                        stringResource(R.string.settings_preset_pick_empty),
                        color = colors.textSecondary,
                        fontSize = 14.sp,
                    )
                }
                files.forEach { file ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { onPick(file) }
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            file.name,
                            color = colors.textPrimary,
                            fontSize = 14.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            dateFormat.format(Date(file.lastModified())),
                            color = colors.textSecondary,
                            fontSize = 13.sp,
                        )
                    }
                }
                if (error != null) {
                    Text(
                        error,
                        color = colors.socRed,
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_backup_close), color = colors.textSecondary)
            }
        },
    )
}

/** Import step 2: precomputed diff grouped by section, warnings, and owner confirmation to apply. */
@Composable
internal fun PresetPreviewDialog(
    preview: SetupPreview,
    onApply: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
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
    val canApply = preview.applicableChanges.isNotEmpty()

    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurfaceElevated,
        title = { Text(title, color = colors.textPrimary) },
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
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                )

                if (preview.warnings.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                drawLine(
                                    colors.accentOrange,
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
                            color = colors.accentOrange,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        preview.warnings.forEach { warning ->
                            Text(
                                "• ${SetupPresetLabels.formatWarning(context, warning)}",
                                color = colors.accentOrange,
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
                            color = colors.accentGreen,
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
                    containerColor = if (canApply) colors.accentGreen else colors.cardBorder,
                    contentColor = if (canApply) colors.onAccent else colors.textMuted,
                ),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    stringResource(R.string.settings_preset_preview_apply_button),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.settings_cancel_button), color = colors.textSecondary)
            }
        },
    )
}

@Composable
private fun PresetChangeRow(change: SetupChange) {
    val colors = BydTheme.colors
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
            color = colors.textPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(beforeText, color = colors.textSecondary, fontSize = 13.sp)
            Text("→", color = colors.textMuted, fontSize = 13.sp)
            Text(afterText, color = colors.accentGreen, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
}
