package com.bydmate.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydmate.app.R
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.ui.theme.BydColors
import com.bydmate.app.ui.theme.BydTheme

/** Short verdict line for the Dashboard header and the Settings ADB card. Empty for [AdbVerdict.OK]. */
@Composable
internal fun adbVerdictText(v: AdbVerdict): String = when (v) {
    AdbVerdict.NOT_ENABLED -> stringResource(R.string.adb_verdict_not_enabled)
    AdbVerdict.OFF_AFTER_REBOOT -> stringResource(R.string.adb_verdict_off_after_reboot)
    AdbVerdict.NO_ACCESS -> stringResource(R.string.adb_verdict_no_access)
    AdbVerdict.HELPER_DOWN -> stringResource(R.string.adb_verdict_helper_down)
    AdbVerdict.OK -> ""
}

/** «ADB не включён» is red; the other verdicts are yellow like the other header lines. */
internal fun adbVerdictColor(v: AdbVerdict, colors: BydColors): Color =
    if (v == AdbVerdict.NOT_ENABLED) colors.socRed else colors.socYellow

@Composable
@ReadOnlyComposable
internal fun adbVerdictColor(v: AdbVerdict): Color = adbVerdictColor(v, BydTheme.colors)

/** The primary button of [AdbVerdictDialog]. */
internal enum class AdbDialogAction { CHECK, ENABLE_RESTORE, OPEN_DIAGNOSTICS }

/**
 * Which primary button a verdict gets; null for [AdbVerdict.OK]. Restore is only offered where it
 * is off and can actually run: on Android 10 there is no wireless debugging behind it.
 */
internal fun adbDialogPrimaryAction(
    verdict: AdbVerdict,
    restoreEnabled: Boolean,
    restoreSupported: Boolean,
): AdbDialogAction? = when (verdict) {
    AdbVerdict.NOT_ENABLED, AdbVerdict.NO_ACCESS -> AdbDialogAction.CHECK
    AdbVerdict.OFF_AFTER_REBOOT ->
        if (restoreEnabled || !restoreSupported) AdbDialogAction.CHECK
        else AdbDialogAction.ENABLE_RESTORE
    AdbVerdict.HELPER_DOWN -> AdbDialogAction.OPEN_DIAGNOSTICS
    AdbVerdict.OK -> null
}

/**
 * Body string for [AdbVerdict.OFF_AFTER_REBOOT]: on Android 10 restore is not possible at all,
 * so the body must not claim BYDMate can turn ADB back on by itself.
 */
internal fun adbDialogOffAfterRebootBody(restoreSupported: Boolean): Int =
    if (restoreSupported) R.string.adb_dialog_off_after_reboot_body
    else R.string.adb_dialog_off_after_reboot_body_unsupported

/**
 * Explanation + one action for a verdict, opened by a tap on the verdict line.
 * [onOpenDiagnostics] null hides the primary button of [AdbVerdict.HELPER_DOWN] (already in Settings).
 */
@Composable
internal fun AdbVerdictDialog(
    verdict: AdbVerdict,
    restoreEnabled: Boolean,
    restoreSupported: Boolean,
    onCheck: () -> Unit,
    onEnableRestore: () -> Unit,
    onOpenDiagnostics: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    if (verdict == AdbVerdict.OK) return
    val colors = BydTheme.colors
    val (titleRes, bodyRes) = when (verdict) {
        AdbVerdict.NOT_ENABLED -> R.string.adb_dialog_not_enabled_title to R.string.adb_dialog_not_enabled_body
        AdbVerdict.OFF_AFTER_REBOOT ->
            R.string.adb_dialog_off_after_reboot_title to adbDialogOffAfterRebootBody(restoreSupported)
        AdbVerdict.NO_ACCESS -> R.string.adb_dialog_no_access_title to R.string.adb_dialog_no_access_body
        else -> R.string.adb_dialog_helper_down_title to R.string.adb_dialog_helper_down_body
    }
    // Primary button: label + action, or null when there is nothing to offer.
    val primary: Pair<Int, () -> Unit>? = when (adbDialogPrimaryAction(verdict, restoreEnabled, restoreSupported)) {
        AdbDialogAction.CHECK -> R.string.adb_dialog_check to onCheck
        AdbDialogAction.ENABLE_RESTORE -> R.string.adb_dialog_enable_restore to onEnableRestore
        AdbDialogAction.OPEN_DIAGNOSTICS -> onOpenDiagnostics?.let { R.string.adb_dialog_open_diagnostics to it }
        null -> null
    }
    CardDetailDialog(
        title = null,
        borderColor = adbVerdictColor(verdict, colors),
        onDismiss = onDismiss,
    ) {
        Text(stringResource(titleRes), color = colors.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text(stringResource(bodyRes), color = colors.textSecondary, fontSize = 13.sp)
        if (verdict == AdbVerdict.NOT_ENABLED) {
            AdbEnableSteps()
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
        ) {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, colors.cardBorder),
            ) {
                Text(stringResource(R.string.adb_dialog_close), color = colors.textSecondary, fontSize = 13.sp)
            }
            primary?.let { (labelRes, action) ->
                Button(
                    onClick = { action(); onDismiss() },
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accentBlue,
                        contentColor = colors.onAccent,
                    ),
                ) {
                    Text(stringResource(labelRes), color = colors.onAccent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/** The «how to enable ADB» steps, shared by the dialog and the welcome wizard. */
@Composable
internal fun AdbEnableSteps() {
    val colors = BydTheme.colors
    listOf(R.string.adb_enable_step_1, R.string.adb_enable_step_2).forEach {
        Text(stringResource(it), color = colors.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}
