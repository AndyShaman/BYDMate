package com.bydmate.app.ui.settings

import android.content.Context
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.cluster.SteeringWheelKeyService
import com.bydmate.app.data.autoservice.AdbVerdict
import com.bydmate.app.data.autoservice.AdbVerdictMonitor
import com.bydmate.app.data.car.CarVisualCatalog
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.headunit.CpuStatSnapshot
import com.bydmate.app.data.headunit.HeadUnitMonitorRepository
import com.bydmate.app.data.headunit.HuMetricsSnapshot
import com.bydmate.app.data.headunit.HuMonitorSource
import com.bydmate.app.data.headunit.HuProcessInfo
import com.bydmate.app.data.headunit.HuProcessSort
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.data.local.dao.RuleDao
import com.bydmate.app.data.nativestack.VehicleKindMonitor
import com.bydmate.app.data.vehicle.HelperBootstrap
import com.bydmate.app.data.vehicle.HelperClient
import com.bydmate.app.diagnostics.LogRecorder
import com.bydmate.app.diagnostics.SupportSummaryBuilder
import com.bydmate.app.diagnostics.SupportSummaryInput
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.keypage.LogDownloadEndReason
import com.bydmate.app.keypage.LogDownloadServer
import com.bydmate.app.media.MediaSessionGrant
import com.bydmate.app.media.MediaSessionListenerService
import com.bydmate.app.service.TrackingService
import com.bydmate.app.ui.widget.WidgetPreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/** UI state for the ephemeral QR log-download dialog. */
data class LogDownloadSessionState(
    val visible: Boolean = false,
    val filePath: String? = null,
    val fileName: String = "",
    val url: String? = null,
    val noWifi: Boolean = false,
    val fileMissing: Boolean = false,
    val startFailed: Boolean = false,
    val endedReason: LogDownloadEndReason? = null,
)

/** Metadata of the most recent recorded diagnostic log discovered on storage. */
data class LatestLogFile(
    val path: String,
    val name: String,
    val sizeKb: Long,
)

/**
 * Lightweight ViewModel for Settings -> Status & Monitor:
 * 1. Read-only head-unit resource monitor (CPU/RAM/temp/top processes, polled from UI STARTED scope).
 * 2. Ephemeral single-download QR server for recorded diagnostic logs ([LogDownloadServer]).
 * 3. PII-free technical support summary builder ([SupportSummaryBuilder]).
 */
@HiltViewModel
@Suppress("LongParameterList") // Hilt-injected read-only status dependencies
class StatusMonitorViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val huMonitorRepository: HeadUnitMonitorRepository,
    private val lanAddressSource: CarLanAddressSource,
    private val localePreferences: LocalePreferences,
    private val backgroundStore: DashboardBackgroundStore,
    private val ruleDao: RuleDao,
    private val vehicleKindMonitor: VehicleKindMonitor,
    private val adbVerdictMonitor: AdbVerdictMonitor,
    private val helperClient: HelperClient,
    private val helperBootstrap: HelperBootstrap,
) : ViewModel() {

    private val _huSnapshot = MutableStateFlow<HuMetricsSnapshot?>(null)
    val huSnapshot: StateFlow<HuMetricsSnapshot?> = _huSnapshot.asStateFlow()

    private val _processSort = MutableStateFlow(HuProcessSort.CPU)
    val processSort: StateFlow<HuProcessSort> = _processSort.asStateFlow()

    private val _latestRecordedLog = MutableStateFlow<LatestLogFile?>(null)
    val latestRecordedLog: StateFlow<LatestLogFile?> = _latestRecordedLog.asStateFlow()

    private val downloadController = LogDownloadSessionController(lanAddressSource)
    val logDownload: StateFlow<LogDownloadSessionState> = downloadController.state

    private val _repairTick = MutableStateFlow(0)
    val repairTick: StateFlow<Int> = _repairTick.asStateFlow()

    private var prevCpu: CpuStatSnapshot? = null
    private var lastTopProcs: List<HuProcessInfo> = emptyList()
    private var pollTick: Int = 0
    private var latestLogScanJob: Job? = null
    private val latestLogScanSeq = AtomicLong(0L)
    private val latestLogPublishLock = Any()

    /** Polls one read-only HU snapshot. Top processes refresh every 2nd tick (5 s at 2.5 s cadence). */
    suspend fun pollHuOnce() {
        val includeTop = pollTick % TOP_PROCS_EVERY_N_TICKS == 0
        pollTick++
        val (rawSnapshot, nextCpu) = huMonitorRepository.pollSnapshot(
            prevCpu = prevCpu,
            includeTopProcs = includeTop,
        )
        prevCpu = nextCpu
        val effectiveSnapshot = when {
            rawSnapshot.source != HuMonitorSource.HELPER_DAEMON -> {
                lastTopProcs = emptyList()
                rawSnapshot
            }
            includeTop -> {
                lastTopProcs = rawSnapshot.topProcesses
                rawSnapshot
            }
            else -> rawSnapshot.copy(topProcesses = lastTopProcs)
        }
        _huSnapshot.value = effectiveSnapshot
    }

    /** Updates the head-unit process list sort order. */
    fun setProcessSort(sort: HuProcessSort) {
        _processSort.value = sort
    }

    /** Discovers the newest non-empty diagnostic log file on storage off the main thread. */
    fun refreshLatestRecordedLog() {
        val mySeq = latestLogScanSeq.incrementAndGet()
        latestLogScanJob?.cancel()
        latestLogScanJob = viewModelScope.launch(Dispatchers.IO) {
            val latest = LogRecorder.findLatestLogFile(LogRecorder.candidateDirs(appContext))
            val mapped = latest?.let { file ->
                LatestLogFile(
                    path = file.absolutePath,
                    name = file.name,
                    sizeKb = file.length() / BYTES_PER_KIB,
                )
            }
            synchronized(latestLogPublishLock) {
                if (latestLogScanSeq.get() == mySeq) {
                    _latestRecordedLog.value = mapped
                }
            }
        }
    }

    /** Starts an ephemeral QR download session for [logPath], stopping any prior session first. */
    fun startLogDownload(logPath: String) {
        downloadController.start(logPath, viewModelScope)
    }

    /** Stops the active QR log download server and closes the dialog. */
    fun stopLogDownload() {
        downloadController.stop(hideDialog = true)
    }

    /** Attempts to re-enable Accessibility and Notification Listener bindings via the ADB helper. */
    fun repairA11yAndNotifications() {
        viewModelScope.launch(Dispatchers.IO) {
            if (helperBootstrap.ensureRunning()) {
                helperClient.enableAccessibilityService()
                MediaSessionGrant.ensureGranted(helperClient)
            }
            _repairTick.update { it + 1 }
        }
    }

    /** Builds a strictly PII-free support summary string ready to copy to clipboard. */
    suspend fun buildSupportSummary(appVersion: String, autostartRecorded: Boolean): String =
        withContext(Dispatchers.IO) {
            val widgetPrefs = WidgetPreferences(appContext)
            val widgetReady = widgetPrefs.isEnabled() && AndroidSettings.canDrawOverlays(appContext)
            val activeRules = runCatching { ruleDao.getEnabled().size }.getOrDefault(0)
            val deviceLabel = listOf(Build.MANUFACTURER, Build.MODEL)
                .filter { !it.isNullOrBlank() }
                .joinToString(" ")
                .ifBlank { "Android" }

            val input = SupportSummaryInput(
                appVersion = appVersion,
                androidRelease = Build.VERSION.RELEASE ?: "?",
                sdkInt = Build.VERSION.SDK_INT,
                deviceLabel = deviceLabel,
                vehicleModelLabel = CarVisualCatalog.modelLabelForAutoType(
                    backgroundStore.state.value.detectedAutoType,
                ),
                vehicleKindLabel = vehicleKindMonitor.kind.value.name,
                themeModeKey = localePreferences.getThemeMode().key,
                widgetModeKey = widgetPrefs.getVisibilityMode().key,
                adbStatusLabel = adbVerdictMonitor.verdict.value?.name ?: "UNKNOWN",
                serviceStatuses = mapOf(
                    "tracking" to TrackingService.isRunning.value,
                    "vehicle_data" to (TrackingService.isRunning.value && TrackingService.vehicleDataConnected.value),
                    "adb_helper" to (adbVerdictMonitor.verdict.value == AdbVerdict.OK),
                    "autostart" to autostartRecorded,
                    "widget" to widgetReady,
                    "a11y" to SteeringWheelKeyService.isConnected,
                    "notifications" to MediaSessionListenerService.isConnected,
                ),
                activeRulesCount = activeRules,
                language = localePreferences.getLanguage() ?: "ru",
                fontScale = localePreferences.getFontScale(),
            )
            SupportSummaryBuilder.build(input)
        }

    override fun onCleared() {
        downloadController.stop(hideDialog = false)
    }

    companion object {
        const val HU_POLL_INTERVAL_MS = 2_500L
        private const val TOP_PROCS_EVERY_N_TICKS = 2
        private const val BYTES_PER_KIB = 1024L
    }
}

private class LogDownloadSessionController(
    private val lanAddressSource: CarLanAddressSource,
) {
    private val _state = MutableStateFlow(LogDownloadSessionState())
    val state: StateFlow<LogDownloadSessionState> = _state.asStateFlow()

    private val serverLock = Any()
    private var activeServer: LogDownloadServer? = null
    private val sessionGen = AtomicLong(0L)

    fun start(logPath: String, scope: kotlinx.coroutines.CoroutineScope) {
        val gen = stop(hideDialog = false)
        val file = File(logPath)
        if (!file.isFile || !file.canRead()) {
            updateIfCurrent(gen) {
                LogDownloadSessionState(
                    visible = true,
                    filePath = logPath,
                    fileName = file.name,
                    fileMissing = true,
                )
            }
            return
        }

        val accepted = synchronized(serverLock) {
            if (sessionGen.get() != gen) {
                false
            } else {
                _state.value = LogDownloadSessionState(
                    visible = true,
                    filePath = logPath,
                    fileName = file.name,
                )
                true
            }
        }
        if (accepted) {
            launchServer(scope = scope, file = file, logPath = logPath, gen = gen)
        }
    }

    fun stop(hideDialog: Boolean): Long {
        val (gen, toStop) = synchronized(serverLock) {
            val nextGen = sessionGen.incrementAndGet()
            val prev = activeServer
            activeServer = null
            if (hideDialog) {
                _state.value = LogDownloadSessionState(visible = false)
            }
            nextGen to prev
        }
        toStop?.stop()
        return gen
    }

    private fun launchServer(
        scope: kotlinx.coroutines.CoroutineScope,
        file: File,
        logPath: String,
        gen: Long,
    ) {
        scope.launch(Dispatchers.IO) {
            val ip = lanAddressSource.current()?.trim()?.takeIf { it.isNotEmpty() }
            if (ip == null) {
                updateIfCurrent(gen) {
                    LogDownloadSessionState(
                        visible = true,
                        filePath = logPath,
                        fileName = file.name,
                        noWifi = true,
                    )
                }
                return@launch
            }
            if (synchronized(serverLock) { sessionGen.get() != gen }) return@launch

            val server = LogDownloadServer(
                file = file,
                onEnded = { reason -> handleServerEnded(gen, reason) },
                bindHost = ip,
            )
            val boundPort = runCatching { server.start() }.getOrNull()
            if (boundPort == null) {
                updateIfCurrent(gen) {
                    it.copy(
                        url = null,
                        noWifi = false,
                        fileMissing = false,
                        startFailed = true,
                        endedReason = null,
                    )
                }
                return@launch
            }

            val url = server.buildUrl(ip, boundPort)
            val adopted = synchronized(serverLock) {
                if (sessionGen.get() == gen && server.isRunning) {
                    activeServer = server
                    _state.update {
                        it.copy(
                            visible = true,
                            url = url,
                            noWifi = false,
                            fileMissing = false,
                            startFailed = false,
                            endedReason = null,
                        )
                    }
                    true
                } else {
                    false
                }
            }
            if (!adopted) {
                server.stop()
            }
        }
    }

    private fun handleServerEnded(gen: Long, reason: LogDownloadEndReason) {
        synchronized(serverLock) {
            if (sessionGen.get() != gen) return
            activeServer = null
            _state.update { current ->
                if (current.visible) current.copy(url = null, endedReason = reason)
                else current
            }
        }
    }

    private fun updateIfCurrent(
        gen: Long,
        transform: (LogDownloadSessionState) -> LogDownloadSessionState,
    ) {
        synchronized(serverLock) {
            if (sessionGen.get() == gen) {
                _state.update(transform)
            }
        }
    }
}
