package io.github.mathumaker.yaps.core.storage

import io.github.mathumaker.yaps.core.model.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * PC stand-in for the phone's DataStore settings: the editor only reads them (grid, snap haptics,
 * default finger method), so the PC uses the phone's defaults.
 */
class SettingsRepository(initial: AppSettings = AppSettings()) {
    private val state = MutableStateFlow(initial)
    val settings: StateFlow<AppSettings> = state.asStateFlow()

    fun update(transform: (AppSettings) -> AppSettings) {
        state.value = transform(state.value)
    }
}
