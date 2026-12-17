package io.github.mathumaker.yaps.core.storage

import android.net.Uri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface StorageSource {
    data class Primary(
        val uri: String,
        val displayPath: String,
    ) : StorageSource

    data class UsbPendrive(
        val uuid: String,
        val label: String,
        val treeUri: String,
        val displayPath: String,
    ) : StorageSource
}

class ActiveStorageSourceManager(
    private val projectRepository: ProjectRepository,
    private val settingsRepository: SettingsRepository,
    private val masterFolderBridge: MasterFolderBridge,
    private val usbStorageMonitor: UsbStorageMonitor,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val _activeSource = MutableStateFlow<StorageSource>(StorageSource.Primary("", ""))
    val activeSource: StateFlow<StorageSource> = _activeSource.asStateFlow()

    private val _disconnectMessages = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val disconnectMessages: SharedFlow<String> = _disconnectMessages.asSharedFlow()

    init {
        scope.launch {
            combine(
                settingsRepository.settings,
                projectRepository.activeSourceOverrideUri,
                usbStorageMonitor.drives,
            ) { settings, overrideUri, drives ->
                Triple(settings, overrideUri, drives)
            }.collect { (settings, overrideUri, drives) ->
                val primaryUri = settings.masterFolderUri.orEmpty()
                val primaryDisplay = settings.masterFolderDisplayPath
                if (overrideUri.isNullOrBlank()) {
                    _activeSource.value = StorageSource.Primary(
                        uri = primaryUri,
                        displayPath = primaryDisplay,
                    )
                } else {
                    val matchingDrive = drives.firstOrNull {
                        it.grantedTreeUri == overrideUri && it.isReady
                    }
                    if (matchingDrive != null) {
                        val display = masterFolderBridge.formatDisplayPath(
                            uri = Uri.parse(overrideUri),
                            usbLabel = matchingDrive.label,
                        )
                        _activeSource.value = StorageSource.UsbPendrive(
                            uuid = matchingDrive.uuid,
                            label = matchingDrive.label,
                            treeUri = overrideUri,
                            displayPath = display,
                        )
                    } else if (drives.none { it.grantedTreeUri == overrideUri } ||
                        !masterFolderBridge.isAccessible(overrideUri)
                    ) {
                        // Active USB pendrive was unplugged or became inaccessible -> fall back cleanly
                        projectRepository.setActiveStorageRootOverride(null)
                        _activeSource.value = StorageSource.Primary(
                            uri = primaryUri,
                            displayPath = primaryDisplay,
                        )
                        _disconnectMessages.tryEmit("USB drive disconnected — switched back to phone storage")
                    }
                }
            }
        }
    }

    suspend fun switchToPrimary() = withContext(ioDispatcher) {
        projectRepository.setActiveStorageRootOverride(null)
    }

    suspend fun switchToUsb(drive: DetectedUsbDrive): Boolean = withContext(ioDispatcher) {
        val treeUri = drive.grantedTreeUri ?: return@withContext false
        if (!drive.isReady || !masterFolderBridge.isAccessible(treeUri)) {
            return@withContext false
        }
        projectRepository.setActiveStorageRootOverride(treeUri)
        true
    }
}
