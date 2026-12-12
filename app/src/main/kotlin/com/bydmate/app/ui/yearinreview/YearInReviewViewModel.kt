package com.bydmate.app.ui.yearinreview

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.R
import com.bydmate.app.data.backup.TelegramBackupSink
import com.bydmate.app.data.nativestack.VehicleKind
import com.bydmate.app.data.repository.SettingsRepository
import com.bydmate.app.domain.yearinreview.YearInReviewExporter
import com.bydmate.app.domain.yearinreview.YearInReviewLoaded
import com.bydmate.app.domain.yearinreview.YearInReviewRepository
import com.bydmate.app.domain.yearinreview.YearInReviewSummary
import com.bydmate.app.keypage.CarLanAddressSource
import com.bydmate.app.keypage.ImagePreviewCopy
import com.bydmate.app.keypage.LogDownloadEndReason
import com.bydmate.app.keypage.LogDownloadMode
import com.bydmate.app.keypage.LogDownloadServer
import com.bydmate.app.util.appLocalizedContext
import com.bydmate.app.voice.AgentPersona
import com.bydmate.app.voice.SeasonalPersonaUnlock
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/** UI state for the ephemeral QR local-Wi-Fi share dialog of the Year-in-Review card. */
data class YearInReviewQrState(
    val visible: Boolean = false,
    val url: String? = null,
    val noWifi: Boolean = false,
    val startFailed: Boolean = false,
    val endedReason: LogDownloadEndReason? = null,
)

/** Full UI state for the 2026 Year-in-Review preview and share screen. */
data class YearInReviewUiState(
    val loading: Boolean = true,
    val loadFailed: Boolean = false,
    val hasData: Boolean = false,
    val summary: YearInReviewSummary? = null,
    val defaultModelName: String = "",
    val previewBitmap: Bitmap? = null,
    val telegramConfigured: Boolean = false,
    val sendingTelegram: Boolean = false,
    val savingLocal: Boolean = false,
    val statusMessage: String? = null,
    val qrSession: YearInReviewQrState = YearInReviewQrState(),
    val showPersonaUnlockCelebration: Boolean = false,
    val selectedHolidayPersona: AgentPersona? = null,
)

/**
 * Coordinates loading 2026 Year-in-Review data, off-main-thread Canvas rendering,
 * and three share channels: ephemeral Wi-Fi QR preview server, Telegram photo send, and local Downloads export.
 */
@HiltViewModel
class YearInReviewViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val repository: YearInReviewRepository,
    private val exporter: YearInReviewExporter,
    private val settingsRepository: SettingsRepository,
    private val telegramBackupSink: TelegramBackupSink,
    private val lanAddressSource: CarLanAddressSource,
) : ViewModel() {

    private val _uiState = MutableStateFlow(YearInReviewUiState())
    val uiState: StateFlow<YearInReviewUiState> = _uiState.asStateFlow()

    private val renderSession = CardRenderSession()
    private var loaded: YearInReviewLoaded? = null
    private var loadedVehicleKind: VehicleKind? = null
    private var loadJob: Job? = null
    private val pendingUnlockJingle = AtomicBoolean(false)

    /** One-shot gate consumed by the celebration overlay so recomposition never replays the jingle. */
    val consumeUnlockJingle: () -> Boolean = { pendingUnlockJingle.compareAndSet(true, false) }

    private val qrController = YearInReviewQrController(
        exporter = exporter,
        lanAddressSource = lanAddressSource,
        previewCopyProvider = { buildLocalizedImagePreviewCopy(appContext) },
        updateQrState = { transform ->
            _uiState.update { current -> current.copy(qrSession = transform(current.qrSession)) }
        },
    )

    init {
        loadInitial()
        viewModelScope.launch {
            repository.vehicleKind.collect { kind ->
                if (loadedVehicleKind == VehicleKind.UNKNOWN && kind != VehicleKind.UNKNOWN) {
                    loadInitial()
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught") // guard initial Room load + Canvas render against unexpected failures/OOM
    private fun loadInitial() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val kindBeforeLoad = repository.vehicleKind.value
            try {
                val data = withContext(Dispatchers.IO) { repository.load2026() }
                loaded = data
                loadedVehicleKind = kindBeforeLoad
                if (data.summary.tripCount <= 0) {
                    renderSession.clear()
                    _uiState.update {
                        it.copy(
                            loading = false,
                            loadFailed = false,
                            hasData = false,
                            summary = data.summary,
                            defaultModelName = data.defaultModelName,
                            telegramConfigured = data.telegramConfigured,
                            previewBitmap = null,
                        )
                    }
                } else {
                    renderSession.renderAndPublish(appContext, data) { bmp -> publishLoadedCard(data, bmp) }
                }
                if (kindBeforeLoad == VehicleKind.UNKNOWN && repository.vehicleKind.value != VehicleKind.UNKNOWN) {
                    loadInitial()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        loading = false,
                        loadFailed = true,
                        hasData = false,
                        previewBitmap = null,
                        statusMessage = appContext.appLocalizedContext().getString(R.string.yir_load_error),
                    )
                }
            } catch (_: OutOfMemoryError) {
                _uiState.update {
                    it.copy(
                        loading = false,
                        loadFailed = true,
                        hasData = false,
                        previewBitmap = null,
                        statusMessage = appContext.appLocalizedContext().getString(R.string.yir_load_error),
                    )
                }
            }
        }
    }

    /** Starts an ephemeral local-Wi-Fi image preview server and shows the QR dialog. */
    fun openQrShare() {
        qrController.open(
            scope = viewModelScope,
            snapshotProvider = {
                renderSession.ensureExportSnapshot(appContext, loaded) { data, bmp -> publishLoadedCard(data, bmp) }
            },
        )
    }

    /** Stops any active QR share server, hides the QR dialog, and unlocks holiday personas on first share. */
    fun closeQrShare(allowCelebration: Boolean = true) {
        val stopResult = qrController.stop(hideDialog = true)
        if (!stopResult.activeSessionSucceeded) return
        if (allowCelebration) {
            if (SeasonalPersonaUnlock.unlockIfFirstTime(appContext)) {
                pendingUnlockJingle.set(true)
                _uiState.update { it.copy(showPersonaUnlockCelebration = true) }
            }
        } else {
            SeasonalPersonaUnlock.markUnlockedOnly(appContext)
        }
    }

    /** Sends the rendered Year-in-Review card PNG to the user's configured Telegram bot chat. */
    @Suppress("TooGenericExceptionCaught") // ensure sendingTelegram always resets on any failure
    fun sendToTelegram() {
        if (_uiState.value.sendingTelegram) return
        _uiState.update { it.copy(sendingTelegram = true, statusMessage = null) }
        viewModelScope.launch {
            try {
                val snapshot = renderSession.ensureExportSnapshot(appContext, loaded) { data, bmp ->
                    publishLoadedCard(data, bmp)
                }
                val (unlockedNow, message) = if (snapshot == null) {
                    false to appContext.appLocalizedContext().getString(R.string.yir_tg_error)
                } else {
                    val fileName = YearInReviewExporter.buildFileName(snapshot.modelName)
                    withContext(Dispatchers.IO) {
                        val (sentOk, msg) = deliverCardToTelegram(
                            context = appContext,
                            settingsRepository = settingsRepository,
                            exporter = exporter,
                            telegramBackupSink = telegramBackupSink,
                            bytes = snapshot.pngBytes,
                            fileName = fileName,
                        )
                        val unlocked = sentOk && SeasonalPersonaUnlock.unlockIfFirstTime(appContext)
                        unlocked to msg
                    }
                }
                if (unlockedNow) pendingUnlockJingle.set(true)
                _uiState.update {
                    it.copy(
                        statusMessage = message,
                        showPersonaUnlockCelebration = it.showPersonaUnlockCelebration || unlockedNow,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(statusMessage = appContext.appLocalizedContext().getString(R.string.yir_tg_error))
                }
            } catch (_: OutOfMemoryError) {
                _uiState.update {
                    it.copy(statusMessage = appContext.appLocalizedContext().getString(R.string.yir_tg_error))
                }
            } finally {
                _uiState.update { it.copy(sendingTelegram = false) }
            }
        }
    }

    /** Saves the rendered Year-in-Review card PNG into the device Downloads directory. */
    @Suppress("TooGenericExceptionCaught") // ensure savingLocal always resets on any failure
    fun saveLocally() {
        if (_uiState.value.savingLocal) return
        _uiState.update { it.copy(savingLocal = true, statusMessage = null) }
        viewModelScope.launch {
            try {
                val snapshot = renderSession.ensureExportSnapshot(appContext, loaded) { data, bmp ->
                    publishLoadedCard(data, bmp)
                }
                val localized = appContext.appLocalizedContext()
                val (unlockedNow, message) = if (snapshot == null) {
                    false to localized.getString(R.string.yir_save_error)
                } else {
                    val fileName = YearInReviewExporter.buildFileName(snapshot.modelName)
                    withContext(Dispatchers.IO) {
                        val result = exporter.saveToDownloads(snapshot.pngBytes, fileName)
                        result.fold(
                            onSuccess = { path ->
                                val unlocked = SeasonalPersonaUnlock.unlockIfFirstTime(appContext)
                                unlocked to localized.getString(R.string.yir_saved_toast, path)
                            },
                            onFailure = { false to localized.getString(R.string.yir_save_error) },
                        )
                    }
                }
                if (unlockedNow) pendingUnlockJingle.set(true)
                _uiState.update {
                    it.copy(
                        statusMessage = message,
                        showPersonaUnlockCelebration = it.showPersonaUnlockCelebration || unlockedNow,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(statusMessage = appContext.appLocalizedContext().getString(R.string.yir_save_error))
                }
            } catch (_: OutOfMemoryError) {
                _uiState.update {
                    it.copy(statusMessage = appContext.appLocalizedContext().getString(R.string.yir_save_error))
                }
            } finally {
                _uiState.update { it.copy(savingLocal = false) }
            }
        }
    }

    /** Activates one of the unlocked holiday personas directly from the celebration modal. */
    fun selectHolidayPersona(persona: AgentPersona) {
        SeasonalPersonaUnlock.setActivePersona(appContext, persona)
        _uiState.update { it.copy(selectedHolidayPersona = persona) }
    }

    /** Closes the holiday persona unlock celebration overlay. */
    fun dismissPersonaUnlockCelebration() {
        _uiState.update { it.copy(showPersonaUnlockCelebration = false) }
    }

    /** Clears the inline status banner message. */
    fun dismissStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    override fun onCleared() {
        qrController.stop(hideDialog = false)
    }

    private fun publishLoadedCard(data: YearInReviewLoaded, bitmap: Bitmap) {
        _uiState.update {
            it.copy(
                loading = false,
                loadFailed = false,
                hasData = true,
                summary = data.summary,
                defaultModelName = data.defaultModelName,
                telegramConfigured = data.telegramConfigured,
                previewBitmap = bitmap,
            )
        }
    }
}

private class CardRenderSession {
    private val renderGen = AtomicLong(0L)
    private val renderMutex = Mutex()
    private var latestSnapshot: CardExportSnapshot? = null

    suspend fun clear() {
        renderMutex.withLock { latestSnapshot = null }
    }

    suspend fun renderAndPublish(
        context: Context,
        data: YearInReviewLoaded,
        onPublished: (Bitmap) -> Unit,
    ) {
        val gen = renderGen.incrementAndGet()
        renderMutex.withLock {
            publishLocked(context, data, gen, onPublished)
        }
    }

    suspend fun ensureExportSnapshot(
        context: Context,
        data: YearInReviewLoaded?,
        onPublished: (YearInReviewLoaded, Bitmap) -> Unit,
    ): CardExportSnapshot? = renderMutex.withLock {
        val cached = latestSnapshot
        if (cached != null) return@withLock cached
        if (data == null || data.summary.tripCount <= 0) return@withLock null
        val gen = renderGen.incrementAndGet()
        publishLocked(context, data, gen) { bmp -> onPublished(data, bmp) }?.snapshot
    }

    private suspend fun publishLocked(
        context: Context,
        data: YearInReviewLoaded,
        expectedGen: Long,
        onPublished: (Bitmap) -> Unit,
    ): RenderedCard? {
        if (renderGen.get() != expectedGen) return null
        val rendered = renderCardOffMain(context, data)
        if (renderGen.get() != expectedGen) {
            rendered.bitmap.recycle()
            return null
        }
        latestSnapshot = rendered.snapshot
        onPublished(rendered.bitmap)
        return rendered
    }
}

private const val TELEGRAM_CAPTION = "BYDMate 2026 · bydmate.app"

private fun buildLocalizedImagePreviewCopy(context: Context): ImagePreviewCopy {
    val localized = context.appLocalizedContext()
    val langTag = runCatching {
        localized.resources.configuration.locales[0]?.language?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: "ru"
    return ImagePreviewCopy(
        title = localized.getString(R.string.yir_screen_title),
        saveButtonLabel = localized.getString(R.string.yir_qr_page_save_btn),
        saveHint = localized.getString(R.string.yir_qr_page_hint),
        langTag = langTag,
    )
}

private fun cleanupIsolatedShareFile(file: File) {
    runCatching {
        val parent = file.parentFile
        if (
            parent != null &&
            parent.name.startsWith(YearInReviewExporter.SHARE_SESSION_PREFIX) &&
            parent.parentFile?.name == YearInReviewExporter.SHARE_CACHE_DIR
        ) {
            parent.deleteRecursively()
        } else {
            file.delete()
        }
    }
}

private suspend fun renderCardOffMain(
    context: Context,
    data: YearInReviewLoaded,
): RenderedCard = withContext(Dispatchers.Default) {
    val bitmap = YearInReviewCardRenderer.renderBitmap(
        context = context,
        summary = data.summary,
        visual = data.visual,
        defaultModelName = data.defaultModelName,
        detectedAutoType = data.detectedAutoType,
    )
    var published = false
    try {
        val pngBytes = YearInReviewCardRenderer.encodePng(bitmap)
        RenderedCard(
            bitmap = bitmap,
            snapshot = CardExportSnapshot(pngBytes = pngBytes, modelName = data.defaultModelName),
        ).also { published = true }
    } finally {
        if (!published) bitmap.recycle()
    }
}

@Suppress("LongParameterList") // flat Telegram delivery collaborators
private suspend fun deliverCardToTelegram(
    context: Context,
    settingsRepository: SettingsRepository,
    exporter: YearInReviewExporter,
    telegramBackupSink: TelegramBackupSink,
    bytes: ByteArray,
    fileName: String,
): Pair<Boolean, String> {
    val localized = context.appLocalizedContext()
    val config = settingsRepository.getTgBackupConfig()
    val chatId = config.chatId
    if (!config.configured || chatId == null) {
        return false to localized.getString(R.string.yir_action_telegram_unconfigured)
    }
    val file = runCatching { exporter.writeShareCachePng(bytes, fileName) }.getOrNull()
        ?: return false to localized.getString(R.string.yir_tg_error)
    return try {
        val result = telegramBackupSink.sendPhoto(config.token, chatId, file, TELEGRAM_CAPTION)
        if (result.isSuccess) {
            true to localized.getString(R.string.yir_tg_sent_toast)
        } else {
            false to localized.getString(R.string.yir_tg_error)
        }
    } finally {
        cleanupIsolatedShareFile(file)
    }
}

private class CardExportSnapshot(
    val pngBytes: ByteArray,
    val modelName: String,
)

private class RenderedCard(
    val bitmap: Bitmap,
    val snapshot: CardExportSnapshot,
)

private data class QrStopResult(
    val nextGen: Long,
    val activeSessionSucceeded: Boolean,
)

private class YearInReviewQrController(
    private val exporter: YearInReviewExporter,
    private val lanAddressSource: CarLanAddressSource,
    private val previewCopyProvider: () -> ImagePreviewCopy,
    private val updateQrState: ((YearInReviewQrState) -> YearInReviewQrState) -> Unit,
) {
    private val serverLock = Any()
    private var activeServer: LogDownloadServer? = null
    private val qrGen = AtomicLong(0L)
    private var succeededGen: Long = -1L

    fun open(scope: CoroutineScope, snapshotProvider: suspend () -> CardExportSnapshot?) {
        val gen = stop(hideDialog = false).nextGen
        val accepted = synchronized(serverLock) {
            if (qrGen.get() != gen) {
                false
            } else {
                updateQrState { YearInReviewQrState(visible = true) }
                true
            }
        }
        if (!accepted) return

        scope.launch(Dispatchers.IO) {
            startServerSafe(gen = gen, snapshotProvider = snapshotProvider)
        }
    }

    fun stop(hideDialog: Boolean): QrStopResult {
        val (result, toStop) = synchronized(serverLock) {
            val currentGen = qrGen.get()
            val activeSucceeded = succeededGen == currentGen
            succeededGen = -1L
            val nextGen = qrGen.incrementAndGet()
            val prev = activeServer
            activeServer = null
            if (hideDialog) {
                updateQrState { YearInReviewQrState(visible = false) }
            }
            QrStopResult(nextGen = nextGen, activeSessionSucceeded = activeSucceeded) to prev
        }
        toStop?.stop()
        return result
    }

    @Suppress("TooGenericExceptionCaught") // guard render flush and ephemeral server bind against failures/OOM
    private suspend fun startServerSafe(gen: Long, snapshotProvider: suspend () -> CardExportSnapshot?) {
        try {
            startServer(gen = gen, snapshotProvider = snapshotProvider)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            updateIfCurrent(gen) { YearInReviewQrState(visible = true, startFailed = true) }
        } catch (_: OutOfMemoryError) {
            updateIfCurrent(gen) { YearInReviewQrState(visible = true, startFailed = true) }
        }
    }

    private suspend fun startServer(gen: Long, snapshotProvider: suspend () -> CardExportSnapshot?) {
        val ip = lanAddressSource.current()?.trim()?.takeIf { it.isNotEmpty() }
        if (ip == null) {
            updateIfCurrent(gen) { YearInReviewQrState(visible = true, noWifi = true) }
            return
        }

        val snapshot = snapshotProvider()
        if (snapshot == null) {
            updateIfCurrent(gen) { YearInReviewQrState(visible = true, startFailed = true) }
            return
        }

        val fileName = YearInReviewExporter.buildFileName(snapshot.modelName)
        val file = runCatching { exporter.writeShareCachePng(snapshot.pngBytes, fileName) }.getOrNull()
        if (file == null) {
            updateIfCurrent(gen) { YearInReviewQrState(visible = true, startFailed = true) }
            return
        }

        if (synchronized(serverLock) { qrGen.get() != gen }) {
            cleanupIsolatedShareFile(file)
            return
        }

        val server = LogDownloadServer(
            file = file,
            onEnded = { reason ->
                cleanupIsolatedShareFile(file)
                handleEnded(gen, reason)
            },
            bindHost = ip,
            mode = LogDownloadMode.IMAGE_PREVIEW_PAGE,
            imagePreviewCopy = previewCopyProvider(),
        )
        val boundPort = runCatching { server.start() }.getOrNull()
        if (boundPort == null) {
            cleanupIsolatedShareFile(file)
            updateIfCurrent(gen) { YearInReviewQrState(visible = true, startFailed = true) }
            return
        }

        val url = server.buildUrl(ip, boundPort)
        val adopted = synchronized(serverLock) {
            if (qrGen.get() == gen && server.isRunning) {
                activeServer = server
                succeededGen = gen
                updateQrState { YearInReviewQrState(visible = true, url = url) }
                true
            } else {
                false
            }
        }
        if (!adopted) {
            server.stop()
        }
    }

    private fun handleEnded(gen: Long, reason: LogDownloadEndReason) {
        synchronized(serverLock) {
            if (qrGen.get() != gen) return
            activeServer = null
            updateQrState { current ->
                if (current.visible) current.copy(url = null, endedReason = reason)
                else current
            }
        }
    }

    private fun updateIfCurrent(
        gen: Long,
        transform: (YearInReviewQrState) -> YearInReviewQrState,
    ) {
        synchronized(serverLock) {
            if (qrGen.get() == gen) {
                updateQrState(transform)
            }
        }
    }
}
