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
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.github.mathumaker.yaps.core.link.ScanSyncEngine
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object StorageModule {

    @Provides
    @Singleton
    fun provideSettingsDataStore(
        @ApplicationContext context: Context,
    ): DataStore<Preferences> = context.yapsSettingsDataStore

    @Provides
    @Singleton
    fun provideSettingsRepository(
        dataStore: DataStore<Preferences>,
    ): SettingsRepository = SettingsRepository(dataStore)

    @Provides
    @Singleton
    fun provideMasterFolderBridge(
        @ApplicationContext context: Context,
    ): MasterFolderBridge = MasterFolderBridge(context)

    @Provides
    @Singleton
    fun provideProjectRepository(
        @ApplicationContext context: Context,
        settingsRepository: SettingsRepository,
        masterFolderBridge: MasterFolderBridge,
    ): ProjectRepository = ProjectRepository(
        context = context,
        settingsRepository = settingsRepository,
        masterFolderBridge = masterFolderBridge,
    )

    @Provides
    @Singleton
    fun provideUsbStorageMonitor(
        @ApplicationContext context: Context,
        settingsRepository: SettingsRepository,
        masterFolderBridge: MasterFolderBridge,
    ): UsbStorageMonitor = UsbStorageMonitor(
        context = context,
        settingsRepository = settingsRepository,
        masterFolderBridge = masterFolderBridge,
    )

    @Provides
    @Singleton
    fun provideActiveStorageSourceManager(
        projectRepository: ProjectRepository,
        settingsRepository: SettingsRepository,
        masterFolderBridge: MasterFolderBridge,
        usbStorageMonitor: UsbStorageMonitor,
    ): ActiveStorageSourceManager = ActiveStorageSourceManager(
        projectRepository = projectRepository,
        settingsRepository = settingsRepository,
        masterFolderBridge = masterFolderBridge,
        usbStorageMonitor = usbStorageMonitor,
    )

    @Provides
    @Singleton
    fun provideScanSyncEngine(): ScanSyncEngine = ScanSyncEngine()
}
