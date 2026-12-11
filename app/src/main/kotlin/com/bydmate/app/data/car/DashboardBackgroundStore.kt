package com.bydmate.app.data.car

import android.content.Context
import android.net.Uri
import com.bydmate.app.data.dtc.CarAutoType
import com.bydmate.app.data.local.LocalePreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single source of truth for the dashboard car visual / custom background state.
 */
@Singleton
class DashboardBackgroundStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val localePreferences = LocalePreferences(context)
    private val stateLock = Any()
    private val photoGen = AtomicLong(0L)
    private var pendingImportGen: Long? = null
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state: MutableStateFlow<DashboardBgState> = MutableStateFlow(loadInitialState())
    val state: StateFlow<DashboardBgState> = _state.asStateFlow()

    init {
        storeScope.launch {
            CarAutoType.detected.collect { code ->
                if (code != null) {
                    onAutoTypeDetected(code)
                }
            }
        }
    }

    fun setAutoMode() {
        synchronized(stateLock) {
            photoGen.incrementAndGet()
            pendingImportGen = null
            localePreferences.setDashboardBgMode(DashboardBgMode.AUTO)
            _state.update { it.copy(mode = DashboardBgMode.AUTO) }
        }
    }

    fun setManualPreset(preset: CarPresetId) {
        synchronized(stateLock) {
            photoGen.incrementAndGet()
            pendingImportGen = null
            localePreferences.setDashboardBgPreset(preset)
            localePreferences.setDashboardBgMode(DashboardBgMode.PRESET)
            _state.update { it.copy(mode = DashboardBgMode.PRESET, manualPreset = preset) }
        }
    }

    fun setNoneMode() {
        synchronized(stateLock) {
            photoGen.incrementAndGet()
            pendingImportGen = null
            localePreferences.setDashboardBgMode(DashboardBgMode.NONE)
            _state.update { it.copy(mode = DashboardBgMode.NONE) }
        }
    }

    fun onAutoTypeDetected(autoType: Int?) {
        val valid = CarAutoType.parse(autoType) ?: return
        synchronized(stateLock) {
            if (localePreferences.getLastDetectedAutoType() != valid) {
                localePreferences.setLastDetectedAutoType(valid)
            }
            _state.update { it.copy(detectedAutoType = valid) }
        }
    }

    suspend fun importCustomPhoto(bytes: ByteArray): Result<File> {
        val myGen = synchronized(stateLock) {
            photoGen.incrementAndGet().also { pendingImportGen = it }
        }
        return try {
            withContext(Dispatchers.IO) {
                var encodedTmp: File? = null
                var committed = false
                try {
                    if (photoGen.get() != myGen) {
                        return@withContext Result.success(CustomPhotoDownscaler.customPhotoFile(context.filesDir))
                    }
                    encodedTmp = CustomPhotoDownscaler.importToTemp(bytes, context.filesDir)
                        .getOrElse { return@withContext Result.failure(it) }
                    val result = commitIfCurrentGeneration(myGen, encodedTmp)
                    committed = true
                    result
                } finally {
                    if (!committed) {
                        encodedTmp?.let { if (it.exists()) it.delete() }
                    }
                }
            }
        } finally {
            synchronized(stateLock) {
                if (pendingImportGen == myGen) pendingImportGen = null
            }
        }
    }

    suspend fun importCustomPhoto(uri: Uri): Result<File> {
        val myGen = synchronized(stateLock) {
            photoGen.incrementAndGet().also { pendingImportGen = it }
        }
        return try {
            withContext(Dispatchers.IO) {
                var inputTmp: File? = null
                var encodedTmp: File? = null
                var committed = false
                try {
                    inputTmp = streamUriToTempFile(uri).getOrElse { return@withContext Result.failure(it) }
                    if (photoGen.get() != myGen) {
                        return@withContext Result.success(CustomPhotoDownscaler.customPhotoFile(context.filesDir))
                    }
                    encodedTmp = CustomPhotoDownscaler.importFromFileToTemp(inputTmp, context.filesDir)
                        .getOrElse { return@withContext Result.failure(it) }
                    val result = commitIfCurrentGeneration(myGen, encodedTmp)
                    committed = true
                    result
                } finally {
                    inputTmp?.let { if (it.exists()) it.delete() }
                    if (!committed) {
                        encodedTmp?.let { if (it.exists()) it.delete() }
                    }
                }
            }
        } finally {
            synchronized(stateLock) {
                if (pendingImportGen == myGen) pendingImportGen = null
            }
        }
    }

    fun clearCustomPhoto() {
        synchronized(stateLock) {
            val hadActiveImport = pendingImportGen != null && pendingImportGen == photoGen.get()
            photoGen.incrementAndGet()
            pendingImportGen = null
            CustomPhotoDownscaler.clearCustomPhoto(context.filesDir)
            val fallbackToAuto = _state.value.mode == DashboardBgMode.CUSTOM_PHOTO || hadActiveImport
            if (fallbackToAuto) {
                localePreferences.setDashboardBgMode(DashboardBgMode.AUTO)
            }
            _state.update { current ->
                current.copy(
                    mode = if (fallbackToAuto) DashboardBgMode.AUTO else current.mode,
                    customPhotoPath = null,
                    customPhotoRevision = 0L,
                )
            }
        }
    }

    private fun commitIfCurrentGeneration(myGen: Long, encodedTmp: File): Result<File> =
        synchronized(stateLock) {
            if (photoGen.get() != myGen) {
                if (encodedTmp.exists()) encodedTmp.delete()
                return@synchronized Result.success(CustomPhotoDownscaler.customPhotoFile(context.filesDir))
            }
            val commitResult = CustomPhotoDownscaler.commitTempToTarget(encodedTmp, context.filesDir)
            commitResult.onSuccess { target ->
                localePreferences.setDashboardBgMode(DashboardBgMode.CUSTOM_PHOTO)
                _state.update { current ->
                    current.copy(
                        mode = DashboardBgMode.CUSTOM_PHOTO,
                        customPhotoPath = target.absolutePath,
                        customPhotoRevision = current.customPhotoRevision + 1L,
                    )
                }
            }
            commitResult
        }

    private fun loadInitialState(): DashboardBgState {
        val cachedAutoType = localePreferences.getLastDetectedAutoType()
        CarAutoType.seedFromCache(cachedAutoType)
        val existingFile = CustomPhotoDownscaler.customPhotoFile(context.filesDir)
            .takeIf { it.isFile && it.length() > 0L }
        return DashboardBgState(
            mode = localePreferences.getDashboardBgMode(),
            manualPreset = localePreferences.getDashboardBgPreset(),
            detectedAutoType = CarAutoType.detected.value ?: cachedAutoType,
            customPhotoPath = existingFile?.absolutePath,
            customPhotoRevision = if (existingFile != null) 1L else 0L,
        )
    }

    private fun streamUriToTempFile(uri: Uri): Result<File> {
        val tempDir = context.cacheDir.takeIf { it.exists() || it.mkdirs() } ?: context.filesDir
        val inputTmp = File(tempDir, "dashboard_import_${UUID.randomUUID()}.tmp")
        var succeeded = false
        return try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: return Result.failure(IOException("Unable to open image URI"))
            val copyResult = stream.use { input ->
                FileOutputStream(inputTmp).use { out ->
                    copyStreamBounded(input, out, CustomPhotoDownscaler.MAX_INPUT_BYTES.toLong())
                }
            }
            copyResult.map {
                succeeded = true
                inputTmp
            }
        } catch (e: IOException) {
            Result.failure(e)
        } catch (e: SecurityException) {
            Result.failure(e)
        } catch (e: IllegalArgumentException) {
            Result.failure(e)
        } catch (e: OutOfMemoryError) {
            Result.failure(e)
        } finally {
            if (!succeeded && inputTmp.exists()) inputTmp.delete()
        }
    }

    companion object {
        private const val IO_BUFFER_SIZE = 8 * 1024

        private fun copyStreamBounded(
            input: InputStream,
            out: FileOutputStream,
            maxBytes: Long,
        ): Result<Unit> {
            val buffer = ByteArray(IO_BUFFER_SIZE)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > maxBytes) {
                    return Result.failure(IllegalArgumentException("Image exceeds maximum size of $maxBytes bytes"))
                }
                out.write(buffer, 0, read)
            }
            return Result.success(Unit)
        }
    }
}
