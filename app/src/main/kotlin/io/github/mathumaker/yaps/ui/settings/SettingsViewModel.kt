package io.github.mathumaker.yaps.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.mathumaker.yaps.core.model.AppSettings
import io.github.mathumaker.yaps.core.model.CaptureAnimationStyle
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.ThemePreference
import io.github.mathumaker.yaps.core.model.TorchMode
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import io.github.mathumaker.yaps.core.storage.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val settings: AppSettings = AppSettings(),
    val availableSpaceBytes: Long? = null,
    val masterAccessible: Boolean = true,
) {
    val activeTorchMode: TorchMode
        get() = runCatching { TorchMode.valueOf(settings.defaultTorchMode) }
            .getOrDefault(TorchMode.AUTO)

    val activeThemePreference: ThemePreference
        get() = runCatching { ThemePreference.valueOf(settings.themePreference) }
            .getOrDefault(ThemePreference.SYSTEM)

    val activeCaptureAnimationStyle: CaptureAnimationStyle
        get() = runCatching { CaptureAnimationStyle.valueOf(settings.captureAnimationStyle) }
            .getOrDefault(CaptureAnimationStyle.IRIS)
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val projectRepository: ProjectRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            var lastMasterUri: String? = null
            var initialLoaded = false
            settingsRepository.settings.collect { appSettings ->
                _uiState.update { it.copy(settings = appSettings) }
                if (!initialLoaded || appSettings.masterFolderUri != lastMasterUri) {
                    initialLoaded = true
                    lastMasterUri = appSettings.masterFolderUri
                    refreshStorageInfo()
                }
            }
        }
    }

    fun refreshStorageInfo() {
        viewModelScope.launch {
            val accessible = runCatching { projectRepository.isMasterFolderAccessible() }
                .getOrDefault(false)
            val freeBytes = if (accessible) {
                runCatching { projectRepository.getAvailableMasterSpaceBytes() }.getOrNull()
            } else {
                null
            }
            _uiState.update {
                it.copy(
                    masterAccessible = accessible,
                    availableSpaceBytes = freeBytes,
                )
            }
        }
    }

    fun setContinuousScanning(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setContinuousScanningEnabled(enabled)
        }
    }

    fun setTapAnywhereToCapture(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setTapAnywhereToCapture(enabled)
        }
    }

    fun setDefaultTorchMode(mode: TorchMode) {
        viewModelScope.launch {
            settingsRepository.setDefaultTorchMode(mode)
        }
    }

    fun setPrewarmCropsDuringScan(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setPrewarmCropsDuringScan(enabled)
        }
    }

    fun setShowPerspectiveGrid(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setShowPerspectiveGrid(enabled)
        }
    }

    fun setCropCornerAutoZoom(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setCropCornerAutoZoom(enabled)
        }
    }

    fun setEdgeSnapHaptics(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setEdgeSnapHapticsEnabled(enabled)
        }
    }

    fun setDefaultFingerMethod(method: FingerRemovalMethod) {
        viewModelScope.launch {
            settingsRepository.setDefaultFingerMethod(method)
        }
    }

    fun setHardwareAcceleration(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setHardwareAccelerationEnabled(enabled)
        }
    }

    fun setThemePreference(preference: ThemePreference) {
        viewModelScope.launch {
            settingsRepository.setThemePreference(preference)
        }
    }

    fun setCaptureAnimationStyle(style: CaptureAnimationStyle) {
        viewModelScope.launch {
            settingsRepository.setCaptureAnimationStyle(style)
        }
    }
}
