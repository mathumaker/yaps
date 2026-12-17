/*
 * Copyright 2026 YAPS Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.github.mathumaker.yaps.core.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.mathumaker.yaps.core.model.AppSettings
import io.github.mathumaker.yaps.core.model.CaptureAnimationStyle
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.PersistedUsbRoot
import io.github.mathumaker.yaps.core.model.ThemePreference
import io.github.mathumaker.yaps.core.model.TorchMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.IOException

internal val Context.yapsSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "yaps_settings",
)

class SettingsRepository(
    private val dataStore: DataStore<Preferences>,
) {
    private val usbJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    val settings: Flow<AppSettings> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs -> prefs.toAppSettings() }

    val persistedUsbRoots: Flow<List<PersistedUsbRoot>> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs -> decodeUsbRoots(prefs[Keys.PERSISTED_USB_ROOTS]) }

    suspend fun getPersistedUsbRoots(): List<PersistedUsbRoot> = persistedUsbRoots.first()

    suspend fun saveUsbRoot(root: PersistedUsbRoot) {
        dataStore.edit { prefs ->
            val current = decodeUsbRoots(prefs[Keys.PERSISTED_USB_ROOTS])
                .filterNot { it.volumeUuid.equals(root.volumeUuid, ignoreCase = true) }
            val updated = (current + root).sortedByDescending { it.lastUsedEpochMs }
            prefs[Keys.PERSISTED_USB_ROOTS] = usbJson.encodeToString(
                ListSerializer(PersistedUsbRoot.serializer()),
                updated,
            )
        }
    }

    suspend fun removeUsbRoot(uuid: String) {
        dataStore.edit { prefs ->
            val current = decodeUsbRoots(prefs[Keys.PERSISTED_USB_ROOTS])
            val updated = current.filterNot { it.volumeUuid.equals(uuid, ignoreCase = true) }
            prefs[Keys.PERSISTED_USB_ROOTS] = usbJson.encodeToString(
                ListSerializer(PersistedUsbRoot.serializer()),
                updated,
            )
        }
    }

    private fun decodeUsbRoots(raw: String?): List<PersistedUsbRoot> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            usbJson.decodeFromString(ListSerializer(PersistedUsbRoot.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    suspend fun getCurrentSettings(): AppSettings = settings.first()

    suspend fun setMasterFolder(uri: String?, displayPath: String) {
        dataStore.edit { prefs ->
            if (uri.isNullOrBlank()) {
                prefs.remove(Keys.MASTER_FOLDER_URI)
            } else {
                prefs[Keys.MASTER_FOLDER_URI] = uri
            }
            prefs[Keys.MASTER_FOLDER_DISPLAY_PATH] = displayPath
        }
    }

    suspend fun setMasterFolderUri(uri: String?) {
        dataStore.edit { prefs ->
            if (uri.isNullOrBlank()) {
                prefs.remove(Keys.MASTER_FOLDER_URI)
            } else {
                prefs[Keys.MASTER_FOLDER_URI] = uri
            }
        }
    }

    suspend fun setMasterFolderDisplayPath(displayPath: String) {
        dataStore.edit { prefs ->
            prefs[Keys.MASTER_FOLDER_DISPLAY_PATH] = displayPath
        }
    }

    suspend fun setContinuousScanningEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.CONTINUOUS_SCANNING_ENABLED] = enabled
        }
    }

    suspend fun setTapAnywhereToCapture(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.TAP_ANYWHERE_TO_CAPTURE] = enabled
        }
    }

    suspend fun setDefaultTorchMode(mode: TorchMode) {
        setDefaultTorchMode(mode.name)
    }

    suspend fun setDefaultTorchMode(modeName: String) {
        val valid = runCatching { TorchMode.valueOf(modeName).name }
            .getOrDefault(TorchMode.AUTO.name)
        dataStore.edit { prefs ->
            prefs[Keys.DEFAULT_TORCH_MODE] = valid
        }
    }

    suspend fun setPrewarmCropsDuringScan(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.PREWARM_CROPS_DURING_SCAN] = enabled
        }
    }

    suspend fun setShowPerspectiveGrid(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.SHOW_PERSPECTIVE_GRID] = enabled
        }
    }

    suspend fun setCropCornerAutoZoom(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.CROP_CORNER_AUTO_ZOOM] = enabled
        }
    }

    suspend fun setEdgeSnapHapticsEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.EDGE_SNAP_HAPTICS_ENABLED] = enabled
        }
    }

    suspend fun setDefaultFingerMethod(method: FingerRemovalMethod) {
        dataStore.edit { prefs ->
            prefs[Keys.DEFAULT_FINGER_METHOD] = method.name
        }
    }

    suspend fun setHardwareAccelerationEnabled(enabled: Boolean) {
        dataStore.edit { prefs ->
            prefs[Keys.HARDWARE_ACCELERATION_ENABLED] = enabled
        }
    }

    suspend fun setThemePreference(preference: ThemePreference) {
        setThemePreference(preference.name)
    }

    suspend fun setThemePreference(preferenceName: String) {
        val valid = runCatching { ThemePreference.valueOf(preferenceName).name }
            .getOrDefault(ThemePreference.SYSTEM.name)
        dataStore.edit { prefs ->
            prefs[Keys.THEME_PREFERENCE] = valid
        }
    }

    suspend fun setCaptureAnimationStyle(style: CaptureAnimationStyle) {
        setCaptureAnimationStyle(style.name)
    }

    suspend fun setCaptureAnimationStyle(styleName: String) {
        val valid = runCatching { CaptureAnimationStyle.valueOf(styleName).name }
            .getOrDefault(CaptureAnimationStyle.IRIS.name)
        dataStore.edit { prefs ->
            prefs[Keys.CAPTURE_ANIMATION_STYLE] = valid
        }
    }

    private fun Preferences.toAppSettings(): AppSettings {
        val fingerMethod = this[Keys.DEFAULT_FINGER_METHOD]
            ?.let { raw -> runCatching { FingerRemovalMethod.valueOf(raw) }.getOrNull() }
            ?: FingerRemovalMethod.FAST_PAPER_FILL

        val torchMode = this[Keys.DEFAULT_TORCH_MODE]
            ?.let { raw -> runCatching { TorchMode.valueOf(raw).name }.getOrNull() }
            ?: TorchMode.AUTO.name

        val themePref = this[Keys.THEME_PREFERENCE]
            ?.let { raw -> runCatching { ThemePreference.valueOf(raw).name }.getOrNull() }
            ?: ThemePreference.SYSTEM.name

        val captureAnimationStyle = this[Keys.CAPTURE_ANIMATION_STYLE]
            ?.let { raw -> runCatching { CaptureAnimationStyle.valueOf(raw).name }.getOrNull() }
            ?: CaptureAnimationStyle.IRIS.name

        return AppSettings(
            masterFolderUri = this[Keys.MASTER_FOLDER_URI],
            masterFolderDisplayPath = this[Keys.MASTER_FOLDER_DISPLAY_PATH] ?: "",
            continuousScanningEnabled = this[Keys.CONTINUOUS_SCANNING_ENABLED] ?: true,
            tapAnywhereToCapture = this[Keys.TAP_ANYWHERE_TO_CAPTURE] ?: true,
            defaultTorchMode = torchMode,
            prewarmCropsDuringScan = this[Keys.PREWARM_CROPS_DURING_SCAN] ?: true,
            showPerspectiveGrid = this[Keys.SHOW_PERSPECTIVE_GRID] ?: true,
            cropCornerAutoZoom = this[Keys.CROP_CORNER_AUTO_ZOOM] ?: true,
            edgeSnapHapticsEnabled = this[Keys.EDGE_SNAP_HAPTICS_ENABLED] ?: true,
            defaultFingerMethod = fingerMethod,
            hardwareAccelerationEnabled = this[Keys.HARDWARE_ACCELERATION_ENABLED] ?: true,
            themePreference = themePref,
            captureAnimationStyle = captureAnimationStyle,
        )
    }

    private object Keys {
        val MASTER_FOLDER_URI = stringPreferencesKey("master_folder_uri")
        val MASTER_FOLDER_DISPLAY_PATH = stringPreferencesKey("master_folder_display_path")
        val CONTINUOUS_SCANNING_ENABLED = booleanPreferencesKey("continuous_scanning_enabled")
        val TAP_ANYWHERE_TO_CAPTURE = booleanPreferencesKey("tap_anywhere_to_capture")
        val DEFAULT_TORCH_MODE = stringPreferencesKey("default_torch_mode")
        val PREWARM_CROPS_DURING_SCAN = booleanPreferencesKey("prewarm_crops_during_scan")
        val SHOW_PERSPECTIVE_GRID = booleanPreferencesKey("show_perspective_grid")
        val CROP_CORNER_AUTO_ZOOM = booleanPreferencesKey("crop_corner_auto_zoom")
        val EDGE_SNAP_HAPTICS_ENABLED = booleanPreferencesKey("edge_snap_haptics_enabled")
        val DEFAULT_FINGER_METHOD = stringPreferencesKey("default_finger_method")
        val HARDWARE_ACCELERATION_ENABLED = booleanPreferencesKey("hardware_acceleration_enabled")
        val THEME_PREFERENCE = stringPreferencesKey("theme_preference")
        val CAPTURE_ANIMATION_STYLE = stringPreferencesKey("capture_animation_style")
        val PERSISTED_USB_ROOTS = stringPreferencesKey("persisted_usb_roots")
    }
}
