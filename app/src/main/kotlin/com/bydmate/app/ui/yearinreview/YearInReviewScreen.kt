package com.bydmate.app.ui.yearinreview

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.keypage.LogDownloadEndReason
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.components.BydBackButton
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.components.BydSecondaryButton
import com.bydmate.app.ui.components.QrCode
import com.bydmate.app.ui.theme.BydTheme

private const val LANDSCAPE_MIN_WIDTH_DP = 720
private const val CARD_ASPECT_RATIO = 9f / 16f

/**
 * Full-screen 2026 Year-in-Review card preview and export screen.
 * Displays the live 9:16 collectible card alongside three share actions
 * (local Wi-Fi QR, Telegram bot, and local Downloads export).
 */
@Composable
fun YearInReviewScreen(
    onBack: () -> Unit,
    viewModel: YearInReviewViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    val state by viewModel.uiState.collectAsStateWithLifecycle()

    DisposableEffect(Unit) {
        onDispose { viewModel.closeQrShare(allowCelebration = false) }
    }

    if (state.qrSession.visible) {
        YearInReviewQrDialog(
            session = state.qrSession,
            onRefresh = viewModel::openQrShare,
            onDismiss = viewModel::closeQrShare,
        )
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            YearInReviewHeader(onBack = onBack)
            Spacer(modifier = Modifier.height(12.dp))

            when {
                state.loading -> {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = colors.accentGreen)
                    }
                }
                state.loadFailed -> {
                    YearInReviewMessageCard(
                        message = state.statusMessage ?: stringResource(R.string.yir_load_error),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
                !state.hasData -> {
                    YearInReviewMessageCard(
                        message = stringResource(R.string.yir_empty_state),
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
                else -> {
                    YearInReviewContent(
                        state = state,
                        onOpenQrShare = viewModel::openQrShare,
                        onSendToTelegram = viewModel::sendToTelegram,
                        onSaveLocally = viewModel::saveLocally,
                        onDismissStatus = viewModel::dismissStatusMessage,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                }
            }
        }

        if (state.showPersonaUnlockCelebration) {
            HolidayPersonaUnlockOverlay(
                selectedPersona = state.selectedHolidayPersona,
                onSelectPersona = viewModel::selectHolidayPersona,
                onDismiss = viewModel::dismissPersonaUnlockCelebration,
                shouldPlayJingle = viewModel.consumeUnlockJingle,
            )
        }
    }
}

@Composable
private fun YearInReviewHeader(onBack: () -> Unit) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BydBackButton(onClick = onBack)
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = stringResource(R.string.yir_screen_title),
            color = colors.textPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun YearInReviewMessageCard(message: String, modifier: Modifier = Modifier) {
    val colors = BydTheme.colors
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = colors.cardSurface),
            border = BorderStroke(1.dp, colors.cardBorder),
            modifier = Modifier.widthIn(max = 460.dp),
        ) {
            Text(
                text = message,
                color = colors.textSecondary,
                fontSize = 15.sp,
                lineHeight = 22.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 22.dp),
            )
        }
    }
}

@Composable
private fun YearInReviewContent(
    state: YearInReviewUiState,
    onOpenQrShare: () -> Unit,
    onSendToTelegram: () -> Unit,
    onSaveLocally: () -> Unit,
    onDismissStatus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isLandscape = LocalConfiguration.current.screenWidthDp >= LANDSCAPE_MIN_WIDTH_DP
    if (isLandscape) {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BoxWithConstraints(
                modifier = Modifier.weight(0.46f).fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                val fitW = minOf(maxWidth, maxHeight * CARD_ASPECT_RATIO)
                val fitH = fitW / CARD_ASPECT_RATIO
                YearInReviewPreviewFrame(
                    bitmap = state.previewBitmap,
                    modifier = Modifier.size(width = fitW, height = fitH),
                )
            }
            Column(
                modifier = Modifier
                    .weight(0.54f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
            ) {
                YearInReviewControls(
                    state = state,
                    onOpenQrShare = onOpenQrShare,
                    onSendToTelegram = onSendToTelegram,
                    onSaveLocally = onSaveLocally,
                    onDismissStatus = onDismissStatus,
                )
            }
        }
    } else {
        Column(
            modifier = modifier.verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            YearInReviewPreviewFrame(
                bitmap = state.previewBitmap,
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .fillMaxWidth()
                    .aspectRatio(CARD_ASPECT_RATIO),
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                YearInReviewControls(
                    state = state,
                    onOpenQrShare = onOpenQrShare,
                    onSendToTelegram = onSendToTelegram,
                    onSaveLocally = onSaveLocally,
                    onDismissStatus = onDismissStatus,
                )
            }
        }
    }
}

@Composable
private fun YearInReviewPreviewFrame(
    bitmap: Bitmap?,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(18.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(shape)
            .background(colors.cardSurface)
            .border(1.dp, colors.cardBorder, shape),
    ) {
        if (bitmap != null) {
            val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
            Image(
                bitmap = imageBitmap,
                contentDescription = stringResource(R.string.yir_screen_title),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            CircularProgressIndicator(color = colors.accentGreen)
        }
    }
}

@Composable
private fun YearInReviewControls(
    state: YearInReviewUiState,
    onOpenQrShare: () -> Unit,
    onSendToTelegram: () -> Unit,
    onSaveLocally: () -> Unit,
    onDismissStatus: () -> Unit,
) {
    ShareActionTile(
        title = stringResource(R.string.yir_action_qr),
        subtitle = stringResource(R.string.yir_action_qr_sub),
        icon = Icons.Outlined.QrCode2,
        primary = true,
        enabled = state.previewBitmap != null,
        busy = false,
        onClick = onOpenQrShare,
    )

    ShareActionTile(
        title = stringResource(R.string.yir_action_telegram),
        subtitle = stringResource(
            if (state.telegramConfigured) {
                R.string.yir_action_telegram_sub
            } else {
                R.string.yir_action_telegram_unconfigured
            },
        ),
        icon = Icons.AutoMirrored.Outlined.Send,
        primary = false,
        enabled = state.telegramConfigured && !state.sendingTelegram && state.previewBitmap != null,
        busy = state.sendingTelegram,
        onClick = onSendToTelegram,
    )

    ShareActionTile(
        title = stringResource(R.string.yir_action_save),
        subtitle = stringResource(R.string.yir_action_save_sub),
        icon = Icons.Outlined.Download,
        primary = false,
        enabled = !state.savingLocal && state.previewBitmap != null,
        busy = state.savingLocal,
        onClick = onSaveLocally,
    )

    state.statusMessage?.let { message ->
        StatusMessageBanner(
            message = message,
            onDismiss = onDismissStatus,
        )
    }
}

@Composable
private fun ShareActionTile(
    title: String,
    subtitle: String,
    icon: ImageVector,
    primary: Boolean,
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
) {
    val colors = BydTheme.colors
    val shape = RoundedCornerShape(14.dp)
    val containerColor = if (primary) colors.accentGreen else colors.cardSurfaceElevated
    val titleColor = if (primary) colors.onAccent else colors.textPrimary
    val subtitleColor = if (primary) colors.onAccent.copy(alpha = 0.8f) else colors.textSecondary
    val iconTint = if (primary) colors.onAccent else colors.accentGreen
    val border = if (primary) null else BorderStroke(1.dp, colors.cardBorder)

    Surface(
        shape = shape,
        color = containerColor,
        border = border,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .alpha(if (enabled || busy) 1f else 0.5f)
            .clip(shape)
            .semantics(mergeDescendants = true) { role = Role.Button }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (busy) {
                CircularProgressIndicator(
                    color = iconTint,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(22.dp),
                )
            } else {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(24.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = titleColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    color = subtitleColor,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun StatusMessageBanner(
    message: String,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.accentGreenBg,
        border = BorderStroke(1.dp, colors.accentGreenBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = message,
                color = colors.textPrimary,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.donate_close_button),
                    tint = colors.textSecondary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun YearInReviewQrDialog(
    session: YearInReviewQrState,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurface,
        title = {
            BydModalHeader(
                title = stringResource(R.string.yir_qr_dialog_title),
                onClose = onDismiss,
            )
        },
        text = {
            YearInReviewQrDialogBody(session = session)
        },
        confirmButton = {
            val canRetry = session.startFailed || session.noWifi || session.endedReason != null
            if (session.url != null || canRetry) {
                BydSecondaryButton(
                    text = stringResource(R.string.settings_log_qr_refresh),
                    icon = Icons.Outlined.Refresh,
                    onClick = onRefresh,
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = stringResource(R.string.donate_close_button),
                    color = colors.accentGreen,
                )
            }
        },
    )
}

@Composable
private fun YearInReviewQrDialogBody(session: YearInReviewQrState) {
    val colors = BydTheme.colors
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState()),
    ) {
        when {
            session.startFailed -> {
                Text(
                    text = stringResource(R.string.yir_qr_start_failed),
                    color = colors.accentOrange,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
            }
            session.noWifi -> {
                Icon(
                    imageVector = Icons.Outlined.WifiOff,
                    contentDescription = null,
                    tint = colors.socYellow,
                    modifier = Modifier.size(32.dp),
                )
                Text(
                    text = stringResource(R.string.yir_qr_no_wifi),
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    textAlign = TextAlign.Center,
                )
            }
            session.endedReason != null -> {
                val reasonRes = when (session.endedReason) {
                    LogDownloadEndReason.DOWNLOADED -> R.string.settings_log_qr_downloaded
                    LogDownloadEndReason.TOO_MANY_WRONG -> R.string.settings_log_qr_blocked
                    LogDownloadEndReason.TIMEOUT,
                    LogDownloadEndReason.CLOSED,
                    -> R.string.settings_log_qr_timeout
                }
                val reasonColor: Color = if (session.endedReason == LogDownloadEndReason.DOWNLOADED) {
                    colors.accentGreen
                } else {
                    colors.textSecondary
                }
                Text(
                    text = stringResource(reasonRes),
                    color = reasonColor,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center,
                )
            }
            session.url != null -> {
                Text(
                    text = stringResource(R.string.yir_qr_dialog_hint),
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    textAlign = TextAlign.Center,
                )
                QrCode(
                    text = session.url,
                    modifier = Modifier
                        .size(220.dp)
                        .border(1.dp, colors.cardBorder, RoundedCornerShape(12.dp)),
                )
                Text(
                    text = session.url,
                    color = colors.textPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.cardSurfaceElevated, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
            else -> {
                CircularProgressIndicator(
                    color = colors.accentGreen,
                    modifier = Modifier.size(32.dp),
                )
            }
        }
    }
}
