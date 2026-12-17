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

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.CaptureAnimationStyle
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.PersistedUsbRoot
import io.github.mathumaker.yaps.core.model.ThemePreference
import io.github.mathumaker.yaps.core.model.TorchMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var scope: CoroutineScope
    private lateinit var repository: SettingsRepository

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dsFile = File(tempFolder.newFolder("ds"), "test_settings.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { dsFile },
        )
        repository = SettingsRepository(dataStore)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun defaultsMatchSpecRequirements() = runTest {
        val defaults = repository.settings.first()
        assertThat(defaults.masterFolderUri).isNull()
        assertThat(defaults.masterFolderDisplayPath).isEmpty()
        assertThat(defaults.continuousScanningEnabled).isTrue()
        assertThat(defaults.tapAnywhereToCapture).isTrue()
        assertThat(defaults.defaultTorchMode).isEqualTo(TorchMode.AUTO.name)
        assertThat(defaults.prewarmCropsDuringScan).isTrue()
        assertThat(defaults.showPerspectiveGrid).isTrue()
        assertThat(defaults.cropCornerAutoZoom).isTrue()
        assertThat(defaults.edgeSnapHapticsEnabled).isTrue()
        assertThat(defaults.defaultFingerMethod).isEqualTo(FingerRemovalMethod.FAST_PAPER_FILL)
        assertThat(defaults.hardwareAccelerationEnabled).isTrue()
        assertThat(defaults.themePreference).isEqualTo(ThemePreference.SYSTEM.name)
        assertThat(defaults.captureAnimationStyle).isEqualTo(CaptureAnimationStyle.IRIS.name)
    }

    @Test
    fun allSettersPersistAndEmitReactively() = runTest {
        repository.setMasterFolder("content://tree/primary%3AScans", "Internal / Scans")
        repository.setContinuousScanningEnabled(false)
        repository.setTapAnywhereToCapture(false)
        repository.setDefaultTorchMode(TorchMode.TORCH_FULL)
        repository.setPrewarmCropsDuringScan(false)
        repository.setShowPerspectiveGrid(false)
        repository.setCropCornerAutoZoom(false)
        repository.setEdgeSnapHapticsEnabled(false)
        repository.setDefaultFingerMethod(FingerRemovalMethod.SMART_HYBRID_FILL)
        repository.setHardwareAccelerationEnabled(false)
        repository.setThemePreference(ThemePreference.DARK)
        repository.setCaptureAnimationStyle(CaptureAnimationStyle.FLASH)

        val updated = repository.getCurrentSettings()
        assertThat(updated.masterFolderUri).isEqualTo("content://tree/primary%3AScans")
        assertThat(updated.masterFolderDisplayPath).isEqualTo("Internal / Scans")
        assertThat(updated.continuousScanningEnabled).isFalse()
        assertThat(updated.tapAnywhereToCapture).isFalse()
        assertThat(updated.defaultTorchMode).isEqualTo(TorchMode.TORCH_FULL.name)
        assertThat(updated.prewarmCropsDuringScan).isFalse()
        assertThat(updated.showPerspectiveGrid).isFalse()
        assertThat(updated.cropCornerAutoZoom).isFalse()
        assertThat(updated.edgeSnapHapticsEnabled).isFalse()
        assertThat(updated.defaultFingerMethod).isEqualTo(FingerRemovalMethod.SMART_HYBRID_FILL)
        assertThat(updated.hardwareAccelerationEnabled).isFalse()
        assertThat(updated.themePreference).isEqualTo(ThemePreference.DARK.name)
        assertThat(updated.captureAnimationStyle).isEqualTo(CaptureAnimationStyle.FLASH.name)

        repository.setCaptureAnimationStyle(CaptureAnimationStyle.IRIS)
        assertThat(repository.getCurrentSettings().captureAnimationStyle)
            .isEqualTo(CaptureAnimationStyle.IRIS.name)

        // Clearing master folder URI removes preference cleanly
        repository.setMasterFolderUri(null)
        assertThat(repository.getCurrentSettings().masterFolderUri).isNull()
    }

    @Test
    fun persistedUsbRoots_upsertAndRemove_withoutAffectingMasterFolderUri() = runTest {
        repository.setMasterFolder("content://tree/1234-ABCD%3AScans", "SD Card (1234-ABCD) / Scans")

        val usb1 = PersistedUsbRoot(
            volumeUuid = "12AB-34CD",
            treeUri = "content://com.android.externalstorage.documents/tree/12AB-34CD%3A",
            label = "Kingston USB",
            lastUsedEpochMs = 100L,
        )
        val usb2 = PersistedUsbRoot(
            volumeUuid = "DEAD-BEEF",
            treeUri = "content://com.android.externalstorage.documents/tree/DEAD-BEEF%3A",
            label = "SanDisk USB",
            lastUsedEpochMs = 200L,
        )

        repository.saveUsbRoot(usb1)
        repository.saveUsbRoot(usb2)
        assertThat(repository.getPersistedUsbRoots()).containsExactly(usb2, usb1).inOrder()

        // Upsert existing UUID updates treeUri/label/timestamp
        val usb1Updated = usb1.copy(label = "Kingston 64GB", lastUsedEpochMs = 300L)
        repository.saveUsbRoot(usb1Updated)
        assertThat(repository.getPersistedUsbRoots()).containsExactly(usb1Updated, usb2).inOrder()

        repository.removeUsbRoot("dead-beef")
        assertThat(repository.getPersistedUsbRoots()).containsExactly(usb1Updated)

        // Primary Master Folder was never touched
        assertThat(repository.getCurrentSettings().masterFolderUri)
            .isEqualTo("content://tree/1234-ABCD%3AScans")
    }
}
