package io.github.mathumaker.yaps.ui.project

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.core.model.StorageBreakdown
import io.github.mathumaker.yaps.core.model.formatByteSize
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import io.github.mathumaker.yaps.domain.PagePipelineOrchestrator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

data class ProjectDetailUiState(
    val projectId: String = "",
    val isLoading: Boolean = true,
    val isBusy: Boolean = false,
    val busyLabel: String? = null,
    val manifest: ProjectManifest? = null,
    val breakdown: StorageBreakdown? = null,
    val notFound: Boolean = false,
)

sealed interface ProjectDetailEvent {
    data class OpenPdf(val uri: Uri, val fileName: String) : ProjectDetailEvent
    data class SharePdf(val uri: Uri, val fileName: String) : ProjectDetailEvent
    data class ShowMessage(val message: String) : ProjectDetailEvent
}

@HiltViewModel
class ProjectDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val projectRepository: ProjectRepository,
    private val orchestrator: PagePipelineOrchestrator,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProjectDetailUiState())
    val uiState: StateFlow<ProjectDetailUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<ProjectDetailEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<ProjectDetailEvent> = _events.asSharedFlow()

    private val previewFileCache = ConcurrentHashMap<String, File>()
    private var observeJob: Job? = null
    private var boundProjectId: String = ""
    @Volatile
    private var isScreenVisible: Boolean = true
    @Volatile
    private var pendingBreakdownRefresh: Boolean = false

    init {
        val initialId = savedStateHandle.get<String>("projectId").orEmpty()
        if (initialId.isNotBlank()) {
            bind(initialId)
        }
    }

    fun onScreenResumed() {
        isScreenVisible = true
        pendingBreakdownRefresh = false
        refresh()
    }

    fun onScreenPaused() {
        isScreenVisible = false
    }

    fun bind(projectId: String) {
        if (projectId.isBlank()) return
        if (boundProjectId == projectId && observeJob?.isActive == true) {
            return
        }
        boundProjectId = projectId
        _uiState.update { it.copy(projectId = projectId, isLoading = it.manifest == null) }

        observeJob?.cancel()
        observeJob = viewModelScope.launch {
            var lastUpdatedAt: String? = null
            projectRepository.observeManifest(projectId).collect { manifest ->
                if (manifest != null) {
                    val changed = lastUpdatedAt != null && lastUpdatedAt != manifest.updatedAt
                    lastUpdatedAt = manifest.updatedAt
                    _uiState.update {
                        it.copy(
                            manifest = manifest,
                            notFound = false,
                        )
                    }
                    if (changed) {
                        if (isScreenVisible) {
                            val updatedBreakdown = runCatching {
                                projectRepository.computeStorageBreakdown(projectId)
                            }.getOrNull()
                            if (updatedBreakdown != null) {
                                _uiState.update { it.copy(breakdown = updatedBreakdown) }
                            }
                        } else {
                            pendingBreakdownRefresh = true
                        }
                    }
                }
            }
        }
        refresh()
    }

    fun refresh() {
        val id = boundProjectId
        if (id.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = it.manifest == null) }
            val loadedManifest = runCatching { projectRepository.loadManifest(id) }.getOrNull()
            if (loadedManifest == null) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        manifest = null,
                        breakdown = null,
                        notFound = true,
                    )
                }
                return@launch
            }
            val breakdown = runCatching { projectRepository.computeStorageBreakdown(id) }
                .onFailure { err ->
                    _events.tryEmit(
                        ProjectDetailEvent.ShowMessage(
                            err.localizedMessage ?: "Unable to inspect project storage.",
                        ),
                    )
                }
                .getOrNull()
            _uiState.update {
                it.copy(
                    isLoading = false,
                    manifest = loadedManifest,
                    breakdown = breakdown,
                    notFound = false,
                )
            }
        }
    }

    suspend fun resolvePreviewFile(page: PageEntry): File? {
        val id = boundProjectId
        if (id.isBlank()) return null
        val preferredRelPath = page.processed.file ?: page.sourceFile
        val cacheKey = "$id|${page.pageId}|$preferredRelPath"
        previewFileCache[cacheKey]?.let { cached ->
            if (cached.exists() && cached.isFile && cached.length() > 0L) {
                return cached
            }
        }
        val processedFile = page.processed.file?.let { rel ->
            runCatching { projectRepository.resolveReadableFile(id, rel) }.getOrNull()
        }
        val resolved = processedFile ?: runCatching {
            projectRepository.resolveReadableFile(id, page.sourceFile)
        }.getOrNull()

        if (resolved != null && resolved.exists() && resolved.isFile) {
            previewFileCache[cacheKey] = resolved
        }
        return resolved
    }

    /** "Take back on phone": clears the active PC Link lease on this scan. */
    fun takeBackFromPc() {
        val id = boundProjectId
        if (id.isBlank()) return
        viewModelScope.launch {
            runCatching { projectRepository.clearHostLease(id) }
                .onSuccess { updated ->
                    _uiState.update { it.copy(manifest = updated) }
                    _events.tryEmit(ProjectDetailEvent.ShowMessage("Back on the phone"))
                }
                .onFailure { err ->
                    _events.tryEmit(ProjectDetailEvent.ShowMessage(err.localizedMessage ?: "Could not take the scan back."))
                }
        }
    }

    fun renameProject(newName: String) {
        val id = boundProjectId
        val trimmed = newName.trim()
        if (id.isBlank() || trimmed.isBlank()) return
        viewModelScope.launch {
            val result = runCatching { projectRepository.renameProject(id, trimmed) }
            result.onSuccess { updated ->
                _uiState.update { it.copy(manifest = updated) }
                _events.tryEmit(ProjectDetailEvent.ShowMessage("Renamed to \"${updated.name}\""))
            }.onFailure { err ->
                _events.tryEmit(
                    ProjectDetailEvent.ShowMessage(
                        err.localizedMessage ?: "Failed to rename project.",
                    ),
                )
            }
        }
    }

    fun importImages(uris: List<Uri>) {
        val id = boundProjectId
        if (id.isBlank() || uris.isEmpty() || _uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBusy = true,
                    busyLabel = "Importing ${uris.size} ${if (uris.size == 1) "image" else "images"}…",
                )
            }
            val result = runCatching {
                val imported = projectRepository.importImageUris(id, uris)
                if (imported.isNotEmpty()) {
                    orchestrator.enqueuePendingBoxesForProject(
                        projectId = id,
                        activePageId = imported.firstOrNull()?.pageId,
                    )
                }
                imported
            }
            _uiState.update { it.copy(isBusy = false, busyLabel = null) }
            result.onSuccess { imported ->
                refresh()
                if (imported.isEmpty()) {
                    _events.tryEmit(ProjectDetailEvent.ShowMessage("No readable images were imported."))
                } else {
                    val word = if (imported.size == 1) "page" else "pages"
                    _events.tryEmit(ProjectDetailEvent.ShowMessage("Imported ${imported.size} $word into source/"))
                }
            }.onFailure { err ->
                _events.tryEmit(
                    ProjectDetailEvent.ShowMessage(
                        err.localizedMessage ?: "Failed to import images.",
                    ),
                )
            }
        }
    }

    fun openExportPdf(fileName: String) {
        val id = boundProjectId
        if (id.isBlank()) return
        viewModelScope.launch {
            val uri = runCatching { projectRepository.getExportPdfUri(id, fileName) }.getOrNull()
            if (uri != null) {
                _events.tryEmit(ProjectDetailEvent.OpenPdf(uri, fileName))
            } else {
                _events.tryEmit(ProjectDetailEvent.ShowMessage("Unable to locate $fileName."))
            }
        }
    }

    fun shareExportPdf(fileName: String) {
        val id = boundProjectId
        if (id.isBlank()) return
        viewModelScope.launch {
            val uri = runCatching { projectRepository.getExportPdfUri(id, fileName) }.getOrNull()
            if (uri != null) {
                _events.tryEmit(ProjectDetailEvent.SharePdf(uri, fileName))
            } else {
                _events.tryEmit(ProjectDetailEvent.ShowMessage("Unable to locate $fileName."))
            }
        }
    }

    // ---- Granular Storage Clear Operations (5 Modes) ----

    fun clearDeletedSourceImages() {
        runStorageClear(label = "Deleting soft-deleted originals…") { id ->
            val freed = projectRepository.clearDeletedSourceImages(id)
            "Deleted soft-deleted originals (${formatByteSize(freed)} freed)"
        }
    }

    fun clearAllSourceImages() {
        runStorageClear(label = "Deleting all source originals…") { id ->
            val freed = projectRepository.clearAllSourceImages(id)
            previewFileCache.clear()
            "Deleted all originals in source/ (${formatByteSize(freed)} freed)"
        }
    }

    fun clearDeletedProcessedImages() {
        runStorageClear(label = "Clearing deleted renders…") { id ->
            val freed = projectRepository.clearDeletedProcessedImages(id)
            "Cleared deleted renders (${formatByteSize(freed)} freed)"
        }
    }

    fun clearAllProcessedImages() {
        runStorageClear(label = "Clearing all processed renders…") { id ->
            val freed = projectRepository.clearAllProcessedImages(id)
            previewFileCache.clear()
            "Cleared all renders in processed/ (${formatByteSize(freed)} freed)"
        }
    }

    fun deleteExportPdf(fileName: String) {
        runStorageClear(label = "Deleting $fileName…") { id ->
            val freed = projectRepository.deleteExportPdf(id, fileName)
            "Deleted $fileName (${formatByteSize(freed)} freed)"
        }
    }

    fun showMessage(message: String) {
        _events.tryEmit(ProjectDetailEvent.ShowMessage(message))
    }

    private fun runStorageClear(
        label: String,
        action: suspend (String) -> String,
    ) {
        val id = boundProjectId
        if (id.isBlank() || _uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyLabel = label) }
            val result = runCatching { action(id) }
            _uiState.update { it.copy(isBusy = false, busyLabel = null) }
            result.onSuccess { message ->
                refresh()
                _events.tryEmit(ProjectDetailEvent.ShowMessage(message))
            }.onFailure { err ->
                _events.tryEmit(
                    ProjectDetailEvent.ShowMessage(
                        err.localizedMessage ?: "Storage cleanup failed.",
                    ),
                )
            }
        }
    }
}
