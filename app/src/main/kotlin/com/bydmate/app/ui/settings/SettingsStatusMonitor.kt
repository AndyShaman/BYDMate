package com.bydmate.app.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.bydmate.app.R
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.headunit.HuMetricsParser
import com.bydmate.app.data.headunit.HuMetricsSnapshot
import com.bydmate.app.data.headunit.HuMonitorSource
import com.bydmate.app.data.headunit.HuProcessInfo
import com.bydmate.app.data.headunit.HuProcessSort
import com.bydmate.app.keypage.LogDownloadEndReason
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.components.AppAlertDialog
import com.bydmate.app.ui.components.BydModalHeader
import com.bydmate.app.ui.components.BydSecondaryButton
import com.bydmate.app.ui.components.QrCode
import com.bydmate.app.ui.openOverlayPermissionOrToast
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.ui.widget.WidgetPreferences
import com.bydmate.app.util.AutostartScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

private enum class TrafficTone { OK, WARN, OFF }

private const val MAX_VISIBLE_PROCESS_ROWS = 6
private const val PROCESS_LIST_HEIGHT_DP = 228
private const val MIB_PER_GIB = 1024.0
private const val COMPACT_GB_THRESHOLD = 10.0
private val ProcessCpuColWidth = 68.dp
private val ProcessRamColWidth = 76.dp
private val ProcessSelfBadgeMinWidth = 380.dp
private val TrafficThreeColMinWidth = 680.dp

private data class TrafficCardSpec(
    val title: String,
    val statusText: String,
    val tone: TrafficTone,
    val actionLabel: String? = null,
    val onClick: (() -> Unit)? = null,
)

/**
 * Settings -> Status & Monitor (Variant 1a):
 * 6-service compact 3x2 traffic light cards, read-only HU monitor scoped strictly to STARTED lifecycle,
 * PII-free support summary copy, QR log download dialog, diagnostics, and ADB/car system controls.
 */
@Composable
internal fun StatusMonitorSection(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    onOpenWidgetSettings: () -> Unit,
    statusVm: StatusMonitorViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val huSnapshot by statusVm.huSnapshot.collectAsStateWithLifecycle()
    val processSort by statusVm.processSort.collectAsStateWithLifecycle()
    val latestRecordedLog by statusVm.latestRecordedLog.collectAsStateWithLifecycle()
    val logDownload by statusVm.logDownload.collectAsStateWithLifecycle()
    val repairTick by statusVm.repairTick.collectAsStateWithLifecycle()
    val adbVerdict by viewModel.adbVerdict.collectAsStateWithLifecycle()
    val adbChecking by viewModel.adbChecking.collectAsStateWithLifecycle()
    val isTrackingRunning by TrackingService.isRunning.collectAsStateWithLifecycle()
    val vehicleDataConnected by TrackingService.vehicleDataConnected.collectAsStateWithLifecycle()

    // Re-read non-Flow system states (overlay permission, a11y/notif bindings) on resume.
    var resumeEpoch by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeEpoch++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(state.isRecordingLogs, state.lastLogPath, resumeEpoch) {
        statusVm.refreshLatestRecordedLog()
    }
    val qrLogPath = state.lastLogPath ?: latestRecordedLog?.path

    // Strictly STARTED-scoped read-only HU monitor loop: stops automatically in background.
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                statusVm.pollHuOnce()
                delay(StatusMonitorViewModel.HU_POLL_INTERVAL_MS)
            }
        }
    }

    // Stop ephemeral QR download server when leaving this screen.
    DisposableEffect(statusVm) {
        onDispose { statusVm.stopLogDownload() }
    }

    if (logDownload.visible) {
        LogDownloadQrDialog(
            session = logDownload,
            onRefresh = { logDownload.filePath?.let(statusVm::startLogDownload) },
            onDismiss = { statusVm.stopLogDownload() },
        )
    }

    ServiceTrafficLightCard(
        resumeEpoch = resumeEpoch,
        repairTick = repairTick,
        isTrackingRunning = isTrackingRunning,
        vehicleDataConnected = vehicleDataConnected,
        adbVerdict = adbVerdict,
        adbChecking = adbChecking,
        autostartRecorded = state.lastBootInfo != null,
        onStartTracking = { TrackingService.start(context, "settings_status") },
        onRecheckAdb = { viewModel.recheckAdb() },
        onOpenAutostart = { AutostartScreen.open(context) },
        onOpenWidgetSettings = onOpenWidgetSettings,
        onRepairA11yNotif = { statusVm.repairA11yAndNotifications() },
    )

    HeadUnitMonitorCard(
        snapshot = huSnapshot,
        sort = processSort,
        onSortChange = statusVm::setProcessSort,
    )

    SupportAndDiagnosticsCard(
        state = state,
        viewModel = viewModel,
        qrLogPath = qrLogPath,
        onCopySupportSummary = {
            scope.launch {
                val summary = statusVm.buildSupportSummary(
                    appVersion = state.appVersion,
                    autostartRecorded = state.lastBootInfo != null,
                )
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("BYDMate support summary", summary))
                Toast.makeText(
                    context,
                    context.getString(R.string.settings_support_summary_copied),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        },
        onOpenQrLogDownload = {
            qrLogPath?.let(statusVm::startLogDownload)
        },
    )

    CarSystemAdbBlocks(state = state, viewModel = viewModel)
}

@Composable
private fun ServiceTrafficLightCard(
    resumeEpoch: Int,
    repairTick: Int,
    isTrackingRunning: Boolean,
    vehicleDataConnected: Boolean,
    adbVerdict: AdbVerdict?,
    adbChecking: Boolean,
    autostartRecorded: Boolean,
    onStartTracking: () -> Unit,
    onRecheckAdb: () -> Unit,
    onOpenAutostart: () -> Unit,
    onOpenWidgetSettings: () -> Unit,
    onRepairA11yNotif: () -> Unit,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    val widgetPrefs = remember(context) { WidgetPreferences(context) }
    val widgetEnabledFlow = remember(widgetPrefs) { widgetPrefs.enabledFlow() }
    val widgetEnabled by widgetEnabledFlow.collectAsStateWithLifecycle(initialValue = widgetPrefs.isEnabled())
    val canDrawOverlays = remember(resumeEpoch, repairTick, widgetEnabled) { AndroidSettings.canDrawOverlays(context) }
    val a11yConnected by SteeringWheelKeyService.connected.collectAsStateWithLifecycle()
    val notifConnected by MediaSessionListenerService.connected.collectAsStateWithLifecycle()

    val dataOk = isTrackingRunning && vehicleDataConnected
    val adbOk = !adbChecking && adbVerdict == AdbVerdict.OK
    val adbStatus = when {
        adbChecking -> stringResource(R.string.adb_verdict_checking)
        adbOk -> stringResource(R.string.settings_status_connected)
        else -> stringResource(R.string.settings_status_off)
    }
    val widgetTone = when {
        widgetEnabled && canDrawOverlays -> TrafficTone.OK
        widgetEnabled && !canDrawOverlays -> TrafficTone.WARN
        else -> TrafficTone.OFF
    }
    val widgetStatus = when {
        widgetEnabled && canDrawOverlays -> stringResource(R.string.settings_status_on)
        widgetEnabled && !canDrawOverlays -> stringResource(R.string.settings_status_needs_permission)
        else -> stringResource(R.string.settings_status_off)
    }
    val a11yNotifOk = a11yConnected && notifConnected
    val a11yNotifPartial = a11yConnected || notifConnected

    val specs = listOf(
        TrafficCardSpec(
            title = stringResource(R.string.settings_status_srv_tracking),
            statusText = stringResource(
                if (isTrackingRunning) R.string.settings_status_on else R.string.settings_status_off,
            ),
            tone = if (isTrackingRunning) TrafficTone.OK else TrafficTone.WARN,
            actionLabel = if (!isTrackingRunning) stringResource(R.string.settings_status_action_start) else null,
            onClick = if (!isTrackingRunning) onStartTracking else null,
        ),
        TrafficCardSpec(
            title = stringResource(R.string.settings_status_srv_vehicle_data),
            statusText = stringResource(
                if (dataOk) R.string.settings_status_connected else R.string.settings_status_disconnected,
            ),
            tone = if (dataOk) TrafficTone.OK else TrafficTone.WARN,
        ),
        TrafficCardSpec(
            title = stringResource(R.string.settings_status_srv_adb),
            statusText = adbStatus,
            tone = if (adbOk) TrafficTone.OK else TrafficTone.WARN,
            actionLabel = if (!adbOk && !adbChecking) stringResource(R.string.settings_status_action_check) else null,
            onClick = if (!adbOk && !adbChecking) onRecheckAdb else null,
        ),
        TrafficCardSpec(
            title = stringResource(R.string.settings_status_srv_autostart),
            statusText = stringResource(
                if (autostartRecorded) R.string.settings_status_on else R.string.settings_autostart_not_recorded,
            ),
            tone = if (autostartRecorded) TrafficTone.OK else TrafficTone.WARN,
            actionLabel = stringResource(R.string.settings_status_action_open),
            onClick = onOpenAutostart,
        ),
        TrafficCardSpec(
            title = stringResource(R.string.settings_status_srv_widget),
            statusText = widgetStatus,
            tone = widgetTone,
            actionLabel = stringResource(
                if (widgetEnabled && !canDrawOverlays) {
                    R.string.settings_status_action_allow
                } else {
                    R.string.settings_status_action_configure
                },
            ),
            onClick = {
                if (widgetEnabled && !canDrawOverlays) {
                    context.openOverlayPermissionOrToast()
                } else {
                    onOpenWidgetSettings()
                }
            },
        ),
        TrafficCardSpec(
            title = stringResource(R.string.settings_status_srv_a11y_notif),
            statusText = stringResource(
                if (a11yNotifOk) R.string.settings_status_connected
                else if (a11yNotifPartial) R.string.settings_status_on
                else R.string.settings_status_off,
            ),
            tone = when {
                a11yNotifOk -> TrafficTone.OK
                a11yNotifPartial -> TrafficTone.WARN
                else -> TrafficTone.OFF
            },
            actionLabel = if (!a11yNotifOk && adbOk) stringResource(R.string.settings_status_action_repair) else null,
            onClick = if (!a11yNotifOk && adbOk) onRepairA11yNotif else null,
        ),
    )
    val okCount = specs.count { it.tone == TrafficTone.OK }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(modifier = Modifier.weight(1f)) {
            SectionHeader(text = stringResource(R.string.settings_status_services_header))
        }
        Text(
            text = stringResource(R.string.settings_status_all_ok_summary, okCount, specs.size),
            color = if (okCount == specs.size) colors.accentGreen else colors.textSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
        )
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val rows = if (maxWidth >= TrafficThreeColMinWidth) specs.chunked(3) else specs.chunked(2)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            rows.forEach { rowSpecs ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowSpecs.forEach { spec ->
                        TrafficCard(
                            spec = spec,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TrafficCard(
    spec: TrafficCardSpec,
    modifier: Modifier = Modifier,
) {
    val colors = BydTheme.colors
    val dotColor: Color = when (spec.tone) {
        TrafficTone.OK -> colors.accentGreen
        TrafficTone.WARN -> colors.accentOrange
        TrafficTone.OFF -> colors.textMuted
    }
    val statusColor: Color = when (spec.tone) {
        TrafficTone.OK -> colors.accentGreen
        TrafficTone.WARN -> colors.accentOrange
        TrafficTone.OFF -> colors.textSecondary
    }
    val borderColor = if (spec.tone == TrafficTone.WARN) {
        colors.accentOrange.copy(alpha = 0.45f)
    } else {
        colors.cardBorder
    }
    val shape = RoundedCornerShape(10.dp)
    val baseModifier = modifier
        .heightIn(min = 48.dp)
        .clip(shape)
    val cardModifier = if (spec.onClick != null) {
        baseModifier
            .semantics(mergeDescendants = true) { role = Role.Button }
            .clickable(
                role = Role.Button,
                onClickLabel = spec.actionLabel,
                onClick = spec.onClick,
            )
    } else {
        baseModifier
    }

    Surface(
        shape = shape,
        color = colors.cardSurfaceElevated,
        border = BorderStroke(1.dp, borderColor),
        modifier = cardModifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 11.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = spec.title,
                    color = colors.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (spec.onClick != null) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = colors.textMuted,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Text(
                text = spec.statusText,
                color = statusColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 15.dp),
            )
        }
    }
}

@Composable
private fun HeadUnitMonitorCard(
    snapshot: HuMetricsSnapshot?,
    sort: HuProcessSort,
    onSortChange: (HuProcessSort) -> Unit,
) {
    val colors = BydTheme.colors
    val context = LocalContext.current
    SectionHeader(text = stringResource(R.string.settings_hu_monitor_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (snapshot == null) {
                Text(
                    text = stringResource(R.string.settings_hu_loading),
                    color = colors.textSecondary,
                    fontSize = 14.sp,
                )
                return@Column
            }

            if (snapshot.source == HuMonitorSource.LOCAL_DEGRADED) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.socYellowBg,
                    border = BorderStroke(1.dp, colors.socYellowBorder),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = null,
                            tint = colors.socYellow,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = stringResource(R.string.settings_hu_degraded_banner),
                            color = colors.textPrimary,
                            fontSize = 13.sp,
                            lineHeight = 18.sp,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HuMetricTile(
                    label = stringResource(R.string.settings_hu_cpu_label),
                    value = snapshot.cpuPercent?.let { "$it%" } ?: "—",
                    subtitle = stringResource(R.string.settings_hu_cpu_sub),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                val thermalLabel = thermalStatusLabel(snapshot.thermalStatus)
                HuMetricTile(
                    label = stringResource(R.string.settings_hu_temp_label),
                    value = snapshot.cpuTempC?.let { String.format(Locale.US, "%.1f°C", it) }
                        ?: thermalLabel,
                    subtitle = if (snapshot.cpuTempC != null) thermalLabel else null,
                    subtitleColor = if (snapshot.thermalStatus == PowerManager.THERMAL_STATUS_NONE) {
                        colors.accentGreen
                    } else {
                        colors.textSecondary
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                val formatGbNumber = { mb: Long ->
                    val gb = mb / MIB_PER_GIB
                    if (gb >= COMPACT_GB_THRESHOLD) {
                        String.format(Locale.US, "%.0f", gb)
                    } else {
                        String.format(Locale.US, "%.1f", gb)
                    }
                }
                val storageValue = if (snapshot.storageTotalMb > 0L) {
                    stringResource(R.string.settings_hu_gb_value, formatGbNumber(snapshot.storageFreeMb))
                } else {
                    "—"
                }
                val storageSubtitle = if (snapshot.storageTotalMb > 0L) {
                    stringResource(
                        R.string.settings_hu_storage_free_of,
                        stringResource(R.string.settings_hu_gb_value, formatGbNumber(snapshot.storageTotalMb)),
                        snapshot.storageUsedPercent,
                    )
                } else {
                    null
                }
                HuMetricTile(
                    label = stringResource(R.string.settings_hu_storage_label),
                    value = storageValue,
                    subtitle = storageSubtitle,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.settings_hu_ram_label),
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                    )
                    Text(
                        text = stringResource(
                            R.string.settings_hu_ram_value,
                            snapshot.memUsedMb,
                            snapshot.memTotalMb,
                            snapshot.memUsedPercent,
                        ),
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        color = colors.textPrimary,
                    )
                }
                LinearProgressIndicator(
                    progress = { (snapshot.memUsedPercent / 100f).coerceIn(0f, 1f) },
                    color = when {
                        snapshot.memUsedPercent >= 85 -> colors.socRed
                        snapshot.memUsedPercent >= 70 -> colors.accentOrange
                        else -> colors.accentGreen
                    },
                    trackColor = colors.barTrack,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                )
            }

            val displayProcesses = remember(snapshot.topProcesses, snapshot.appPssMb, sort, context.packageName) {
                HuMetricsParser.prepareProcessList(
                    processes = snapshot.topProcesses,
                    appPackageName = context.packageName,
                    appDisplayLabel = "BYDMate",
                    appPssMb = snapshot.appPssMb,
                    appPid = android.os.Process.myPid(),
                    sortBy = sort,
                )
            }
            if (snapshot.source == HuMonitorSource.HELPER_DAEMON && displayProcesses.isNotEmpty()) {
                HuTopProcessesTable(
                    processes = displayProcesses,
                    sort = sort,
                    onSortChange = onSortChange,
                )
            }
        }
    }
}

@Composable
private fun HuMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    subtitleColor: Color = BydTheme.colors.textSecondary,
) {
    val colors = BydTheme.colors
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.cardSurface,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = modifier.heightIn(min = 64.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                color = colors.textMuted,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                color = colors.textPrimary,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = subtitleColor,
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun HuTopProcessesTable(
    processes: List<HuProcessInfo>,
    sort: HuProcessSort,
    onSortChange: (HuProcessSort) -> Unit,
) {
    val colors = BydTheme.colors
    val listState = rememberLazyListState()
    LaunchedEffect(sort) {
        listState.scrollToItem(0)
    }
    val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val listHeight = (PROCESS_LIST_HEIGHT_DP * fontScale).dp
    val tableNestedScroll = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset = if (consumed.y != 0f && available.y == 0f) Offset(0f, available.y) else Offset.Zero

            override suspend fun onPostFling(
                consumed: Velocity,
                available: Velocity,
            ): Velocity = if (consumed.y != 0f && available.y == 0f) Velocity(0f, available.y) else Velocity.Zero
        }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = colors.cardSurface,
        border = BorderStroke(1.dp, colors.cardBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val showSelfBadge = maxWidth >= ProcessSelfBadgeMinWidth
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "${stringResource(R.string.settings_hu_col_process)} (${processes.size})",
                        color = colors.textMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    val cpuSelected = sort == HuProcessSort.CPU
                    Box(
                        modifier = Modifier
                            .width(ProcessCpuColWidth)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .semantics {
                                role = Role.Button
                                selected = cpuSelected
                            }
                            .clickable(role = Role.Button) { onSortChange(HuProcessSort.CPU) }
                            .padding(vertical = 6.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (cpuSelected) colors.accentGreenBg else Color.Transparent)
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Text(
                            text = if (cpuSelected) {
                                "${stringResource(R.string.settings_hu_col_cpu)} ↓"
                            } else {
                                stringResource(R.string.settings_hu_col_cpu)
                            },
                            color = if (cpuSelected) colors.accentGreen else colors.textMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    val ramSelected = sort == HuProcessSort.RAM
                    Box(
                        modifier = Modifier
                            .width(ProcessRamColWidth)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .semantics {
                                role = Role.Button
                                selected = ramSelected
                            }
                            .clickable(role = Role.Button) { onSortChange(HuProcessSort.RAM) }
                            .padding(vertical = 6.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (ramSelected) colors.accentGreenBg else Color.Transparent)
                            .padding(horizontal = 4.dp),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        Text(
                            text = if (ramSelected) {
                                "${stringResource(R.string.settings_hu_col_ram)} ↓"
                            } else {
                                stringResource(R.string.settings_hu_col_ram)
                            },
                            color = if (ramSelected) colors.accentGreen else colors.textMuted,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                HorizontalDivider(color = colors.divider)
                val listModifier = if (processes.size > MAX_VISIBLE_PROCESS_ROWS) {
                    Modifier
                        .fillMaxWidth()
                        .height(listHeight)
                        .nestedScroll(tableNestedScroll)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = listHeight)
                }
                LazyColumn(state = listState, modifier = listModifier) {
                    itemsIndexed(
                        items = processes,
                        key = { _, proc -> "${proc.pid}:${proc.name}" },
                    ) { index, proc ->
                        HuProcessRow(proc = proc, sort = sort, showSelfBadge = showSelfBadge)
                        if (index < processes.lastIndex) {
                            HorizontalDivider(color = colors.divider)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HuProcessRow(
    proc: HuProcessInfo,
    sort: HuProcessSort,
    showSelfBadge: Boolean = true,
) {
    val colors = BydTheme.colors
    val rowBg = if (proc.isSelfApp) colors.accentGreenBg else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(rowBg)
            .heightIn(min = 36.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = proc.displayLabel,
                color = if (proc.isSelfApp) colors.accentGreen else colors.textPrimary,
                fontSize = 13.sp,
                fontWeight = if (proc.isSelfApp) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (proc.isSelfApp && showSelfBadge) {
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = colors.accentGreenBg,
                    border = BorderStroke(1.dp, colors.accentGreenBorder),
                ) {
                    Text(
                        text = stringResource(R.string.settings_hu_self_app_badge),
                        color = colors.accentGreen,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
        }
        val cpuSorted = sort == HuProcessSort.CPU
        Text(
            text = if (proc.isSyntheticFallback) "—" else String.format(Locale.US, "%.1f%%", proc.cpuPercent),
            style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
            color = when {
                proc.isSyntheticFallback -> colors.textMuted
                cpuSorted -> colors.textPrimary
                else -> colors.textSecondary
            },
            fontWeight = if (cpuSorted && !proc.isSyntheticFallback) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(ProcessCpuColWidth),
        )
        val ramSorted = sort == HuProcessSort.RAM
        Column(
            modifier = Modifier.width(ProcessRamColWidth),
            horizontalAlignment = Alignment.End,
        ) {
            Text(
                text = stringResource(R.string.settings_hu_mb_value, proc.rssMb),
                style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                color = if (ramSorted) colors.textPrimary else colors.textSecondary,
                fontWeight = if (ramSorted) FontWeight.SemiBold else FontWeight.Normal,
                textAlign = TextAlign.End,
                maxLines = 1,
                softWrap = false,
            )
            if (proc.isSyntheticFallback) {
                Text(
                    text = "PSS",
                    color = colors.textMuted,
                    fontSize = 9.sp,
                    lineHeight = 10.sp,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun thermalStatusLabel(status: Int): String = when (status) {
    PowerManager.THERMAL_STATUS_NONE -> stringResource(R.string.settings_hu_thermal_none)
    PowerManager.THERMAL_STATUS_LIGHT -> stringResource(R.string.settings_hu_thermal_light)
    PowerManager.THERMAL_STATUS_MODERATE -> stringResource(R.string.settings_hu_thermal_moderate)
    PowerManager.THERMAL_STATUS_SEVERE -> stringResource(R.string.settings_hu_thermal_severe)
    else -> stringResource(R.string.settings_hu_thermal_critical)
}

@Composable
private fun SupportAndDiagnosticsCard(
    state: SettingsUiState,
    viewModel: SettingsViewModel,
    qrLogPath: String?,
    onCopySupportSummary: () -> Unit,
    onOpenQrLogDownload: () -> Unit,
) {
    val colors = BydTheme.colors
    SectionHeader(text = stringResource(R.string.settings_diagnostics_header))
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = colors.cardSurfaceElevated),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.settings_support_summary_title),
                    color = colors.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = stringResource(R.string.settings_support_summary_desc),
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                )
                BydSecondaryButton(
                    text = stringResource(R.string.settings_support_summary_button),
                    icon = Icons.Outlined.ContentCopy,
                    onClick = onCopySupportSummary,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            SettingDivider()
            DiagnosticsRows(
                state = state,
                viewModel = viewModel,
                qrLogPath = qrLogPath,
                onOpenQrLogDownload = onOpenQrLogDownload,
            )
        }
    }
}

@Composable
private fun LogDownloadQrDialog(
    session: LogDownloadSessionState,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = BydTheme.colors
    AppAlertDialog(
        onDismissRequest = onDismiss,
        containerColor = colors.cardSurface,
        title = {
            BydModalHeader(
                title = stringResource(R.string.settings_log_qr_title),
                onClose = onDismiss,
            )
        },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                when {
                    session.fileMissing -> {
                        Text(
                            text = stringResource(R.string.settings_log_qr_file_missing),
                            color = colors.accentOrange,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                    session.startFailed -> {
                        Text(
                            text = stringResource(R.string.settings_log_qr_start_failed),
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
                            text = stringResource(R.string.settings_log_qr_no_wifi),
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
                        Text(
                            text = stringResource(reasonRes),
                            color = if (session.endedReason == LogDownloadEndReason.DOWNLOADED) {
                                colors.accentGreen
                            } else {
                                colors.textSecondary
                            },
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                    session.url != null -> {
                        Text(
                            text = stringResource(R.string.settings_log_qr_hint, session.fileName),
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
                        Text(
                            text = stringResource(R.string.settings_hu_loading),
                            color = colors.textSecondary,
                            fontSize = 14.sp,
                        )
                    }
                }
            }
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
