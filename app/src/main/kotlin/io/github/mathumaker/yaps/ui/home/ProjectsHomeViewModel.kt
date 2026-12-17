package io.github.mathumaker.yaps.ui.home

import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.mathumaker.yaps.core.link.ScanSyncEngine
import io.github.mathumaker.yaps.core.link.SyncProjectInfo
import io.github.mathumaker.yaps.core.link.TransferMode
import io.github.mathumaker.yaps.core.link.TransferProgress
import io.github.mathumaker.yaps.core.model.ProjectSummary
import io.github.mathumaker.yaps.core.model.formatByteSize
import io.github.mathumaker.yaps.core.storage.ActiveStorageSourceManager
import io.github.mathumaker.yaps.core.storage.DetectedUsbDrive
import io.github.mathumaker.yaps.core.storage.MasterFolderBridge
import io.github.mathumaker.yaps.core.storage.MasterFolderScanEndpoint
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import io.github.mathumaker.yaps.core.storage.SettingsRepository
import io.github.mathumaker.yaps.core.storage.StorageSource
import io.github.mathumaker.yaps.core.storage.UsbStorageMonitor
import io.github.mathumaker.yaps.domain.PagePipelineOrchestrator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject

data class TransferDialogState(
    val project: ProjectSummary,
    val sourceUri: String,
    val targetUri: String,
    val targetTitle: String,
    val sourceShortLabel: String,
    val targetShortLabel: String,
    val isCheckingMatch: Boolean = true,
    val matchingProject: SyncProjectInfo? = null,
    val isLeasedOnPc: Boolean = false,
    val leaseHostName: String? = null,
)

data class ActiveTransferProgress(
    val projectName: String,
    val targetTitle: String,
    val mode: TransferMode,
    val progress: TransferProgress,
)

data class ProjectsHomeUiState(
    val masterDisplayPath: String = "",
    val primaryDisplayPath: String = "",
    val masterAccessible: Boolean = true,
    val activeSource: StorageSource = StorageSource.Primary("", ""),
    val detectedUsbDrives: List<DetectedUsbDrive> = emptyList(),
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val isBusy: Boolean = false,
    val busyLabel: String? = null,
    val projects: List<ProjectSummary> = emptyList(),
    val transferDialog: TransferDialogState? = null,
    val activeTransfer: ActiveTransferProgress? = null,
)

sealed interface ProjectsHomeEvent {
    data class OpenScanner(val projectId: String) : ProjectsHomeEvent
    data class OpenEditorAfterImport(val projectId: String) : ProjectsHomeEvent
    data class SharePdf(val uri: Uri, val fileName: String) : ProjectsHomeEvent
    data class ShowMessage(val message: String) : ProjectsHomeEvent
    data class LaunchUsbGrant(val intent: Intent) : ProjectsHomeEvent
}

private sealed interface PendingUsbAction {
    data class SwitchToUsb(val uuid: String) : PendingUsbAction
    data class OpenTransferDialog(val project: ProjectSummary, val uuid: String) : PendingUsbAction
}

@HiltViewModel
class ProjectsHomeViewModel @Inject constructor(
    private val projectRepository: ProjectRepository,
    private val settingsRepository: SettingsRepository,
    private val orchestrator: PagePipelineOrchestrator,
    private val usbStorageMonitor: UsbStorageMonitor,
    private val activeStorageSourceManager: ActiveStorageSourceManager,
    private val masterFolderBridge: MasterFolderBridge,
    private val scanSyncEngine: ScanSyncEngine,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProjectsHomeUiState())
    val uiState: StateFlow<ProjectsHomeUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<ProjectsHomeEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<ProjectsHomeEvent> = _events.asSharedFlow()

    private var refreshJob: Job? = null
    private var matchCheckJob: Job? = null
    private var pendingUsbAction: PendingUsbAction? = null

    @Volatile
    private var isScreenVisible: Boolean = true

    @Volatile
    private var pendingRefreshOnResume: Boolean = false

    init {
        viewModelScope.launch {
            settingsRepository.settings.collect { settings ->
                _uiState.update { state ->
                    val activeDisplay = when (val src = state.activeSource) {
                        is StorageSource.Primary -> settings.masterFolderDisplayPath
                        is StorageSource.UsbPendrive -> src.displayPath
                    }
                    state.copy(
                        primaryDisplayPath = settings.masterFolderDisplayPath,
                        masterDisplayPath = activeDisplay,
                    )
                }
            }
        }
        viewModelScope.launch {
            activeStorageSourceManager.activeSource.collect { source ->
                _uiState.update { state ->
                    val display = when (source) {
                        is StorageSource.Primary -> source.displayPath.ifBlank { state.primaryDisplayPath }
                        is StorageSource.UsbPendrive -> source.displayPath
                    }
                    state.copy(
                        activeSource = source,
                        masterDisplayPath = display,
                    )
                }
            }
        }
        viewModelScope.launch {
            usbStorageMonitor.drives.collect { drives ->
                _uiState.update { it.copy(detectedUsbDrives = drives) }
            }
        }
        viewModelScope.launch {
            activeStorageSourceManager.disconnectMessages.collect { message ->
                orchestrator.clearAllEphemeralCaches()
                _events.tryEmit(ProjectsHomeEvent.ShowMessage(message))
                refresh()
            }
        }
        viewModelScope.launch {
            settingsRepository.settings
                .map { it.masterFolderUri }
                .distinctUntilChanged()
                .collect {
                    if (isScreenVisible) {
                        refresh()
                    } else {
                        pendingRefreshOnResume = true
                    }
                }
        }
        viewModelScope.launch {
            projectRepository.activeSourceOverrideUri
                .drop(1)
                .collect {
                    orchestrator.clearAllEphemeralCaches()
                    if (isScreenVisible) {
                        refresh()
                    } else {
                        pendingRefreshOnResume = true
                    }
                }
        }
        @OptIn(FlowPreview::class)
        viewModelScope.launch {
            projectRepository.projectsInvalidated
                .debounce(150L)
                .collect {
                    if (isScreenVisible) {
                        refresh()
                    } else {
                        pendingRefreshOnResume = true
                    }
                }
        }
        refresh()
    }

    fun onScreenResumed() {
        isScreenVisible = true
        pendingRefreshOnResume = false
        usbStorageMonitor.refreshNow()
        refresh()
    }

    fun onScreenPaused() {
        isScreenVisible = false
    }

    fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            _uiState.update { current ->
                val isEmpty = current.projects.isEmpty()
                current.copy(
                    isLoading = isEmpty,
                    isRefreshing = !isEmpty,
                )
            }
            val accessible = try {
                projectRepository.isMasterFolderAccessible()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }
            if (!accessible) {
                _uiState.update {
                    it.copy(
                        masterAccessible = false,
                        isLoading = false,
                        isRefreshing = false,
                        projects = emptyList(),
                    )
                }
                return@launch
            }
            val list = try {
                projectRepository.listProjects()
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                _events.tryEmit(
                    ProjectsHomeEvent.ShowMessage(
                        err.localizedMessage ?: "Failed to read projects folder.",
                    ),
                )
                _uiState.value.projects
            }
            _uiState.update {
                it.copy(
                    masterAccessible = true,
                    isLoading = false,
                    isRefreshing = false,
                    projects = list,
                )
            }
        }
    }

    fun switchToPrimary() {
        if (_uiState.value.activeTransfer != null) return
        viewModelScope.launch {
            orchestrator.clearAllEphemeralCaches()
            activeStorageSourceManager.switchToPrimary()
        }
    }

    fun onUsbPillClicked(drive: DetectedUsbDrive) {
        if (_uiState.value.activeTransfer != null) return
        val current = _uiState.value.activeSource
        if (current is StorageSource.UsbPendrive && current.uuid.equals(drive.uuid, ignoreCase = true)) {
            refresh()
            return
        }
        if (drive.isReady) {
            viewModelScope.launch {
                orchestrator.clearAllEphemeralCaches()
                val switched = activeStorageSourceManager.switchToUsb(drive)
                if (!switched) {
                    pendingUsbAction = PendingUsbAction.SwitchToUsb(drive.uuid)
                    _events.tryEmit(ProjectsHomeEvent.LaunchUsbGrant(usbStorageMonitor.createGrantIntent(drive.uuid)))
                }
            }
        } else {
            pendingUsbAction = PendingUsbAction.SwitchToUsb(drive.uuid)
            _events.tryEmit(ProjectsHomeEvent.LaunchUsbGrant(usbStorageMonitor.createGrantIntent(drive.uuid)))
        }
    }

    fun onSendToOtherStorageClicked(project: ProjectSummary) {
        if (_uiState.value.activeTransfer != null) return
        val active = _uiState.value.activeSource
        if (active is StorageSource.Primary) {
            val drives = _uiState.value.detectedUsbDrives
            val drive = drives.firstOrNull { it.isReady } ?: drives.firstOrNull()
            if (drive == null) {
                _events.tryEmit(ProjectsHomeEvent.ShowMessage("No USB drive connected."))
                return
            }
            if (!drive.isReady || drive.grantedTreeUri.isNullOrBlank()) {
                pendingUsbAction = PendingUsbAction.OpenTransferDialog(project, drive.uuid)
                _events.tryEmit(ProjectsHomeEvent.LaunchUsbGrant(usbStorageMonitor.createGrantIntent(drive.uuid)))
                return
            }
            openTransferDialogForUsb(project, active.uri, drive)
        } else if (active is StorageSource.UsbPendrive) {
            viewModelScope.launch {
                val primaryUri = projectRepository.getPrimaryMasterUri()
                if (primaryUri.isNullOrBlank() || !masterFolderBridge.isAccessible(primaryUri)) {
                    _events.tryEmit(ProjectsHomeEvent.ShowMessage("Phone primary storage is unavailable."))
                    return@launch
                }
                openTransferDialog(
                    project = project,
                    sourceUri = active.treeUri,
                    targetUri = primaryUri,
                    targetTitle = "Phone",
                    sourceShortLabel = "USB",
                    targetShortLabel = "phone",
                )
            }
        }
    }

    fun onUsbGrantResult(treeUri: Uri?) {
        val action = pendingUsbAction
        pendingUsbAction = null
        if (treeUri == null) return

        val expectedUuid = when (action) {
            is PendingUsbAction.SwitchToUsb -> action.uuid
            is PendingUsbAction.OpenTransferDialog -> action.uuid
            null -> null
        }

        viewModelScope.launch {
            val saved = usbStorageMonitor.onUsbTreeGranted(expectedUuid, treeUri)
            if (saved == null) {
                _events.tryEmit(ProjectsHomeEvent.ShowMessage("Could not access the selected USB folder."))
                return@launch
            }
            val drive = usbStorageMonitor.drives.value.firstOrNull {
                it.uuid.equals(saved.volumeUuid, ignoreCase = true)
            } ?: DetectedUsbDrive(
                uuid = saved.volumeUuid,
                label = saved.label,
                isMounted = true,
                grantedTreeUri = saved.treeUri,
                isReady = true,
                availableBytes = masterFolderBridge.getAvailableSpaceBytes(saved.treeUri),
            )

            when (action) {
                is PendingUsbAction.SwitchToUsb -> {
                    orchestrator.clearAllEphemeralCaches()
                    activeStorageSourceManager.switchToUsb(drive)
                }
                is PendingUsbAction.OpenTransferDialog -> {
                    val primaryUri = projectRepository.getPrimaryMasterUri()
                    if (!primaryUri.isNullOrBlank()) {
                        openTransferDialogForUsb(action.project, primaryUri, drive)
                    }
                }
                null -> Unit
            }
        }
    }

    fun dismissTransferDialog() {
        matchCheckJob?.cancel()
        _uiState.update { it.copy(transferDialog = null) }
    }

    fun executeTransfer(mode: TransferMode) {
        val dialog = _uiState.value.transferDialog ?: return
        if (_uiState.value.activeTransfer != null) return
        if (mode == TransferMode.TRANSFER && dialog.isLeasedOnPc) {
            _events.tryEmit(ProjectsHomeEvent.ShowMessage("Project is currently being edited on PC — take back first"))
            return
        }

        matchCheckJob?.cancel()
        _uiState.update {
            it.copy(
                transferDialog = null,
                activeTransfer = ActiveTransferProgress(
                    projectName = dialog.project.name,
                    targetTitle = dialog.targetTitle,
                    mode = mode,
                    progress = TransferProgress("Scanning files", 0, 0, 0L, 0L),
                ),
            )
        }

        viewModelScope.launch {
            val result = runCatching {
                val sourceEp = MasterFolderScanEndpoint(dialog.sourceUri, masterFolderBridge, projectRepository)
                val destEp = MasterFolderScanEndpoint(dialog.targetUri, masterFolderBridge, projectRepository)
                scanSyncEngine.execute(
                    source = sourceEp,
                    sourceFolderName = dialog.project.folderName,
                    dest = destEp,
                    mode = mode,
                ) { prog ->
                    _uiState.update { state ->
                        state.copy(activeTransfer = state.activeTransfer?.copy(progress = prog))
                    }
                }
            }

            _uiState.update { it.copy(activeTransfer = null) }

            result.onSuccess { res ->
                if (res.sourceDeleted) {
                    orchestrator.clearEphemeralRefinedCache(dialog.project.projectId)
                    masterFolderBridge.evictWorkCache(dialog.sourceUri, dialog.project.projectId)
                    masterFolderBridge.clearLocalExportCache(dialog.sourceUri, dialog.project.projectId)
                }
                usbStorageMonitor.refreshNow()
                refresh()

                val msg = when (res.effectiveMode) {
                    TransferMode.UPDATE -> when {
                        res.filesCopied == 0 && res.filesDeleted == 0 ->
                            "Already up to date on ${dialog.targetShortLabel} (${res.filesSkipped} unchanged)"
                        res.filesCopied == 0 && res.filesDeleted > 0 ->
                            "Synced ${res.filesDeleted} removed files on ${dialog.targetShortLabel}"
                        else ->
                            "Updated ${res.filesCopied} modified ${if (res.filesCopied == 1) "file" else "files"} " +
                                "(${res.filesSkipped} unchanged) on ${dialog.targetShortLabel}"
                    }
                    TransferMode.COPY ->
                        "Copied \"${dialog.project.name}\" to ${dialog.targetShortLabel}"
                    TransferMode.TRANSFER ->
                        "Transferred \"${dialog.project.name}\" to ${dialog.targetShortLabel} and removed from ${dialog.sourceShortLabel}"
                }
                _events.tryEmit(ProjectsHomeEvent.ShowMessage(msg))
            }.onFailure { err ->
                usbStorageMonitor.refreshNow()
                refresh()
                val detail = err.localizedMessage?.takeIf { it.isNotBlank() } ?: "Transfer failed"
                _events.tryEmit(
                    ProjectsHomeEvent.ShowMessage("$detail — original on ${dialog.sourceShortLabel} kept intact"),
                )
            }
        }
    }

    private fun openTransferDialogForUsb(
        project: ProjectSummary,
        sourcePrimaryUri: String,
        drive: DetectedUsbDrive,
    ) {
        val targetUri = drive.grantedTreeUri ?: return
        openTransferDialog(
            project = project,
            sourceUri = sourcePrimaryUri,
            targetUri = targetUri,
            targetTitle = "USB (${drive.label})",
            sourceShortLabel = "phone",
            targetShortLabel = "USB",
        )
    }

    private fun openTransferDialog(
        project: ProjectSummary,
        sourceUri: String,
        targetUri: String,
        targetTitle: String,
        sourceShortLabel: String,
        targetShortLabel: String,
    ) {
        matchCheckJob?.cancel()
        _uiState.update {
            it.copy(
                transferDialog = TransferDialogState(
                    project = project,
                    sourceUri = sourceUri,
                    targetUri = targetUri,
                    targetTitle = targetTitle,
                    sourceShortLabel = sourceShortLabel,
                    targetShortLabel = targetShortLabel,
                    isCheckingMatch = true,
                    matchingProject = null,
                    isLeasedOnPc = project.hostLease != null,
                    leaseHostName = project.hostLease?.hostName,
                ),
            )
        }

        matchCheckJob = viewModelScope.launch {
            val match = runCatching {
                val sourceEp = MasterFolderScanEndpoint(sourceUri, masterFolderBridge, projectRepository)
                val destEp = MasterFolderScanEndpoint(targetUri, masterFolderBridge, projectRepository)
                val manifest = sourceEp.readManifest(project.folderName) ?: return@runCatching null
                scanSyncEngine.findMatchingDestination(manifest, destEp)
            }.getOrNull()

            _uiState.update { state ->
                val current = state.transferDialog
                if (current != null && current.project.projectId == project.projectId) {
                    state.copy(
                        transferDialog = current.copy(
                            isCheckingMatch = false,
                            matchingProject = match,
                        ),
                    )
                } else {
                    state
                }
            }
        }
    }

    fun startNewScanProject() {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyLabel = "Creating project…") }
            val result = runCatching { projectRepository.createProject("") }
            _uiState.update { it.copy(isBusy = false, busyLabel = null) }
            result.onSuccess { manifest ->
                _events.tryEmit(ProjectsHomeEvent.OpenScanner(manifest.projectId))
            }.onFailure { err ->
                _events.tryEmit(
                    ProjectsHomeEvent.ShowMessage(
                        err.localizedMessage ?: "Unable to create new scan project.",
                    ),
                )
            }
        }
    }

    fun importImagesAsNewProject(uris: List<Uri>) {
        if (uris.isEmpty() || _uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = "Importing ${uris.size} ${if (uris.size == 1) "image" else "images"}…",
                )
            }
            val stamp = OffsetDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            val created = runCatching { projectRepository.createProject("Import $stamp") }
            val manifest = created.getOrNull()
            if (manifest == null) {
                _uiState.update { it.copy(isBusy = false, busyLabel = null) }
                _events.tryEmit(
                    ProjectsHomeEvent.ShowMessage(
                        created.exceptionOrNull()?.localizedMessage ?: "Unable to create import project.",
                    ),
                )
                return@launch
            }

            val imported = runCatching { projectRepository.importImageUris(manifest.projectId, uris) }
            val pages = imported.getOrDefault(emptyList())
            if (pages.isEmpty()) {
                runCatching { projectRepository.deleteProject(manifest.projectId) }
                _uiState.update { it.copy(isBusy = false, busyLabel = null) }
                _events.tryEmit(
                    ProjectsHomeEvent.ShowMessage("No readable images were imported."),
                )
                return@launch
            }

            runCatching {
                orchestrator.enqueuePendingBoxesForProject(
                    projectId = manifest.projectId,
                    activePageId = pages.firstOrNull()?.pageId,
                )
            }
            _uiState.update { it.copy(isBusy = false, busyLabel = null) }
            _events.tryEmit(ProjectsHomeEvent.OpenEditorAfterImport(manifest.projectId))
        }
    }

    fun renameProject(projectId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isBlank()) {
            _events.tryEmit(ProjectsHomeEvent.ShowMessage("Project name cannot be empty."))
            return
        }
        viewModelScope.launch {
            val result = runCatching { projectRepository.renameProject(projectId, trimmed) }
            result.onSuccess {
                refresh()
                _events.tryEmit(ProjectsHomeEvent.ShowMessage("Renamed to \"$trimmed\""))
            }.onFailure { err ->
                _events.tryEmit(
                    ProjectsHomeEvent.ShowMessage(
                        err.localizedMessage ?: "Failed to rename project.",
                    ),
                )
            }
        }
    }

    fun duplicateProject(projectId: String) {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyLabel = "Duplicating folder…") }
            val result = runCatching { projectRepository.duplicateProject(projectId) }
            _uiState.update { it.copy(isBusy = false, busyLabel = null) }
            result.onSuccess { copy ->
                refresh()
                _events.tryEmit(ProjectsHomeEvent.ShowMessage("Created \"${copy.name}\""))
            }.onFailure { err ->
                _events.tryEmit(
                    ProjectsHomeEvent.ShowMessage(
                        err.localizedMessage ?: "Failed to duplicate project.",
                    ),
                )
            }
        }
    }

    fun deleteProject(project: ProjectSummary) {
        viewModelScope.launch {
            val result = runCatching { projectRepository.deleteProject(project.projectId) }
            result.onSuccess {
                refresh()
                _events.tryEmit(
                    ProjectsHomeEvent.ShowMessage(
                        "Deleted \"${project.name}\" (${formatByteSize(project.totalBytes)} freed)",
                    ),
                )
            }.onFailure { err ->
                _events.tryEmit(
                    ProjectsHomeEvent.ShowMessage(
                        err.localizedMessage ?: "Failed to delete project.",
                    ),
                )
            }
        }
    }

    fun shareLatestPdf(projectId: String) {
        viewModelScope.launch {
            val result = runCatching {
                val breakdown = projectRepository.computeStorageBreakdown(projectId)
                val latest = breakdown.pdfs.firstOrNull() ?: return@runCatching null
                val uri = projectRepository.getExportPdfUri(projectId, latest.fileName) ?: return@runCatching null
                uri to latest.fileName
            }
            val pair = result.getOrNull()
            if (pair != null) {
                _events.tryEmit(ProjectsHomeEvent.SharePdf(pair.first, pair.second))
            } else {
                val msg = result.exceptionOrNull()?.localizedMessage
                    ?: "No exported PDF yet. Open project to export a PDF."
                _events.tryEmit(ProjectsHomeEvent.ShowMessage(msg))
            }
        }
    }

    fun showMessage(message: String) {
        _events.tryEmit(ProjectsHomeEvent.ShowMessage(message))
    }
}
