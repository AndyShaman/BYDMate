package com.bydmate.app.ui.settings

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bydmate.app.data.car.CarPresetId
import com.bydmate.app.data.car.DashboardBackgroundStore
import com.bydmate.app.data.car.DashboardBgState
import com.bydmate.app.data.local.LocalePreferences
import com.bydmate.app.ui.theme.ThemeMode
import com.bydmate.app.ui.theme.ThemeModeController
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Result state of importing a user-picked custom dashboard background image. */
sealed interface PhotoImportStatus {
    data object Idle : PhotoImportStatus
    data object Importing : PhotoImportStatus
    data object Saved : PhotoImportStatus
    data object Failed : PhotoImportStatus
}

/**
 * Lightweight ViewModel for Settings -> Appearance: Day/Night theme mode and
 * text-only Dashboard car/background selection. Kept separate from [SettingsViewModel]
 * so existing SettingsViewModel constructor and tests stay unchanged.
 */
@HiltViewModel
class AppearanceViewModel @Inject constructor(
    @Suppress("UNUSED_PARAMETER", "UnusedParameter") localePreferences: LocalePreferences,
    private val themeModeController: ThemeModeController,
    private val backgroundStore: DashboardBackgroundStore,
) : ViewModel() {

    val themeMode: StateFlow<ThemeMode> = themeModeController.mode
    val isDark: StateFlow<Boolean> = themeModeController.isDark
    val bgState: StateFlow<DashboardBgState> = backgroundStore.state

    private val _photoImportStatus = MutableStateFlow<PhotoImportStatus>(PhotoImportStatus.Idle)
    val photoImportStatus: StateFlow<PhotoImportStatus> = _photoImportStatus.asStateFlow()

    private var importJob: Job? = null
    private var importToken: Long = 0L

    fun setThemeMode(mode: ThemeMode) {
        themeModeController.setMode(mode)
    }

    fun setCarAutoMode() {
        cancelActiveImport()
        backgroundStore.setAutoMode()
    }

    fun setCarManualPreset(preset: CarPresetId) {
        cancelActiveImport()
        backgroundStore.setManualPreset(preset)
    }

    fun setCarNoneMode() {
        cancelActiveImport()
        backgroundStore.setNoneMode()
    }

    fun importCustomPhoto(uri: Uri) {
        importJob?.cancel()
        val token = ++importToken
        _photoImportStatus.value = PhotoImportStatus.Importing
        importJob = viewModelScope.launch {
            val result = backgroundStore.importCustomPhoto(uri)
            if (isActive && importToken == token) {
                _photoImportStatus.value = if (result.isSuccess) {
                    PhotoImportStatus.Saved
                } else {
                    PhotoImportStatus.Failed
                }
            }
        }
    }

    fun clearCustomPhoto() {
        cancelActiveImport()
        backgroundStore.clearCustomPhoto()
    }

    private fun cancelActiveImport() {
        ++importToken
        importJob?.cancel()
        importJob = null
        _photoImportStatus.value = PhotoImportStatus.Idle
    }
}
