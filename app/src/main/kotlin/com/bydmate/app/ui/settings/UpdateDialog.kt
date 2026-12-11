package com.bydmate.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.bydmate.app.R
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.theme.ScaledDialogContent

sealed class UpdateState {
    data object Idle : UpdateState()
    data object Checking : UpdateState()
    data object UpToDate : UpdateState()
    data class Available(val version: String, val notes: String) : UpdateState()
    data class Downloading(val version: String, val progress: String) : UpdateState()
    data class Error(val message: String) : UpdateState()
}

@Composable
fun UpdateDialog(
    currentVersion: String,
    state: UpdateState,
    onCheck: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = BydTheme.colors
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        ScaledDialogContent {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() }
                    ) { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
                    modifier = Modifier
                        .fillMaxWidth(0.62f)
                        .widthIn(max = 680.dp)
                        .heightIn(max = 520.dp)
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() }
                        ) { /* absorb */ }
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        BydModalHeader(
                            title = stringResource(R.string.settings_update_dialog_title),
                            subtitle = stringResource(R.string.settings_update_current_version, currentVersion),
                            onClose = onDismiss,
                        )

                        Column(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            when (state) {
                                is UpdateState.Idle -> Unit
                                is UpdateState.Checking -> {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        CircularProgressIndicator(color = colors.accentBlue, modifier = Modifier.padding(8.dp))
                                        Text(stringResource(R.string.settings_update_checking), color = colors.textSecondary, fontSize = 14.sp)
                                    }
                                }
                                is UpdateState.UpToDate -> {
                                    Text(
                                        stringResource(R.string.settings_update_up_to_date),
                                        color = colors.accentGreen,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                                is UpdateState.Available -> {
                                    Text(
                                        stringResource(R.string.settings_update_available_version, state.version),
                                        color = colors.accentGreen,
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    if (state.notes.isNotBlank()) {
                                        Text(stringResource(R.string.settings_update_whats_new_label), color = colors.textSecondary, fontSize = 13.sp)
                                        // Release notes body stays as-is (user-facing Russian plain text from GitHub)
                                        Text(state.notes, color = colors.textPrimary, fontSize = 13.sp)
                                    }
                                }
                                is UpdateState.Downloading -> {
                                    Text(
                                        stringResource(R.string.settings_update_downloading, state.version),
                                        color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium
                                    )
                                    Text(state.progress, color = colors.accentBlue, fontSize = 14.sp)
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth(),
                                        color = colors.accentBlue,
                                        trackColor = colors.cardSurfaceElevated
                                    )
                                }
                                is UpdateState.Error -> {
                                    Text(stringResource(R.string.settings_update_error, state.message), color = colors.socRed, fontSize = 13.sp)
                                }
                            }
                        }

                        // Keep action buttons outside the scroll container so they stay reachable at fontScale = 1.3.
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            when (state) {
                                is UpdateState.Idle -> {
                                    Button(
                                        onClick = onCheck,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                        shape = RoundedCornerShape(8.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.accentBlue,
                                            contentColor = colors.onAccent,
                                        )
                                    ) {
                                        Text(stringResource(R.string.settings_update_check_now_button), color = colors.onAccent)
                                    }
                                }
                                is UpdateState.Available -> {
                                    Button(
                                        onClick = onCheck,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                        shape = RoundedCornerShape(8.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.accentGreen,
                                            contentColor = colors.onAccent,
                                        )
                                    ) {
                                        Text(
                                            stringResource(R.string.settings_update_install_button),
                                            color = colors.onAccent,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                                is UpdateState.Error -> {
                                    Button(
                                        onClick = onCheck,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                        shape = RoundedCornerShape(8.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = colors.accentBlue,
                                            contentColor = colors.onAccent,
                                        )
                                    ) {
                                        Text(stringResource(R.string.settings_update_retry_button), color = colors.onAccent)
                                    }
                                }
                                is UpdateState.Checking, is UpdateState.UpToDate, is UpdateState.Downloading -> Unit
                            }

                            OutlinedButton(
                                onClick = onDismiss,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(stringResource(R.string.settings_update_close_button), color = colors.textSecondary)
                            }
                        }
                    }
                }
            }
        }
    }
}
