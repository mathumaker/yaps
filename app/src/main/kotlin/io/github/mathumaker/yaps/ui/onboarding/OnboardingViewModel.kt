package io.github.mathumaker.yaps.ui.onboarding

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import io.github.mathumaker.yaps.core.storage.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class OnboardingUiState(
    val currentDisplayPath: String = "",
    val isBusy: Boolean = false,
    val errorMessage: String? = null,
    val showFallbackLocalButton: Boolean = false,
    val setupCompleted: Boolean = false,
) {
    val previewPath: String
        get() = currentDisplayPath.ifBlank { "Internal Storage or SD Card" }
}

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val projectRepository: ProjectRepository,
    private val settingsRepository: SettingsRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            val current = settingsRepository.settings.first()
            val path = current.masterFolderDisplayPath
            if (path.isNotBlank()) {
                _uiState.update { it.copy(currentDisplayPath = path) }
            }
        }
    }

    fun onDocumentTreePicked(uri: Uri?) {
        if (uri == null) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            val result = runCatching { projectRepository.selectMasterFolder(uri) }
            val accessible = result.getOrDefault(false)
            if (accessible) {
                _uiState.update { it.copy(isBusy = false, setupCompleted = true) }
            } else {
                val reason = result.exceptionOrNull()?.localizedMessage
                    ?: "Could not verify read/write access for the chosen folder."
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        errorMessage = "$reason Please pick another folder.",
                    )
                }
            }
        }
    }

    fun useDefaultLocalFolder() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, errorMessage = null) }
            val result = runCatching { projectRepository.selectDefaultLocalMasterFolder() }
            if (result.isSuccess) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        setupCompleted = true,
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        errorMessage = result.exceptionOrNull()?.localizedMessage
                            ?: "Unable to initialize local scans folder.",
                    )
                }
            }
        }
    }

    fun reportPickerUnavailable() {
        _uiState.update {
            it.copy(
                showFallbackLocalButton = true,
                errorMessage = "System folder picker is unavailable on this device. You can use the default local folder below.",
            )
        }
    }

    fun consumeSetupCompleted() {
        _uiState.update { it.copy(setupCompleted = false) }
    }
}
