package com.bydmate.app.ui.components

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent

/**
 * Material3 [AlertDialog] that follows the in-app text size: the dialog window re-provides
 * LocalDensity, so every slot re-applies the setting via [ScaledDialogContent].
 */
@Composable
fun AppAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    icon: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    shape: Shape = RoundedCornerShape(14.dp),
    containerColor: Color = BydTheme.colors.cardSurface,
    iconContentColor: Color = BydTheme.colors.textSecondary,
    titleContentColor: Color = BydTheme.colors.textPrimary,
    textContentColor: Color = BydTheme.colors.textSecondary,
    tonalElevation: Dp = AlertDialogDefaults.TonalElevation,
    properties: DialogProperties = DialogProperties(),
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = { ScaledDialogContent(confirmButton) },
        modifier = modifier,
        dismissButton = dismissButton?.let { slot -> { ScaledDialogContent(slot) } },
        icon = icon?.let { slot -> { ScaledDialogContent(slot) } },
        title = title?.let { slot -> { ScaledDialogContent(slot) } },
        text = text?.let { slot -> { ScaledDialogContent(slot) } },
        shape = shape,
        containerColor = containerColor,
        iconContentColor = iconContentColor,
        titleContentColor = titleContentColor,
        textContentColor = textContentColor,
        tonalElevation = tonalElevation,
        properties = properties,
    )
}
