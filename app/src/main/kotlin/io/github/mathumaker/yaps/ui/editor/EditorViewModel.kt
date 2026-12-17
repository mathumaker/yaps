package io.github.mathumaker.yaps.ui.editor

import android.os.SystemClock
import android.util.Log
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.mathumaker.yaps.core.cv.AdaptiveCropNudger
import io.github.mathumaker.yaps.core.model.AsyncStageStatus
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.DewarpEngineMode
import io.github.mathumaker.yaps.core.model.DewarpMeshData
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.EditTab
import io.github.mathumaker.yaps.core.model.ExportCheckpoint
import io.github.mathumaker.yaps.core.model.ExportCodec
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportSettings
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.PageSizeMode
import io.github.mathumaker.yaps.core.model.PageWorkStage
import io.github.mathumaker.yaps.core.model.ProcessedRecord
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.core.model.TextUnskewMode
import io.github.mathumaker.yaps.core.model.MaskLayer
import io.github.mathumaker.yaps.core.model.mask
import io.github.mathumaker.yaps.core.model.maskFiles
import io.github.mathumaker.yaps.core.model.formatByteSize
import io.github.mathumaker.yaps.core.pdf.EstimateStage
import io.github.mathumaker.yaps.core.pdf.ExportCheckpointStore
import io.github.mathumaker.yaps.core.pdf.ExportPhase
import io.github.mathumaker.yaps.core.pdf.ExportRequest
import io.github.mathumaker.yaps.core.pdf.LivePdfSizeEstimator
import io.github.mathumaker.yaps.core.pdf.ResumablePdfExporter
import io.github.mathumaker.yaps.core.pipeline.PriorityTier
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import io.github.mathumaker.yaps.core.storage.SettingsRepository
import io.github.mathumaker.yaps.domain.AndroidPdfPageEncoder
import io.github.mathumaker.yaps.domain.PagePipelineOrchestrator
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import io.github.mathumaker.yaps.link.LinkEditorHooks
import io.github.mathumaker.yaps.link.LinkEditorRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/** Pages rendered at the same time during PDF export (see [ExportRequest.encodeConcurrency]). */
private const val EXPORT_ENCODE_CONCURRENCY = 2
private const val TAG = "YapsEditor"

/** Progress of leaving the editor (Save & Back / Discard). [fraction] null = indeterminate. */
data class ExitProgress(val label: String, val fraction: Float?)

/**
 * Undoable subtle notification emitted when [AdaptiveCropNudger] adjusts remaining same-parity pages
 * to match the user's consistent crop pattern.
 */
data class AdaptiveCropNudgeNotice(
    val batchId: Long,
    val message: String,
    val actionLabel: String = "Undo",
)

@HiltViewModel
class EditorViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val projectRepository: ProjectRepository,
    private val settingsRepository: SettingsRepository,
    private val orchestrator: PagePipelineOrchestrator,
    private val androidPdfPageEncoder: AndroidPdfPageEncoder,
    private val livePdfSizeEstimator: LivePdfSizeEstimator,
    private val linkEditorRegistry: LinkEditorRegistry,
) : ViewModel(),
    CropTabCallbacks,
    RefineTabCallbacks,
    FiltersTabCallbacks,
    ArrangeTabCallbacks,
    ExportTabCallbacks {

    private val _uiState = MutableStateFlow(EditorUiState())
    val uiState: StateFlow<EditorUiState> = _uiState.asStateFlow()

    private val _isExiting = MutableStateFlow(false)
    val isExiting: StateFlow<Boolean> = _isExiting.asStateFlow()

    /** Blocking "Saving…" overlay while leaving the editor; null when not exiting. */
    private val _exitProgress = MutableStateFlow<ExitProgress?>(null)
    val exitProgress: StateFlow<ExitProgress?> = _exitProgress.asStateFlow()

    /** Subtle undoable banner when adaptive crop nudging adjusts remaining same-parity pages. */
    private val _adaptiveCropNudgeNotice = MutableStateFlow<AdaptiveCropNudgeNotice?>(null)
    val adaptiveCropNudgeNotice: StateFlow<AdaptiveCropNudgeNotice?> = _adaptiveCropNudgeNotice.asStateFlow()

    private var currentProjectId: String = ""
    private var initialPageIdToApply: String = ""
    private var hasAppliedInitialManifest: Boolean = false
    private var userModifiedExportSettings: Boolean = false
    private var userSelectedFingerMethod: Boolean = false
    private var cachedCheckpoint: ExportCheckpoint? = null
    private var sessionEntryManifest: ProjectManifest? = null
    private val sessionEntryMaskSnapshots = ConcurrentHashMap<String, ByteArray>()
    private var snapshotMasksJob: Job? = null

    private var observeManifestJob: Job? = null
    private var observeSettingsJob: Job? = null
    private var observeOrchestratorJob: Job? = null
    private var estimatorJob: Job? = null
    private var resolveFilesJob: Job? = null
    private var exportJob: Job? = null
    private var filterAdjustJob: Job? = null

    @Volatile
    private var pendingExportCancelMessage: String? = null

    private val resolvedPathCache = ConcurrentHashMap<String, File>()
    private val pendingPageMutationJobs = ConcurrentHashMap<String, Job>()
    private val pendingProjectMutationJobs = ConcurrentHashMap.newKeySet<Job>()
    private val pendingFilterCommits = ConcurrentHashMap<String, (PageEntry) -> FilterConfig>()
    private val pendingUnskewFeedbackIds = ConcurrentHashMap.newKeySet<String>()
    private val buildingSnapFieldIds = ConcurrentHashMap.newKeySet<String>()
    private val preFullFrameCropSnapshots = ConcurrentHashMap<String, CropData>()

    private data class AdaptiveNudgeUndoBatch(
        val batchId: Long,
        val parity: Int,
        val previousCropsByPageId: Map<String, CropData>,
    )

    private val adaptiveNudgeMutex = Mutex()
    private val autoNudgedPageIds = ConcurrentHashMap.newKeySet<String>()
    private val userEditedPageIdsAfterNudge = ConcurrentHashMap.newKeySet<String>()
    private val dismissedNudgeParities = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var lastAdaptiveNudgeBatch: AdaptiveNudgeUndoBatch? = null
    private var adaptiveNudgeBatchCounter: Long = 0L

    @Volatile
    private var lastResolveSignature: List<String> = emptyList()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            cleanupLeftoverExportTempFiles()
        }
    }

    private fun cleanupLeftoverExportTempFiles() {
        runCatching {
            val exportTempDir = File(appContext.filesDir, "pdf_exports")
            if (exportTempDir.isDirectory) {
                exportTempDir.listFiles()?.forEach { file ->
                    if (file.isFile && (file.name.endsWith(".pdf") || file.name.endsWith(".tmp"))) {
                        file.delete()
                    }
                }
            }
            val legacyTempDir = File(appContext.cacheDir, "pdf_exports")
            if (legacyTempDir.isDirectory) {
                legacyTempDir.deleteRecursively()
            }
        }
    }

    fun initialize(
        projectId: String,
        initialTab: String = EditTab.CROP.name,
        initialPageId: String = "",
    ) {
        val targetTab = EditTab.entries.firstOrNull {
            it.name.equals(initialTab.trim(), ignoreCase = true)
        } ?: EditTab.CROP

        if (currentProjectId == projectId && observeManifestJob != null) {
            _uiState.update { state ->
                val targetIndex = if (initialPageId.isNotBlank()) {
                    state.activePages.indexOfFirst { it.pageId == initialPageId }
                        .takeIf { it >= 0 } ?: state.currentPageIndex
                } else {
                    state.currentPageIndex
                }
                state.copy(activeTab = targetTab, currentPageIndex = targetIndex)
            }
            updateViewportFocus(_uiState.value.activePages, _uiState.value.currentPageIndex)
            orchestrator.updateStageFocus(stagesNeededFor(targetTab))
            // Re-entering the editor means any earlier exit finished navigating away.
            _isExiting.value = false
            _exitProgress.value = null
            return
        }

        currentProjectId = projectId
        initialPageIdToApply = initialPageId
        hasAppliedInitialManifest = false
        userModifiedExportSettings = false
        userSelectedFingerMethod = false
        cachedCheckpoint = null
        sessionEntryManifest = null
        snapshotMasksJob?.cancel()
        snapshotMasksJob = null
        sessionEntryMaskSnapshots.clear()
        lastResolveSignature = emptyList()
        _isExiting.value = false
        _exitProgress.value = null
        pendingExportCancelMessage = null
        resolvedPathCache.clear()
        pendingFilterCommits.clear()
        pendingUnskewFeedbackIds.clear()
        buildingSnapFieldIds.clear()
        preFullFrameCropSnapshots.clear()
        resetAdaptiveCropNudgeState()

        observeManifestJob?.cancel()
        observeSettingsJob?.cancel()
        observeOrchestratorJob?.cancel()
        estimatorJob?.cancel()
        resolveFilesJob?.cancel()
        exportJob?.cancel()
        filterAdjustJob?.cancel()

        _uiState.value = EditorUiState(
            projectId = projectId,
            activeTab = targetTab,
        )
        orchestrator.updateStageFocus(stagesNeededFor(targetTab))

        observeSettings()
        observeOrchestrator()
        observeProjectManifest(projectId)
        startLiveEstimatorObserver(projectId)
        registerWithPcLink(projectId)

        // Trigger initial manifest reconciliation, checkpoint check, and non-blocking boxing queue.
        viewModelScope.launch {
            runCatching { projectRepository.loadManifest(projectId) }
            val checkpoint = runCatching { projectRepository.loadExportCheckpoint(projectId) }.getOrNull()
            cachedCheckpoint = checkpoint
            if (checkpoint != null) {
                _uiState.update { state ->
                    val shouldRestoreSettings = !userModifiedExportSettings
                    state.copy(
                        hasResumableCheckpoint = true,
                        exportSettings = if (shouldRestoreSettings) checkpoint.settings else state.exportSettings,
                        exportFilename = if (shouldRestoreSettings && checkpoint.outputFileName.isNotBlank()) {
                            checkpoint.outputFileName
                        } else {
                            state.exportFilename
                        },
                    )
                }
            }

            val activeId = _uiState.value.currentPage?.pageId
                ?: initialPageId.takeIf { it.isNotBlank() }
            runCatching {
                orchestrator.enqueuePendingBoxesForProject(projectId, activeId)
            }
        }
    }

    private fun observeSettings() {
        observeSettingsJob = viewModelScope.launch {
            settingsRepository.settings.collect { settings ->
                _uiState.update { state ->
                    state.copy(
                        showPerspectiveGrid = settings.showPerspectiveGrid,
                        cropCornerAutoZoom = settings.cropCornerAutoZoom,
                        edgeSnapHapticsEnabled = settings.edgeSnapHapticsEnabled,
                        selectedFingerMethod = if (userSelectedFingerMethod) {
                            state.selectedFingerMethod
                        } else {
                            settings.defaultFingerMethod
                        },
                    )
                }
            }
        }
    }

    private fun observeOrchestrator() {
        observeOrchestratorJob = viewModelScope.launch {
            launch {
                var prevInProgress = emptyMap<String, PageWorkStage?>()
                orchestrator.pageStatuses.collect { statuses ->
                    _uiState.update { it.copy(pageStatuses = statuses) }
                    val nowInProgress = statuses
                        .filterValues { it.inProgress }
                        .mapValues { it.value.stage }
                    val newlyFinished = prevInProgress.keys - nowInProgress.keys
                    val anyRenderFinished = newlyFinished.any { id ->
                        val stage = prevInProgress[id]
                        stage == PageWorkStage.FILTER_RENDER || stage == PageWorkStage.FINGER_INPAINT
                    }
                    prevInProgress = nowInProgress
                    if (newlyFinished.isNotEmpty() && currentProjectId.isNotBlank()) {
                        for (id in newlyFinished) {
                            resolvedPathCache.remove("$currentProjectId|processed/page_${id}.jpg")
                        }
                        val st = _uiState.value
                        if (anyRenderFinished || st.activeTab == EditTab.ARRANGE || st.activeTab == EditTab.FILTERS) {
                            resolveFilesForActivePages(
                                projectId = currentProjectId,
                                pages = st.activePages,
                                focusIndex = st.currentPageIndex,
                                force = true,
                            )
                        }
                    }
                }
            }
            launch {
                orchestrator.batchSummary.collect { summary ->
                    _uiState.update { it.copy(batchSummary = summary) }
                }
            }
        }
    }

    private fun observeProjectManifest(projectId: String) {
        observeManifestJob = viewModelScope.launch {
            projectRepository.observeManifest(projectId).collect { manifest ->
                if (manifest == null) return@collect
                handleManifestUpdate(projectId, manifest)
            }
        }
    }

    private fun handleManifestUpdate(projectId: String, manifest: ProjectManifest) {
        val rawActivePages = manifest.activePages()
        // Overlay any uncommitted debounced filter/deshadow edits so background batch writes
        // on sibling pages can NEVER revert an in-progress filter or Deshadow toggle in the UI!
        val activePages = if (pendingFilterCommits.isEmpty()) {
            rawActivePages
        } else {
            rawActivePages.map { page ->
                val pendingTransform = pendingFilterCommits[page.pageId]
                if (pendingTransform != null) {
                    page.copy(filter = pendingTransform(page))
                } else {
                    page
                }
            }
        }
        val activeIdSet = activePages.mapTo(HashSet(activePages.size)) { it.pageId }
        val isFirstLoad = !hasAppliedInitialManifest
        hasAppliedInitialManifest = true
        if (isFirstLoad) {
            sessionEntryManifest = manifest
            snapshotMasksJob?.cancel()
            snapshotMasksJob = viewModelScope.launch(Dispatchers.IO) {
                for (maskPath in manifest.pages.flatMap { it.maskFiles() }) {
                    val maskFile = runCatching {
                        projectRepository.resolveReadableFile(projectId, maskPath)
                    }.getOrNull() ?: continue
                    if (maskFile.isFile && maskFile.length() > 0L) {
                        runCatching { maskFile.readBytes() }.getOrNull()?.let { bytes ->
                            sessionEntryMaskSnapshots[maskPath] = bytes
                        }
                    }
                }
            }
        }

        // Check completed Text Unskew jobs for feedback (especially fail-closed abstentions).
        var unskewFeedback: String? = null
        if (pendingUnskewFeedbackIds.isNotEmpty()) {
            for (page in manifest.pages) {
                if (page.pageId !in pendingUnskewFeedbackIds) continue
                val unskew = page.crop.textUnskew
                if (unskew.status == AsyncStageStatus.READY || unskew.status == AsyncStageStatus.FAILED) {
                    pendingUnskewFeedbackIds.remove(page.pageId)
                    unskewFeedback = if (unskew.mode == TextUnskewMode.ABSTAIN_UNCERTAIN || !unskew.reliable) {
                        unskew.abstainReason?.takeIf { it.isNotBlank() }
                            ?: "Text unskew abstained: uncertain text geometry"
                    } else {
                        String.format(
                            Locale.US,
                            "Aligned page to text lines (%.1f°)",
                            unskew.detectedSkewDegrees,
                        )
                    }
                }
            }
        }

        var resolvedPageIndex = 0
        _uiState.update { state ->
            val nextIndex = if (isFirstLoad && initialPageIdToApply.isNotBlank()) {
                activePages.indexOfFirst { it.pageId == initialPageIdToApply }
                    .takeIf { it >= 0 } ?: 0
            } else {
                state.currentPageIndex.coerceIn(0, (activePages.size - 1).coerceAtLeast(0))
            }
            resolvedPageIndex = nextIndex

            val nextExportSettings = if (isFirstLoad && !userModifiedExportSettings && cachedCheckpoint == null) {
                manifest.defaultExportSettings
            } else {
                state.exportSettings
            }

            state.copy(
                projectId = projectId,
                projectName = manifest.name,
                manifest = manifest,
                activePages = activePages,
                currentPageIndex = nextIndex,
                selectedArrangeIds = state.selectedArrangeIds.filter { it in activeIdSet },
                exportSettings = nextExportSettings,
                snackbarMessage = unskewFeedback ?: state.snackbarMessage,
            )
        }

        if (isFirstLoad) {
            if (_uiState.value.exportFilename.isBlank()) {
                viewModelScope.launch {
                    val suggested = runCatching {
                        projectRepository.suggestUniquePdfFileName(projectId, manifest.name)
                    }.getOrElse {
                        val safe = manifest.name.trim().ifBlank { "YAPS" }.replace(' ', '_')
                        "$safe.pdf"
                    }
                    _uiState.update { state ->
                        if (state.exportFilename.isBlank()) {
                            state.copy(exportFilename = suggested)
                        } else {
                            state
                        }
                    }
                }
            }
            val activeId = activePages.getOrNull(resolvedPageIndex)?.pageId
            viewModelScope.launch {
                runCatching { orchestrator.enqueuePendingBoxesForProject(projectId, activeId) }
            }
        }

        updateViewportFocus(activePages, resolvedPageIndex)
        resolveFilesForActivePages(projectId, activePages, resolvedPageIndex)
    }

    private fun resolveFilesForActivePages(
        projectId: String,
        pages: List<PageEntry>,
        focusIndex: Int,
        force: Boolean = false,
    ) {
        val signature = pages.map { p ->
            "${p.pageId}|${p.sourceFile}|${p.processed.file}|${p.processed.pipelineHash}|${p.computePipelineHash()}"
        }
        if (!force && resolveFilesJob?.isActive == true && lastResolveSignature == signature) {
            return
        }
        lastResolveSignature = signature
        resolveFilesJob?.cancel()
        resolveFilesJob = viewModelScope.launch(Dispatchers.IO) {
            if (pages.isEmpty()) {
                _uiState.update {
                    it.copy(
                        resolvedSourceFiles = emptyMap(),
                        resolvedProcessedFiles = emptyMap(),
                        resolvedThumbFiles = emptyMap(),
                    )
                }
                return@launch
            }

            val sourceMap = LinkedHashMap<String, File>(pages.size)
            val processedMap = LinkedHashMap<String, File>(pages.size)
            val thumbMap = LinkedHashMap<String, File>(pages.size)

            // Prioritize active page and immediate neighbors first for instant viewport rendering.
            val safeFocus = focusIndex.coerceIn(0, pages.lastIndex)
            val priorityIndices = listOf(safeFocus, safeFocus - 1, safeFocus + 1)
                .filter { it in pages.indices }
                .distinct()
            val prioritySet = priorityIndices.toHashSet()

            suspend fun resolvePage(page: PageEntry) {
                val srcFile = resolveCachedFile(projectId, page.sourceFile)
                    ?.takeIf { it.isFile && it.length() > 0L }
                if (srcFile != null) {
                    sourceMap[page.pageId] = srcFile
                }
                val procPath = page.processed.file
                val procFile = if (!procPath.isNullOrBlank()) {
                    resolveCachedFile(projectId, procPath)?.takeIf { it.isFile && it.length() > 0L }
                } else {
                    null
                }
                if (procFile != null) {
                    processedMap[page.pageId] = procFile
                }
                val persistentThumb = orchestrator.resolveThumbnailFile(projectId, page)
                    ?.takeIf { it.isFile && it.length() > 0L }
                val bestThumb = persistentThumb ?: procFile ?: srcFile
                if (bestThumb != null) {
                    thumbMap[page.pageId] = bestThumb
                }
            }

            for (idx in priorityIndices) {
                resolvePage(pages[idx])
            }
            // Publish fast partial update so active page renders immediately on large projects.
            _uiState.update { state ->
                state.copy(
                    resolvedSourceFiles = state.resolvedSourceFiles.filterValues { it.isFile && it.length() > 0L } + sourceMap,
                    resolvedProcessedFiles = state.resolvedProcessedFiles.filterValues { it.isFile && it.length() > 0L } + processedMap,
                    resolvedThumbFiles = state.resolvedThumbFiles.filterValues { it.isFile && it.length() > 0L } + thumbMap,
                )
            }

            for (idx in pages.indices) {
                if (idx in prioritySet) continue
                resolvePage(pages[idx])
            }

            _uiState.update { state ->
                state.copy(
                    resolvedSourceFiles = sourceMap.toMap(),
                    resolvedProcessedFiles = processedMap.toMap(),
                    resolvedThumbFiles = thumbMap.toMap(),
                )
            }
        }
    }

    private suspend fun resolveCachedFile(projectId: String, relativePath: String): File? {
        val cacheKey = "$projectId|$relativePath"
        val cached = resolvedPathCache[cacheKey]
        if (cached != null && cached.isFile && cached.length() > 0L) {
            return cached
        }
        resolvedPathCache.remove(cacheKey)
        val resolved = runCatching {
            projectRepository.resolveReadableFile(projectId, relativePath)
        }.getOrNull()
        if (resolved != null && resolved.isFile && resolved.length() > 0L) {
            resolvedPathCache[cacheKey] = resolved
            return resolved
        }
        return null
    }

    private fun updateViewportFocus(pages: List<PageEntry>, index: Int) {
        if (pages.isEmpty()) {
            orchestrator.updateViewportFocus(null, emptySet())
            return
        }
        val safeIdx = index.coerceIn(0, pages.lastIndex)
        val activeId = pages[safeIdx].pageId
        val adjacent = buildSet {
            if (safeIdx - 1 >= 0) add(pages[safeIdx - 1].pageId)
            if (safeIdx + 1 < pages.size) add(pages[safeIdx + 1].pageId)
        }
        orchestrator.updateViewportFocus(activeId, adjacent)
    }

    /**
     * Pipeline stages the given tab shows or depends on. After the current page, background work
     * for these stages runs first, e.g. in Refine, finger detection on other pages runs before
     * their filter renders (which finger removal would invalidate anyway).
     */
    private fun stagesNeededFor(tab: EditTab): Set<PageWorkStage> = when (tab) {
        EditTab.CROP -> setOf(PageWorkStage.BOXING, PageWorkStage.TEXT_UNSKEW)
        EditTab.REFINE -> setOf(
            PageWorkStage.BOXING,
            PageWorkStage.TEXT_UNSKEW,
            PageWorkStage.FINGER_DETECT,
            PageWorkStage.CONTENT_DETECT,
            PageWorkStage.FINGER_INPAINT,
        )
        EditTab.FILTERS, EditTab.ARRANGE, EditTab.EXPORT -> emptySet()
    }

    /** Ensures [pageId] is immediately focused as Tier-0 in the scheduler before enqueueing user edits. */
    private fun focusPageInScheduler(pageId: String) {
        val pages = _uiState.value.activePages
        val idx = pages.indexOfFirst { it.pageId == pageId }
        if (idx >= 0) {
            updateViewportFocus(pages, idx)
        } else {
            orchestrator.updateViewportFocus(pageId, emptySet())
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startLiveEstimatorObserver(projectId: String) {
        estimatorJob?.cancel()
        val pagesFlow = _uiState
            .map { it.activePages }
            .distinctUntilChangedBy { pages ->
                pages.map { Triple(it.pageId, it.sourceSizeBytes, it.computePipelineHash()) }
            }
        val settingsFlow = _uiState
            .map { it.exportSettings }
            .distinctUntilChanged()
        val triggerFlow = _uiState
            .map { (it.activeTab == EditTab.EXPORT) to it.exportSettings.configHash() }
            .distinctUntilChanged()

        estimatorJob = viewModelScope.launch {
            triggerFlow.flatMapLatest { (isExportTab, configHash) ->
                if (!isExportTab) {
                    emptyFlow()
                } else {
                    val cacheDir = runCatching {
                        projectRepository.getExportCacheDir(projectId, configHash)
                    }.getOrElse {
                        File(appContext.filesDir, "export_cache/$projectId/$configHash").apply { mkdirs() }
                    }
                    livePdfSizeEstimator.observeEstimate(
                        pagesFlow = pagesFlow,
                        settingsFlow = settingsFlow,
                        cacheDir = cacheDir,
                        encoder = androidPdfPageEncoder.encoderForProject(projectId),
                    ).catch { _ ->
                        // Keep error inside flatMapLatest so estimatorJob never dies on transient failures.
                        val snapshotPages = _uiState.value.activePages
                        val snapshotSettings = _uiState.value.exportSettings
                        if (snapshotPages.isNotEmpty()) {
                            val fallback = livePdfSizeEstimator.estimateInstant(snapshotPages, snapshotSettings)
                            emit(fallback.copy(stage = EstimateStage.CALIBRATED))
                        }
                    }
                }
            }.catch { _ ->
                // Outer safety net
            }.collect { estimate ->
                _uiState.update { it.copy(sizeEstimate = estimate) }
            }
        }
    }

    fun selectTab(tab: EditTab) {
        val prevTab = _uiState.value.activeTab
        _uiState.update { it.copy(activeTab = tab) }
        orchestrator.updateStageFocus(stagesNeededFor(tab))
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        val state = _uiState.value
        if (prevTab == EditTab.CROP && tab != EditTab.CROP) {
            _adaptiveCropNudgeNotice.value = null
        }
        if (prevTab == EditTab.FILTERS && tab != EditTab.FILTERS && pendingFilterCommits.isNotEmpty()) {
            filterAdjustJob?.cancel()
            launchProjectMutation {
                flushPendingFilterCommitsNow(projectId)
            }
        }
        when (tab) {
            EditTab.ARRANGE -> {
                resolveFilesForActivePages(
                    projectId = projectId,
                    pages = state.activePages,
                    focusIndex = state.currentPageIndex,
                    force = true,
                )
                viewModelScope.launch {
                    runCatching {
                        flushPendingFilterCommitsNow(projectId)
                        pendingPageMutationJobs.values.filter { it.isActive }.forEach { runCatching { it.join() } }
                        orchestrator.enqueueProgressiveProcessedWarmup(
                            projectId = projectId,
                            activePageId = state.currentPage?.pageId,
                        )
                    }
                }
            }

            EditTab.FILTERS -> {
                val current = state.currentPage
                viewModelScope.launch {
                    runCatching {
                        if (current != null) {
                            runCatching { pendingPageMutationJobs[current.pageId]?.join() }
                            val latestState = _uiState.value
                            val latestPage = latestState.activePages.firstOrNull { it.pageId == current.pageId } ?: current
                            val latestHash = latestPage.computePipelineHash()
                            if ((latestPage.processed.file == null || latestPage.processed.pipelineHash != latestHash) &&
                                latestState.pageStatuses[latestPage.pageId]?.inProgress != true
                            ) {
                                orchestrator.enqueueProcessedRender(
                                    projectId = projectId,
                                    pageId = latestPage.pageId,
                                    priority = PriorityTier.ACTIVE_PAGE,
                                    contentHash = latestHash,
                                )
                            }
                        }
                        orchestrator.enqueueProgressiveProcessedWarmup(
                            projectId = projectId,
                            activePageId = current?.pageId,
                        )
                    }
                }
            }

            else -> Unit
        }
    }

    private fun launchSerializedPageMutation(
        pageId: String,
        block: suspend () -> Unit,
    ): Job {
        val prev = pendingPageMutationJobs[pageId]
        val job = viewModelScope.launch {
            runCatching { prev?.join() }
            withContext(NonCancellable) {
                runCatching { block() }
            }
        }
        pendingPageMutationJobs[pageId] = job
        job.invokeOnCompletion {
            pendingPageMutationJobs.remove(pageId, job)
        }
        return job
    }

    private fun launchProjectMutation(block: suspend () -> Unit): Job {
        val job = viewModelScope.launch {
            withContext(NonCancellable) {
                runCatching { block() }
            }
        }
        pendingProjectMutationJobs.add(job)
        job.invokeOnCompletion {
            pendingProjectMutationJobs.remove(job)
        }
        return job
    }

    private suspend fun flushPendingFilterCommitsNow(projectId: String) {
        if (projectId.isBlank() || pendingFilterCommits.isEmpty()) return
        // One manifest write for every pending page (each updatePage is a full project.json
        // read + write, which on an SD-card master folder costs tens of ms per page).
        val batch = pendingFilterCommits.toMap()
        for (pageId in batch.keys) {
            runCatching { pendingPageMutationJobs[pageId]?.join() }
        }
        val updatedManifest = runCatching {
            projectRepository.updateManifest(projectId) { manifest ->
                manifest.copy(
                    pages = manifest.pages.map { page ->
                        val transform = batch[page.pageId] ?: return@map page
                        page.copy(filter = transform(page))
                    },
                )
            }
        }.getOrNull()
        for ((pageId, transform) in batch) {
            // Compare-and-remove ONLY the exact transform we just persisted so a newer rapid tap
            // arriving during disk I/O is never dropped, and incoming manifest updates during I/O
            // cannot revert the UI before persistence completes.
            pendingFilterCommits.remove(pageId, transform)
            val updatedPage = updatedManifest?.pages?.firstOrNull { it.pageId == pageId } ?: continue
            resolvedPathCache.remove("$projectId|processed/page_${pageId}.jpg")
            orchestrator.enqueueProcessedRender(
                projectId = projectId,
                pageId = pageId,
                priority = PriorityTier.ACTIVE_PAGE,
                stage = PageWorkStage.FILTER_RENDER,
                contentHash = updatedPage.computePipelineHash(),
            )
        }
    }

    /** Joins every in-flight page/project edit, reporting (finished, total) as they complete. */
    private suspend fun joinPendingMutations(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }) {
        var done = 0
        while (true) {
            val jobs = pendingPageMutationJobs.values.filter { it.isActive } +
                pendingProjectMutationJobs.filter { it.isActive }
            if (jobs.isEmpty()) break
            for (job in jobs) {
                onProgress(done, done + jobs.count { it.isActive })
                runCatching { job.join() }
                done++
            }
        }
        onProgress(done, done)
    }

    fun consumeSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    private fun postSnackbar(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    private fun resetAdaptiveCropNudgeState() {
        autoNudgedPageIds.clear()
        userEditedPageIdsAfterNudge.clear()
        dismissedNudgeParities.clear()
        lastAdaptiveNudgeBatch = null
        _adaptiveCropNudgeNotice.value = null
    }

    private fun markPageManuallyTouched(pageId: String) {
        autoNudgedPageIds.remove(pageId)
        if (lastAdaptiveNudgeBatch?.previousCropsByPageId?.containsKey(pageId) == true) {
            userEditedPageIdsAfterNudge.add(pageId)
        }
    }

    fun consumeAdaptiveCropNudgeNotice(batchId: Long) {
        _adaptiveCropNudgeNotice.update { current ->
            if (current?.batchId == batchId) null else current
        }
    }

    fun onUndoAdaptiveCropNudge() {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        val batch = lastAdaptiveNudgeBatch ?: return
        lastAdaptiveNudgeBatch = null
        _adaptiveCropNudgeNotice.value = null
        dismissedNudgeParities.add(batch.parity)

        launchProjectMutation {
            adaptiveNudgeMutex.withLock {
                if (currentProjectId != projectId) return@withLock
                val skippedIds = userEditedPageIdsAfterNudge.toSet()
                val toRestore = batch.previousCropsByPageId.filterKeys { it !in skippedIds }
                val restoredIds = mutableListOf<String>()
                val maskReprojectEntries = mutableListOf<Triple<PageEntry, NormalizedQuad, NormalizedQuad>>()

                if (toRestore.isNotEmpty()) {
                    runCatching {
                        projectRepository.updateManifest(projectId) { latest ->
                            restoredIds.clear()
                            maskReprojectEntries.clear()
                            latest.copy(
                                pages = latest.pages.map { page ->
                                    val prevCrop = toRestore[page.pageId] ?: return@map page
                                    val curQuad = page.crop.resolvedActiveQuad()
                                    val restoredCrop = page.crop.copy(
                                        activeCandidateId = prevCrop.activeCandidateId,
                                        customQuad = prevCrop.customQuad,
                                        manualEdited = prevCrop.manualEdited,
                                        dewarpMesh = prevCrop.dewarpMesh,
                                    )
                                    restoredIds.add(page.pageId)
                                    if (page.maskFiles().isNotEmpty()) {
                                        maskReprojectEntries.add(
                                            Triple(page, curQuad, restoredCrop.resolvedActiveQuad()),
                                        )
                                    }
                                    page.copy(crop = restoredCrop)
                                },
                            )
                        }
                    }
                }

                for (targetId in restoredIds) {
                    autoNudgedPageIds.remove(targetId)
                    orchestrator.forgetBaseCropSnapshot(projectId, targetId)
                    orchestrator.cancelPageWork(targetId, PageWorkStage.TEXT_UNSKEW)
                    orchestrator.cancelPageWork(targetId, PageWorkStage.FILTER_RENDER)
                    orchestrator.clearEphemeralRefinedCache(projectId, targetId)
                    resolvedPathCache.remove("$projectId|processed/page_${targetId}.jpg")
                }
                for ((page, oldQuad, newQuad) in maskReprojectEntries) {
                    runCatching {
                        orchestrator.reprojectOrClearMaskForCropChange(
                            projectId = projectId,
                            pageId = page.pageId,
                            oldQuad = oldQuad,
                            oldRotationDegrees = page.rotationDegrees,
                            newQuad = newQuad,
                            newRotationDegrees = page.rotationDegrees,
                        )
                    }
                }
                userEditedPageIdsAfterNudge.clear()
                if (restoredIds.isNotEmpty()) {
                    postSnackbar("Restored original crops")
                }
            }
        }
    }

    private suspend fun maybeApplyAdaptiveCropNudges(projectId: String, triggerPageId: String) {
        adaptiveNudgeMutex.withLock {
            if (currentProjectId != projectId || _isExiting.value) return
            pendingPageMutationJobs.values.filter { it.isActive }.forEach { runCatching { it.join() } }
            val manifest = runCatching { projectRepository.getCachedManifestOrLoad(projectId) }.getOrNull()
                ?: return
            val activePages = manifest.activePages()
            val triggerIndex = activePages.indexOfFirst { it.pageId == triggerPageId }
            if (triggerIndex < 0) return

            val plan = AdaptiveCropNudger.computeNudges(
                activePages = activePages,
                triggerPageIndex = triggerIndex,
                alreadyNudgedPageIds = autoNudgedPageIds.toSet(),
                dismissedParities = dismissedNudgeParities.toSet(),
            )
            if (plan.nudges.isEmpty()) return

            val plannedById = plan.nudges.associateBy { it.pageId }
            val appliedPrevCrops = LinkedHashMap<String, CropData>()
            val maskReprojectEntries = mutableListOf<Triple<PageEntry, NormalizedQuad, NormalizedQuad>>()

            runCatching {
                projectRepository.updateManifest(projectId) { latest ->
                    appliedPrevCrops.clear()
                    maskReprojectEntries.clear()
                    latest.copy(
                        pages = latest.pages.map { page ->
                            val planned = plannedById[page.pageId] ?: return@map page
                            val c0Id = page.crop.candidates.firstOrNull()?.id
                            val stillEligible = !page.isDeleted &&
                                page.pageId !in autoNudgedPageIds &&
                                !page.crop.manualEdited &&
                                page.crop.status == AsyncStageStatus.READY &&
                                page.crop.dewarpMesh == null &&
                                (page.crop.activeCandidateId == null || page.crop.activeCandidateId == c0Id)
                            if (!stillEligible) return@map page

                            val oldQuad = page.crop.resolvedActiveQuad()
                            val updatedCrop = when (planned.tier) {
                                AdaptiveCropNudger.NudgeTier.CANDIDATE_RESELECT -> page.crop.copy(
                                    activeCandidateId = planned.selectedCandidateId,
                                    customQuad = null,
                                    manualEdited = false,
                                    dewarpMesh = null,
                                )
                                AdaptiveCropNudger.NudgeTier.EDGE_NUDGE -> page.crop.copy(
                                    customQuad = planned.nudgedQuad,
                                    manualEdited = true,
                                    dewarpMesh = null,
                                )
                            }
                            appliedPrevCrops[page.pageId] = page.crop
                            if (page.maskFiles().isNotEmpty()) {
                                maskReprojectEntries.add(
                                    Triple(page, oldQuad, updatedCrop.resolvedActiveQuad()),
                                )
                            }
                            page.copy(crop = updatedCrop)
                        },
                    )
                }
            }.onFailure { return }

            if (appliedPrevCrops.isEmpty()) return

            for (targetId in appliedPrevCrops.keys) {
                autoNudgedPageIds.add(targetId)
                preFullFrameCropSnapshots.remove(targetId)
                orchestrator.forgetBaseCropSnapshot(projectId, targetId)
                orchestrator.cancelPageWork(targetId, PageWorkStage.TEXT_UNSKEW)
                orchestrator.cancelPageWork(targetId, PageWorkStage.FILTER_RENDER)
                orchestrator.clearEphemeralRefinedCache(projectId, targetId)
                resolvedPathCache.remove("$projectId|processed/page_${targetId}.jpg")
            }
            for ((page, oldQuad, newQuad) in maskReprojectEntries) {
                runCatching {
                    orchestrator.reprojectOrClearMaskForCropChange(
                        projectId = projectId,
                        pageId = page.pageId,
                        oldQuad = oldQuad,
                        oldRotationDegrees = page.rotationDegrees,
                        newQuad = newQuad,
                        newRotationDegrees = page.rotationDegrees,
                    )
                }
            }

            userEditedPageIdsAfterNudge.clear()
            val batchId = ++adaptiveNudgeBatchCounter
            lastAdaptiveNudgeBatch = AdaptiveNudgeUndoBatch(
                batchId = batchId,
                parity = plan.parity,
                previousCropsByPageId = appliedPrevCrops.toMap(),
            )
            // 0-based parity 0 corresponds to 1-based pages 1, 3, 5... ("odd");
            // 0-based parity 1 corresponds to 1-based pages 2, 4, 6... ("even").
            val parityLabel = if (plan.parity == 0) "odd" else "even"
            val count = appliedPrevCrops.size
            val pageWord = if (count == 1) "page" else "pages"
            _adaptiveCropNudgeNotice.value = AdaptiveCropNudgeNotice(
                batchId = batchId,
                message = "Adjusted $count remaining $parityLabel $pageWord to match your crop",
            )
        }
    }

    // ---- Shared Page Selection (Crop / Refine / Filters) ----

    override fun onPageSelected(index: Int) {
        val pages = _uiState.value.activePages
        if (pages.isEmpty()) return
        val clamped = index.coerceIn(0, pages.lastIndex)
        if (_uiState.value.currentPageIndex == clamped) return
        _uiState.update { it.copy(currentPageIndex = clamped) }
        updateViewportFocus(pages, clamped)
    }

    // ---- CropTabCallbacks ----

    override fun onSelectCandidate(pageId: String, candidateId: String) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        markPageManuallyTouched(pageId)
        preFullFrameCropSnapshots.remove(pageId)
        orchestrator.forgetBaseCropSnapshot(projectId, pageId)
        orchestrator.cancelPageWork(pageId, PageWorkStage.TEXT_UNSKEW)
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        orchestrator.clearEphemeralRefinedCache(projectId, pageId)
        resolvedPathCache.remove("$projectId|processed/page_${pageId}.jpg")

        val prevPage = _uiState.value.activePages.firstOrNull { it.pageId == pageId }
        val oldQuad = prevPage?.crop?.resolvedActiveQuad()
        val oldRot = prevPage?.rotationDegrees ?: 0
        val firstCandId = prevPage?.crop?.candidates?.firstOrNull()?.id
        val shouldCheckAdaptiveNudge = candidateId != CropData.TEXT_UNSKEW_CANDIDATE_ID &&
            firstCandId != null &&
            candidateId != firstCandId

        // Immediate optimistic UI update so candidate switches never flicker
        _uiState.update { state ->
            state.copy(
                activePages = state.activePages.map { p ->
                    if (p.pageId == pageId) {
                        p.copy(
                            crop = p.crop.copy(
                                activeCandidateId = candidateId,
                                manualEdited = false,
                                dewarpMesh = null,
                            ),
                        )
                    } else {
                        p
                    }
                },
            )
        }
        launchSerializedPageMutation(pageId) {
            val updatedManifest = projectRepository.updatePage(projectId, pageId) { page ->
                page.copy(
                    crop = page.crop.copy(
                        activeCandidateId = candidateId,
                        manualEdited = false,
                        dewarpMesh = null,
                    ),
                )
            }
            val updatedPage = updatedManifest.pages.firstOrNull { it.pageId == pageId }
            if (updatedPage != null && oldQuad != null) {
                orchestrator.reprojectOrClearMaskForCropChange(
                    projectId = projectId,
                    pageId = pageId,
                    oldQuad = oldQuad,
                    oldRotationDegrees = oldRot,
                    newQuad = updatedPage.crop.resolvedActiveQuad(),
                    newRotationDegrees = updatedPage.rotationDegrees,
                )
            }
            val refreshed = projectRepository.loadManifest(projectId)?.pages?.firstOrNull { it.pageId == pageId }
                ?: updatedPage
            orchestrator.enqueueProcessedRender(
                projectId = projectId,
                pageId = pageId,
                priority = PriorityTier.ACTIVE_PAGE,
                contentHash = refreshed?.computePipelineHash(),
            )
            if (shouldCheckAdaptiveNudge) {
                launchProjectMutation {
                    maybeApplyAdaptiveCropNudges(projectId = projectId, triggerPageId = pageId)
                }
            }
        }
    }

    override fun onCommitManualQuad(pageId: String, quad: NormalizedQuad) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        markPageManuallyTouched(pageId)
        val clamped = quad.clamped()
        preFullFrameCropSnapshots.remove(pageId)
        orchestrator.forgetBaseCropSnapshot(projectId, pageId)
        orchestrator.cancelPageWork(pageId, PageWorkStage.TEXT_UNSKEW)
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        orchestrator.clearEphemeralRefinedCache(projectId, pageId)
        resolvedPathCache.remove("$projectId|processed/page_${pageId}.jpg")

        val prevPage = _uiState.value.activePages.firstOrNull { it.pageId == pageId }
        val oldQuad = prevPage?.crop?.resolvedActiveQuad()
        val oldRot = prevPage?.rotationDegrees ?: 0

        // Optimistically commit in-memory immediately to completely eliminate drag release snap-back!
        _uiState.update { state ->
            state.copy(
                activePages = state.activePages.map { p ->
                    if (p.pageId == pageId) {
                        p.copy(
                            crop = p.crop.copy(
                                customQuad = clamped,
                                manualEdited = true,
                                dewarpMesh = null,
                            ),
                        )
                    } else {
                        p
                    }
                },
            )
        }

        launchSerializedPageMutation(pageId) {
            val updatedManifest = projectRepository.updatePage(projectId, pageId) { page ->
                page.copy(
                    crop = page.crop.copy(
                        customQuad = clamped,
                        manualEdited = true,
                        dewarpMesh = null,
                    ),
                )
            }
            val updatedPage = updatedManifest.pages.firstOrNull { it.pageId == pageId }
            if (updatedPage != null && oldQuad != null) {
                orchestrator.reprojectOrClearMaskForCropChange(
                    projectId = projectId,
                    pageId = pageId,
                    oldQuad = oldQuad,
                    oldRotationDegrees = oldRot,
                    newQuad = clamped,
                    newRotationDegrees = updatedPage.rotationDegrees,
                )
            }
            val refreshed = projectRepository.loadManifest(projectId)?.pages?.firstOrNull { it.pageId == pageId }
                ?: updatedPage
            orchestrator.enqueueProcessedRender(
                projectId = projectId,
                pageId = pageId,
                priority = PriorityTier.ACTIVE_PAGE,
                contentHash = refreshed?.computePipelineHash(),
            )
            launchProjectMutation {
                maybeApplyAdaptiveCropNudges(projectId = projectId, triggerPageId = pageId)
            }
        }
    }

    override fun onToggleShowAllBoxes() {
        _uiState.update { it.copy(showAllCandidateBoxes = !it.showAllCandidateBoxes) }
    }

    override fun onRotatePage(pageId: String) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        orchestrator.cancelPageWork(pageId, PageWorkStage.TEXT_UNSKEW)
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        orchestrator.clearEphemeralRefinedCache(projectId, pageId)
        resolvedPathCache.remove("$projectId|processed/page_${pageId}.jpg")

        val prevPage = _uiState.value.activePages.firstOrNull { it.pageId == pageId }
        val oldQuad = prevPage?.crop?.resolvedActiveQuad()
        val oldRot = prevPage?.rotationDegrees ?: 0

        _uiState.update { state ->
            state.copy(
                activePages = state.activePages.map { p ->
                    if (p.pageId == pageId) {
                        val rotatedMesh = p.crop.dewarpMesh?.takeIf { it.isValid() }?.rotated90Cw()
                        p.copy(
                            rotationDegrees = (p.rotationDegrees + 90) % 360,
                            crop = if (rotatedMesh != null) p.crop.copy(dewarpMesh = rotatedMesh) else p.crop,
                        )
                    } else {
                        p
                    }
                },
            )
        }

        launchSerializedPageMutation(pageId) {
            val updatedManifest = projectRepository.updatePage(projectId, pageId) { page ->
                val rotatedMesh = page.crop.dewarpMesh?.takeIf { it.isValid() }?.rotated90Cw()
                page.copy(
                    rotationDegrees = (page.rotationDegrees + 90) % 360,
                    crop = if (rotatedMesh != null) page.crop.copy(dewarpMesh = rotatedMesh) else page.crop,
                )
            }
            val updatedPage = updatedManifest.pages.firstOrNull { it.pageId == pageId }
            if (updatedPage != null && oldQuad != null) {
                orchestrator.reprojectOrClearMaskForCropChange(
                    projectId = projectId,
                    pageId = pageId,
                    oldQuad = oldQuad,
                    oldRotationDegrees = oldRot,
                    newQuad = updatedPage.crop.resolvedActiveQuad(),
                    newRotationDegrees = updatedPage.rotationDegrees,
                )
            }
            val refreshed = projectRepository.loadManifest(projectId)?.pages?.firstOrNull { it.pageId == pageId }
                ?: updatedPage
            orchestrator.enqueueProcessedRender(
                projectId = projectId,
                pageId = pageId,
                priority = PriorityTier.ACTIVE_PAGE,
                contentHash = refreshed?.computePipelineHash(),
            )
        }
    }

    /**
     * Toggle Full-Frame Crop:
     * Tapping "Full" expands to FULL_FRAME while remembering the previous crop (including customQuad and dewarpMesh);
     * tapping "Full" again restores the saved previous crop (or best detected candidate)!
     */
    override fun onResetFullFrame(pageId: String) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        markPageManuallyTouched(pageId)
        orchestrator.cancelPageWork(pageId, PageWorkStage.TEXT_UNSKEW)
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        orchestrator.clearEphemeralRefinedCache(projectId, pageId)
        resolvedPathCache.remove("$projectId|processed/page_${pageId}.jpg")

        val prevPage = _uiState.value.activePages.firstOrNull { it.pageId == pageId } ?: return
        val oldQuad = prevPage.crop.resolvedActiveQuad()
        val oldRot = prevPage.rotationDegrees
        val isCurrentlyFull = prevPage.crop.dewarpMesh?.isValid() != true &&
            oldQuad.maxCornerDistanceTo(NormalizedQuad.FULL_FRAME) < 0.01f

        val nextCrop: CropData = if (isCurrentlyFull) {
            val saved = preFullFrameCropSnapshots.remove(pageId)
            if (saved != null) {
                prevPage.crop.copy(
                    activeCandidateId = saved.activeCandidateId,
                    customQuad = saved.customQuad,
                    manualEdited = saved.manualEdited,
                    dewarpMesh = saved.dewarpMesh,
                )
            } else {
                val bestCand = prevPage.crop.candidates.firstOrNull()
                if (bestCand != null) {
                    prevPage.crop.copy(
                        activeCandidateId = bestCand.id,
                        customQuad = null,
                        manualEdited = false,
                        dewarpMesh = null,
                    )
                } else {
                    prevPage.crop.copy(
                        customQuad = NormalizedQuad.DEFAULT_INSET,
                        manualEdited = true,
                        activeCandidateId = null,
                        dewarpMesh = null,
                    )
                }
            }
        } else {
            preFullFrameCropSnapshots[pageId] = prevPage.crop
            prevPage.crop.copy(
                customQuad = NormalizedQuad.FULL_FRAME,
                manualEdited = true,
                activeCandidateId = null,
                dewarpMesh = null,
            )
        }

        // Immediate optimistic UI update
        _uiState.update { state ->
            state.copy(
                activePages = state.activePages.map { p ->
                    if (p.pageId == pageId) p.copy(crop = nextCrop) else p
                },
            )
        }

        launchSerializedPageMutation(pageId) {
            val updatedManifest = projectRepository.updatePage(projectId, pageId) { page ->
                page.copy(
                    crop = page.crop.copy(
                        activeCandidateId = nextCrop.activeCandidateId,
                        customQuad = nextCrop.customQuad,
                        manualEdited = nextCrop.manualEdited,
                        dewarpMesh = nextCrop.dewarpMesh,
                    ),
                )
            }
            val updatedPage = updatedManifest.pages.firstOrNull { it.pageId == pageId }
            if (updatedPage != null) {
                orchestrator.reprojectOrClearMaskForCropChange(
                    projectId = projectId,
                    pageId = pageId,
                    oldQuad = oldQuad,
                    oldRotationDegrees = oldRot,
                    newQuad = updatedPage.crop.resolvedActiveQuad(),
                    newRotationDegrees = updatedPage.rotationDegrees,
                )
            }
            val refreshed = projectRepository.loadManifest(projectId)?.pages?.firstOrNull { it.pageId == pageId }
                ?: updatedPage
            orchestrator.enqueueProcessedRender(
                projectId = projectId,
                pageId = pageId,
                priority = PriorityTier.ACTIVE_PAGE,
                contentHash = refreshed?.computePipelineHash(),
            )
        }
    }

    override fun onSoftDeletePage(pageId: String) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        launchProjectMutation {
            projectRepository.softDeletePages(projectId, setOf(pageId))
            postSnackbar("Page removed (original kept in storage)")
        }
    }

    override fun onTriggerTextUnskew(pageId: String) {
        onTriggerDewarp(pageId, DewarpEngineMode.CLASSICAL_SPLINE)
    }

    override fun onTriggerTextUnskewAll() {
        onTriggerDewarpAll(DewarpEngineMode.CLASSICAL_SPLINE)
    }

    override fun onTriggerDewarp(pageId: String, engineMode: DewarpEngineMode) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        if (engineMode == DewarpEngineMode.NONE) {
            onClearDewarpMesh(pageId)
            return
        }
        val state = _uiState.value
        val activePage = state.activePages.firstOrNull { it.pageId == pageId }
        val activeMesh = activePage?.crop?.dewarpMesh
        val status = state.pageStatuses[pageId]
        val unskewInProgress = status?.stage == PageWorkStage.TEXT_UNSKEW && status.inProgress
        if (unskewInProgress || (activeMesh != null && activeMesh.isValid() && activeMesh.mode == engineMode)) {
            onClearDewarpMesh(pageId)
            return
        }
        // Cancel any stale bulk render currently occupying this pageId so Dewarp starts immediately.
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        viewModelScope.launch {
            runCatching { pendingPageMutationJobs[pageId]?.join() }
            orchestrator.enqueueDewarp(
                projectId = projectId,
                pageId = pageId,
                engineMode = engineMode,
                priority = PriorityTier.ACTIVE_PAGE,
            ) { result ->
                if (result.message.isNotBlank()) {
                    postSnackbar(result.message)
                }
            }
        }
    }

    override fun onTriggerDewarpAll(engineMode: DewarpEngineMode) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        val state = _uiState.value
        val count = state.activePages.size
        if (count == 0) return
        viewModelScope.launch {
            runCatching {
                pendingPageMutationJobs.values.filter { it.isActive }.forEach { runCatching { it.join() } }
                postSnackbar(
                    "Running ${engineMode.displayName} on $count ${if (count == 1) "page" else "pages"}...",
                )
                orchestrator.enqueueDewarpAll(
                    projectId = projectId,
                    engineMode = engineMode,
                    activePageId = state.currentPage?.pageId,
                    onComplete = { outcome ->
                        val parts = buildList {
                            if (outcome.aligned > 0) add("${outcome.aligned} dewarped")
                            if (outcome.straight > 0) add("${outcome.straight} already flat")
                            if (outcome.skipped > 0) add("${outcome.skipped} skipped")
                        }
                        val summary = if (parts.isEmpty()) {
                            "${outcome.engineMode.displayName} complete"
                        } else {
                            "${outcome.engineMode.displayName} (${outcome.total}): ${parts.joinToString(", ")}"
                        }
                        postSnackbar(summary)
                    },
                )
            }
        }
    }

    override fun onCommitDewarpMesh(pageId: String, mesh: DewarpMeshData?) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        if (mesh == null || !mesh.isValid()) {
            onClearDewarpMesh(pageId)
            return
        }
        markPageManuallyTouched(pageId)
        preFullFrameCropSnapshots.remove(pageId)
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        orchestrator.clearEphemeralRefinedCache(projectId, pageId)
        resolvedPathCache.remove("$projectId|processed/page_${pageId}.jpg")

        val prevPage = _uiState.value.activePages.firstOrNull { it.pageId == pageId }
        val oldQuad = prevPage?.crop?.resolvedActiveQuad()
        val oldRot = prevPage?.rotationDegrees ?: 0

        _uiState.update { state ->
            state.copy(
                activePages = state.activePages.map { p ->
                    if (p.pageId == pageId) {
                        p.copy(crop = p.crop.copy(dewarpMesh = mesh))
                    } else {
                        p
                    }
                },
            )
        }

        launchSerializedPageMutation(pageId) {
            val updatedManifest = projectRepository.updatePage(projectId, pageId) { page ->
                page.copy(crop = page.crop.copy(dewarpMesh = mesh))
            }
            val updatedPage = updatedManifest.pages.firstOrNull { it.pageId == pageId }
            if (updatedPage != null && oldQuad != null) {
                orchestrator.reprojectOrClearMaskForCropChange(
                    projectId = projectId,
                    pageId = pageId,
                    oldQuad = oldQuad,
                    oldRotationDegrees = oldRot,
                    newQuad = updatedPage.crop.resolvedActiveQuad(),
                    newRotationDegrees = updatedPage.rotationDegrees,
                )
            }
            val refreshed = projectRepository.loadManifest(projectId)?.pages?.firstOrNull { it.pageId == pageId }
                ?: updatedPage
            orchestrator.enqueueProcessedRender(
                projectId = projectId,
                pageId = pageId,
                priority = PriorityTier.ACTIVE_PAGE,
                contentHash = refreshed?.computePipelineHash(),
            )
        }
    }

    override fun onClearDewarpMesh(pageId: String) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        preFullFrameCropSnapshots.remove(pageId)
        orchestrator.cancelPageWork(pageId, PageWorkStage.TEXT_UNSKEW)
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        orchestrator.clearEphemeralRefinedCache(projectId, pageId)
        val prevProcessedFile = _uiState.value.activePages
            .firstOrNull { it.pageId == pageId }
            ?.processed
            ?.file
        resolvedPathCache.remove("$projectId|processed/page_${pageId}.jpg")
        if (!prevProcessedFile.isNullOrBlank()) {
            resolvedPathCache.remove("$projectId|$prevProcessedFile")
        }

        _uiState.update { state ->
            state.copy(
                activePages = state.activePages.map { p ->
                    if (p.pageId == pageId) {
                        p.copy(crop = p.crop.copy(dewarpMesh = null))
                    } else {
                        p
                    }
                },
            )
        }
        launchSerializedPageMutation(pageId) {
            orchestrator.clearDewarpMesh(projectId, pageId)
            resolvedPathCache.remove("$projectId|processed/page_${pageId}.jpg")
            postSnackbar("Switched to flat crop")
        }
    }

    override fun onRequestSnapField(pageId: String) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        if (_uiState.value.snapFields.containsKey(pageId)) return
        if (!buildingSnapFieldIds.add(pageId)) return

        val page = _uiState.value.activePages.firstOrNull { it.pageId == pageId }
        if (page == null) {
            buildingSnapFieldIds.remove(pageId)
            return
        }
        viewModelScope.launch {
            try {
                val field = orchestrator.buildSnapTargetField(projectId, page)
                _uiState.update { state ->
                    state.copy(snapFields = state.snapFields + (pageId to field))
                }
            } finally {
                buildingSnapFieldIds.remove(pageId)
            }
        }
    }

    // ---- RefineTabCallbacks ----

    override fun onStartSingleFingerEdit(pageId: String, layer: MaskLayer) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        _uiState.update {
            it.copy(
                fingerEditActive = true,
                fingerReviewBatchMode = false,
                fingerEditTargetPageId = pageId,
                fingerEditLayer = layer,
            )
        }
        val page = _uiState.value.activePages.firstOrNull { it.pageId == pageId } ?: return
        val m = page.mask(layer)
        if (m.detectionStatus != AsyncStageStatus.READY || m.maskFile == null) {
            orchestrator.enqueueFingerDetect(
                projectId = projectId,
                pageId = pageId,
                priority = PriorityTier.ACTIVE_PAGE,
                layer = layer,
            )
        }
    }

    override fun onStartBatchFingerReview(preserveManualMasks: Boolean, layer: MaskLayer) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        val state = _uiState.value
        val keptManual = if (preserveManualMasks) state.manuallyEditedMaskCount(layer) else 0
        _uiState.update {
            it.copy(
                fingerEditActive = true,
                fingerReviewBatchMode = true,
                fingerEditTargetPageId = null,
                fingerEditLayer = layer,
            )
        }
        viewModelScope.launch {
            runCatching {
                val scanned = orchestrator.enqueueFingerDetectAll(
                    projectId = projectId,
                    activePageId = state.currentPage?.pageId,
                    preserveManualMasks = preserveManualMasks,
                    layer = layer,
                )
                val what = if (layer == MaskLayer.CONTENT) "for content" else "for fingers"
                val msg = when {
                    scanned == 0 && keptManual > 0 ->
                        "Kept all $keptManual manually edited ${if (keptManual == 1) "mask" else "masks"}"
                    keptManual > 0 ->
                        "Scanning $scanned ${if (scanned == 1) "page" else "pages"} (preserving $keptManual manual)"
                    else ->
                        "Scanning $scanned ${if (scanned == 1) "page" else "pages"} $what"
                }
                postSnackbar(msg)
            }
        }
    }

    override fun onSwitchSingleEditToBatchMode(editedPageId: String, draftMaskBitmap: Bitmap?) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        val method = _uiState.value.selectedFingerMethod
        val layer = _uiState.value.fingerEditLayer
        val draftCopy = draftMaskBitmap
            ?.takeIf { !it.isRecycled }
            ?.copy(draftMaskBitmap.config ?: Bitmap.Config.ALPHA_8, false)
        _uiState.update {
            it.copy(
                fingerEditActive = true,
                fingerReviewBatchMode = true,
                fingerEditTargetPageId = null,
            )
        }
        val saveJob = if (draftCopy != null) {
            launchSerializedPageMutation(editedPageId) {
                try {
                    orchestrator.saveEditedMask(
                        projectId = projectId,
                        pageId = editedPageId,
                        maskBitmap = draftCopy,
                        method = method,
                        enableAndRender = false,
                        layer = layer,
                    )
                } finally {
                    if (!draftCopy.isRecycled) draftCopy.recycle()
                }
            }
        } else {
            null
        }
        viewModelScope.launch {
            runCatching {
                saveJob?.join()
                val scanned = orchestrator.enqueueFingerDetectAll(
                    projectId = projectId,
                    activePageId = _uiState.value.currentPage?.pageId ?: editedPageId,
                    preserveManualMasks = true,
                    skipAlreadyDetected = true,
                    layer = layer,
                )
                val msg = if (scanned > 0) {
                    "Multi-page edit active · scanning $scanned remaining ${if (scanned == 1) "page" else "pages"}"
                } else {
                    "Switched to Multi-Page ${layer.displayName}"
                }
                postSnackbar(msg)
            }
        }
    }

    override fun onCancelFingerEdit() {
        _uiState.update {
            it.copy(
                fingerEditActive = false,
                fingerReviewBatchMode = false,
                fingerEditTargetPageId = null,
            )
        }
    }

    override fun onSelectFingerMethod(method: FingerRemovalMethod) {
        userSelectedFingerMethod = true
        _uiState.update { it.copy(selectedFingerMethod = method) }
    }

    override fun onSaveMaskAndInpaint(
        pageId: String,
        maskBitmap: Bitmap,
        method: FingerRemovalMethod,
    ) {
        val projectId = currentProjectId
        if (projectId.isBlank() || maskBitmap.isRecycled) return
        focusPageInScheduler(pageId)
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        val copy = maskBitmap.copy(maskBitmap.config ?: Bitmap.Config.ALPHA_8, false) ?: return
        val layer = _uiState.value.fingerEditLayer
        _uiState.update {
            it.copy(
                fingerEditActive = false,
                fingerReviewBatchMode = false,
                fingerEditTargetPageId = null,
                selectedFingerMethod = method,
            )
        }
        launchSerializedPageMutation(pageId) {
            try {
                orchestrator.saveEditedMask(
                    projectId = projectId,
                    pageId = pageId,
                    maskBitmap = copy,
                    method = method,
                    enableAndRender = true,
                    layer = layer,
                )
                postSnackbar("Applying ${method.displayName} in background")
            } finally {
                if (!copy.isRecycled) copy.recycle()
            }
        }
    }

    override fun onSaveBatchMaskDraft(pageId: String, maskBitmap: Bitmap) {
        val projectId = currentProjectId
        if (projectId.isBlank() || maskBitmap.isRecycled) return
        val copy = maskBitmap.copy(maskBitmap.config ?: Bitmap.Config.ALPHA_8, false) ?: return
        val method = _uiState.value.selectedFingerMethod
        val layer = _uiState.value.fingerEditLayer
        launchSerializedPageMutation(pageId) {
            try {
                orchestrator.saveEditedMask(
                    projectId = projectId,
                    pageId = pageId,
                    maskBitmap = copy,
                    method = method,
                    enableAndRender = false,
                    layer = layer,
                )
            } finally {
                if (!copy.isRecycled) copy.recycle()
            }
        }
    }

    override fun onApplyBatchFingerRemoval() {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        val state = _uiState.value
        val method = state.selectedFingerMethod
        _uiState.update {
            it.copy(
                fingerEditActive = false,
                fingerReviewBatchMode = false,
                fingerEditTargetPageId = null,
            )
        }
        launchProjectMutation {
            pendingPageMutationJobs.values.filter { it.isActive }.forEach { runCatching { it.join() } }
            orchestrator.applyBatchFingerRemoval(
                projectId = projectId,
                method = method,
                activePageId = state.currentPage?.pageId,
                layer = state.fingerEditLayer,
            )
            postSnackbar(
                if (state.fingerEditLayer == MaskLayer.CONTENT) "Isolating content across reviewed pages"
                else "Removing fingers across reviewed pages",
            )
        }
    }

    override suspend fun loadRefinePreviewBitmap(page: PageEntry, applyInpainting: Boolean): Bitmap? {
        val projectId = currentProjectId
        if (projectId.isBlank()) return null
        return orchestrator.renderRefinePreviewBitmap(
            projectId = projectId,
            page = page,
            applyInpainting = applyInpainting,
            maxDim = 1400,
        )
    }

    override suspend fun loadMaskForPage(page: PageEntry): Bitmap? {
        val projectId = currentProjectId
        if (projectId.isBlank()) return null
        return orchestrator.loadFingerMask(projectId, page, _uiState.value.fingerEditLayer)
    }

    // ---- FiltersTabCallbacks ----

    override fun onSelectFilter(pageId: String, filterId: DocumentFilterId) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        // Optimistic immediate UI update for instant live in-memory preview without waiting for disk!
        _uiState.update { state ->
            state.copy(
                activePages = state.activePages.map { page ->
                    if (page.pageId == pageId) {
                        page.copy(filter = page.filter.copy(filterId = filterId))
                    } else {
                        page
                    }
                },
            )
        }
        val nextFilter = _uiState.value.activePages.firstOrNull { it.pageId == pageId }?.filter
        scheduleDebouncedFilterCommit(projectId, pageId) { page ->
            nextFilter ?: page.filter.copy(filterId = filterId)
        }
    }

    override fun onToggleDeshadow(pageId: String) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        orchestrator.cancelPageWork(pageId, PageWorkStage.FILTER_RENDER)
        val current = _uiState.value.activePages.firstOrNull { it.pageId == pageId } ?: return
        val wasLegacyDeshadow = current.filter.filterId == DocumentFilterId.DEEP_DESHADOW
        val nextDeshadow = if (wasLegacyDeshadow) false else !current.filter.deshadowEnabled
        val nextFilterId = if (wasLegacyDeshadow) DocumentFilterId.MAGIC_COLOR else current.filter.filterId

        _uiState.update { state ->
            state.copy(
                activePages = state.activePages.map { page ->
                    if (page.pageId == pageId) {
                        page.copy(
                            filter = page.filter.copy(
                                filterId = nextFilterId,
                                deshadowEnabled = nextDeshadow,
                            ),
                        )
                    } else {
                        page
                    }
                },
            )
        }
        val nextFilter = _uiState.value.activePages.firstOrNull { it.pageId == pageId }?.filter
        scheduleDebouncedFilterCommit(projectId, pageId) { page ->
            nextFilter ?: page.filter.copy(
                filterId = nextFilterId,
                deshadowEnabled = nextDeshadow,
            )
        }
    }

    override fun onUpdateFilterAdjustments(
        pageId: String,
        intensity: Float,
        contrast: Float,
        brightness: Float,
    ) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        focusPageInScheduler(pageId)
        val clampedIntensity = intensity.coerceIn(0f, 1f)
        val clampedContrast = contrast.coerceIn(-1f, 1f)
        val clampedBrightness = brightness.coerceIn(-1f, 1f)

        // Immediate optimistic UI update for smooth 120fps slider responsiveness.
        _uiState.update { state ->
            state.copy(
                activePages = state.activePages.map { page ->
                    if (page.pageId == pageId) {
                        page.copy(
                            filter = page.filter.copy(
                                intensity = clampedIntensity,
                                contrast = clampedContrast,
                                brightness = clampedBrightness,
                            ),
                        )
                    } else {
                        page
                    }
                },
            )
        }
        val nextFilter = _uiState.value.activePages.firstOrNull { it.pageId == pageId }?.filter
        scheduleDebouncedFilterCommit(projectId, pageId) { page ->
            nextFilter ?: page.filter.copy(
                intensity = clampedIntensity,
                contrast = clampedContrast,
                brightness = clampedBrightness,
            )
        }
    }

    private fun scheduleDebouncedFilterCommit(
        projectId: String,
        pageId: String,
        transformFilter: (PageEntry) -> FilterConfig,
    ) {
        pendingFilterCommits[pageId] = transformFilter
        filterAdjustJob?.cancel()
        filterAdjustJob = viewModelScope.launch {
            // Debounce disk writes while user explores filters/sliders (live preview is computed in memory!)
            delay(260L)
            withContext(NonCancellable) {
                flushPendingFilterCommitsNow(projectId)
            }
        }
    }

    override suspend fun loadPreFilterBitmapForFilters(page: PageEntry): Bitmap? {
        val projectId = currentProjectId
        if (projectId.isBlank()) return null
        return orchestrator.renderRefinePreviewBitmap(
            projectId = projectId,
            page = page,
            applyInpainting = true,
            maxDim = 1800,
        )
    }

    override suspend fun renderLiveFilterBitmap(
        basePreFilterBitmap: Bitmap,
        config: FilterConfig,
    ): Bitmap {
        return orchestrator.computeLiveFilterPreview(basePreFilterBitmap, config)
    }

    override fun peekCachedFilteredPreview(
        page: PageEntry,
        overrideFilter: FilterConfig?,
    ): Bitmap? {
        val projectId = currentProjectId
        if (projectId.isBlank()) return null
        return orchestrator.peekCachedFilteredPreview(projectId, page, overrideFilter)
    }

    override suspend fun loadFilteredPreviewForFilters(
        page: PageEntry,
        overrideFilter: FilterConfig?,
    ): Bitmap? {
        val projectId = currentProjectId
        if (projectId.isBlank()) return null
        return orchestrator.renderFilteredPreviewBitmap(
            projectId = projectId,
            page = page,
            overrideFilter = overrideFilter,
            maxDim = 1800,
        )
    }

    override fun onApplyFilterToAll(filterConfig: FilterConfig) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        filterAdjustJob?.cancel()
        pendingFilterCommits.clear()
        val state = _uiState.value
        val pageCount = state.activePages.size
        if (pageCount == 0) return
        _uiState.update { current ->
            current.copy(
                activePages = current.activePages.map { page ->
                    page.copy(filter = filterConfig)
                },
            )
        }
        launchProjectMutation {
            pendingPageMutationJobs.values.filter { it.isActive }.forEach { runCatching { it.join() } }
            orchestrator.applyFilterToAll(
                projectId = projectId,
                filterConfig = filterConfig,
                activePageId = state.currentPage?.pageId,
            )
            postSnackbar(
                "Applied ${filterConfig.filterId.displayName} to $pageCount " +
                    if (pageCount == 1) "page" else "pages",
            )
        }
    }

    override fun onApplyDeshadowToAll(enabled: Boolean) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        filterAdjustJob?.cancel()
        pendingFilterCommits.clear()
        val state = _uiState.value
        val pageCount = state.activePages.size
        if (pageCount == 0) return
        _uiState.update { current ->
            current.copy(
                activePages = current.activePages.map { page ->
                    val migratedId = if (page.filter.filterId == DocumentFilterId.DEEP_DESHADOW) {
                        DocumentFilterId.ORIGINAL
                    } else {
                        page.filter.filterId
                    }
                    page.copy(
                        filter = page.filter.copy(
                            filterId = migratedId,
                            deshadowEnabled = enabled,
                        ),
                    )
                },
            )
        }
        launchProjectMutation {
            pendingPageMutationJobs.values.filter { it.isActive }.forEach { runCatching { it.join() } }
            orchestrator.applyDeshadowToAll(
                projectId = projectId,
                enabled = enabled,
                activePageId = state.currentPage?.pageId,
            )
            postSnackbar(
                "Deshadow ${if (enabled) "enabled" else "disabled"} on $pageCount " +
                    if (pageCount == 1) "page" else "pages",
            )
        }
    }

    // ---- ArrangeTabCallbacks ----

    override fun onSetColumns(cols: Int) {
        _uiState.update { it.copy(arrangeColumns = cols.coerceIn(1, io.github.mathumaker.yaps.ui.editor.arrange.MAX_ARRANGE_COLUMNS)) }
    }

    override fun onStepColumns(delta: Int) {
        _uiState.update { it.copy(arrangeColumns = (it.arrangeColumns + delta).coerceIn(1, io.github.mathumaker.yaps.ui.editor.arrange.MAX_ARRANGE_COLUMNS)) }
    }

    override fun onToggleSelection(pageId: String) {
        _uiState.update { state ->
            val next = if (pageId in state.selectedArrangeIds) {
                state.selectedArrangeIds - pageId
            } else {
                state.selectedArrangeIds + pageId
            }
            state.copy(selectedArrangeIds = next)
        }
    }

    override fun onSetSelection(pageIds: List<String>) {
        val distinct = pageIds.distinct()
        _uiState.update { it.copy(selectedArrangeIds = distinct) }
    }

    override fun onClearSelection() {
        _uiState.update { it.copy(selectedArrangeIds = emptyList()) }
    }

    override fun onReorderPages(orderedPageIds: List<String>) {
        val projectId = currentProjectId
        if (projectId.isBlank() || orderedPageIds.isEmpty()) return

        // Optimistically reorder in memory to eliminate snap-back flicker during disk commit.
        val currentFocusedId = _uiState.value.currentPage?.pageId
        _uiState.update { state ->
            val byId = state.activePages.associateBy { it.pageId }
            val reordered = buildList(state.activePages.size) {
                val seen = HashSet<String>(orderedPageIds.size)
                for (id in orderedPageIds) {
                    val entry = byId[id] ?: continue
                    if (seen.add(id)) add(entry.copy(order = size))
                }
                for (entry in state.activePages) {
                    if (seen.add(entry.pageId)) add(entry.copy(order = size))
                }
            }
            val nextIdx = currentFocusedId
                ?.let { id -> reordered.indexOfFirst { it.pageId == id } }
                ?.takeIf { it >= 0 }
                ?: state.currentPageIndex.coerceIn(0, (reordered.size - 1).coerceAtLeast(0))
            state.copy(
                activePages = reordered,
                currentPageIndex = nextIdx,
            )
        }

        launchProjectMutation {
            projectRepository.reorderActivePages(projectId, orderedPageIds)
        }
    }

    override fun onSoftDeleteSelected() {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        val toDelete = _uiState.value.selectedArrangeIds.toSet()
        if (toDelete.isEmpty()) return
        _uiState.update { it.copy(selectedArrangeIds = emptyList()) }
        launchProjectMutation {
            projectRepository.softDeletePages(projectId, toDelete)
            postSnackbar(
                "Deleted ${toDelete.size} ${if (toDelete.size == 1) "page" else "pages"} (recoverable)",
            )
        }
    }

    override fun onOpenPageInFilters(pageId: String) {
        val pages = _uiState.value.activePages
        val idx = pages.indexOfFirst { it.pageId == pageId }
        if (idx < 0) return
        onPageSelected(idx)
        selectTab(EditTab.FILTERS)
    }

    // ---- ExportTabCallbacks ----

    override fun onSelectProfile(profile: ExportProfile) {
        userModifiedExportSettings = true
        val next = ExportSettings.forProfile(profile)
        updateExportSettings(next)
    }

    override fun onUpdateDpi(dpi: Int) {
        userModifiedExportSettings = true
        val next = _uiState.value.exportSettings.copy(
            dpi = dpi,
            profile = ExportProfile.CUSTOM,
        )
        updateExportSettings(next)
    }

    override fun onUpdateQuality(quality: Int) {
        userModifiedExportSettings = true
        val next = _uiState.value.exportSettings.copy(
            quality = quality.coerceIn(10, 100),
            profile = ExportProfile.CUSTOM,
        )
        updateExportSettings(next)
    }

    override fun onSelectCodec(codec: ExportCodec) {
        userModifiedExportSettings = true
        val next = _uiState.value.exportSettings.copy(
            codec = codec,
            profile = ExportProfile.CUSTOM,
        )
        updateExportSettings(next)
    }

    override fun onSelectPageSizeMode(mode: PageSizeMode) {
        userModifiedExportSettings = true
        val next = _uiState.value.exportSettings.copy(
            pageSizeMode = mode,
            profile = ExportProfile.CUSTOM,
        )
        updateExportSettings(next)
    }

    private fun updateExportSettings(next: ExportSettings) {
        val cp = cachedCheckpoint
        val nextHash = next.configHash()
        val resumeMatches = cp != null && cp.configHash == nextHash
        _uiState.update {
            it.copy(
                exportSettings = next,
                lastExportedRecord = null,
                hasResumableCheckpoint = resumeMatches,
            )
        }
        val projectId = currentProjectId
        if (projectId.isNotBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    projectRepository.pruneStaleExportCaches(projectId, keepConfigHash = nextHash)
                }
            }
        }
    }

    override fun onUpdateFilename(name: String) {
        _uiState.update {
            it.copy(
                exportFilename = name,
                lastExportedRecord = null,
            )
        }
    }

    override fun onStartExport() {
        val projectId = currentProjectId
        if (projectId.isBlank() || exportJob?.isActive == true) return
        val state = _uiState.value
        if (state.activePages.isEmpty()) {
            postSnackbar("No pages to export")
            return
        }
        val rawName = state.exportFilename.trim()
            .ifBlank { "${state.projectName.ifBlank { "YAPS" }}.pdf" }
        val targetFileName = if (rawName.lowercase(Locale.US).endsWith(".pdf")) rawName else "$rawName.pdf"

        viewModelScope.launch {
            val exists = runCatching {
                projectRepository.exportFileExists(projectId, targetFileName)
            }.getOrDefault(false)
            if (exists) {
                val suggested = runCatching {
                    projectRepository.suggestUniquePdfFileName(projectId, targetFileName)
                }.getOrElse {
                    val base = targetFileName.removeSuffix(".pdf").removeSuffix(".PDF")
                    "${base}_2.pdf"
                }
                _uiState.update {
                    it.copy(
                        pendingExportOverwritePrompt = ExportOverwritePrompt(
                            requestedFileName = targetFileName,
                            suggestedUniqueName = suggested,
                        ),
                    )
                }
            } else {
                executeExportWithFileName(targetFileName)
            }
        }
    }

    override fun onConfirmExportOverwrite() {
        val prompt = _uiState.value.pendingExportOverwritePrompt ?: return
        _uiState.update { it.copy(pendingExportOverwritePrompt = null) }
        executeExportWithFileName(prompt.requestedFileName)
    }

    override fun onConfirmExportUniqueName() {
        val prompt = _uiState.value.pendingExportOverwritePrompt ?: return
        _uiState.update {
            it.copy(
                pendingExportOverwritePrompt = null,
                exportFilename = prompt.suggestedUniqueName,
            )
        }
        executeExportWithFileName(prompt.suggestedUniqueName)
    }

    override fun onDismissExportOverwritePrompt() {
        _uiState.update { it.copy(pendingExportOverwritePrompt = null) }
    }

    private fun executeExportWithFileName(targetFileName: String) {
        val projectId = currentProjectId
        if (projectId.isBlank() || exportJob?.isActive == true) return
        val state = _uiState.value
        val pages = state.activePages
        if (pages.isEmpty()) {
            postSnackbar("No pages to export")
            return
        }

        val settings = state.exportSettings
        val configHash = settings.configHash()

        // Pause live Stage-2 sample estimator while exporting so it never contends on `.export_cache`
        estimatorJob?.cancel()
        estimatorJob = null

        exportJob = viewModelScope.launch {
            val exportTempDir = File(appContext.filesDir, "pdf_exports").apply { mkdirs() }
            val tempPdfFile = File(exportTempDir, "export_${projectId}_${System.nanoTime()}.pdf")
            try {
                // Flush any in-flight crop/dewarp/mask/filter edits before reading canonical pages
                // so the exported PDF always reflects the exact persisted state with zero dropped edits.
                val inFlightMutations = pendingPageMutationJobs.values.filter { it.isActive }
                for (job in inFlightMutations) {
                    runCatching { job.join() }
                }
                runCatching { flushPendingFilterCommitsNow(projectId) }
                val exportPages = runCatching {
                    projectRepository.loadManifest(projectId)?.activePages()
                }.getOrNull()?.takeIf { it.isNotEmpty() } ?: pages

                // Persist latest preferred export settings on manifest.
                runCatching {
                    projectRepository.updateManifest(projectId) { manifest ->
                        manifest.copy(defaultExportSettings = settings)
                    }
                }

                val existingCheckpoint = runCatching {
                    projectRepository.loadExportCheckpoint(projectId)
                }.getOrNull()?.takeIf { it.configHash == configHash }

                val exportId = existingCheckpoint?.exportId ?: "exp_${projectId}_$configHash"
                val cacheDir = projectRepository.getExportCacheDir(projectId, configHash)

                val checkpointStore = object : ExportCheckpointStore {
                    override suspend fun loadCheckpoint(exportId: String): ExportCheckpoint? {
                        return projectRepository.loadExportCheckpoint(projectId)
                    }

                    override suspend fun saveCheckpoint(checkpoint: ExportCheckpoint) {
                        projectRepository.saveExportCheckpoint(projectId, checkpoint)
                        cachedCheckpoint = checkpoint
                    }

                    override suspend fun clearCheckpoint(exportId: String) {
                        projectRepository.clearExportCheckpoint(projectId, configHash)
                        cachedCheckpoint = null
                    }
                }

                val exporter = ResumablePdfExporter.create(
                    pageEncoder = androidPdfPageEncoder.encoderForProject(projectId),
                    checkpointStore = checkpointStore,
                )

                val request = ExportRequest(
                    exportId = exportId,
                    pages = exportPages,
                    settings = settings,
                    cacheDir = cacheDir,
                    outputFile = tempPdfFile,
                    documentTitle = state.projectName.ifBlank { "YAPS Document" },
                    checkpointIntervalPages = 1,
                    cleanCacheOnCompletion = false,
                    // Two pages in flight overlap one page's single-threaded decode / inpaint / JPEG
                    // with the other's multi-core warp + filter; output bytes are unchanged.
                    encodeConcurrency = EXPORT_ENCODE_CONCURRENCY,
                )

                exporter.export(request).collect { progress ->
                    if (progress.phase == ExportPhase.COMPLETED) {
                        val committed = projectRepository.commitExportedPdf(
                            projectId = projectId,
                            tempPdfFile = tempPdfFile,
                            pdfFileName = targetFileName,
                            profile = settings.profile,
                            pageCount = exportPages.size,
                        )
                        withContext(Dispatchers.IO) {
                            if (tempPdfFile.exists()) tempPdfFile.delete()
                        }
                        runCatching {
                            projectRepository.clearExportCheckpoint(projectId, configHash = null)
                        }
                        runCatching {
                            projectRepository.pruneStaleExportCaches(projectId, keepConfigHash = configHash)
                        }
                        orchestrator.clearEphemeralRefinedCache(projectId)
                        cachedCheckpoint = null
                        // Clear exportJob BEFORE emitting completed UI state so tapping Re-export
                        // immediately is never dropped while the finally block cleans up!
                        exportJob = null
                        val committedName = committed.file.substringAfterLast('/')
                        _uiState.update {
                            it.copy(
                                exportProgress = null,
                                lastExportedRecord = committed,
                                hasResumableCheckpoint = false,
                                exportFilename = committedName,
                                snackbarMessage = "Exported $committedName (${formatByteSize(committed.sizeBytes)})",
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(
                                exportProgress = progress,
                                lastExportedRecord = null,
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                val cancelMsg = pendingExportCancelMessage
                    ?: "Export cancelled — encoded pages cached for resume"
                pendingExportCancelMessage = null
                val checkpoint = runCatching { projectRepository.loadExportCheckpoint(projectId) }.getOrNull()
                cachedCheckpoint = checkpoint
                _uiState.update {
                    it.copy(
                        exportProgress = null,
                        hasResumableCheckpoint = checkpoint != null,
                        snackbarMessage = cancelMsg,
                    )
                }
            } catch (t: Throwable) {
                val checkpoint = runCatching { projectRepository.loadExportCheckpoint(projectId) }.getOrNull()
                cachedCheckpoint = checkpoint
                _uiState.update {
                    it.copy(
                        exportProgress = null,
                        hasResumableCheckpoint = checkpoint != null,
                        snackbarMessage = "Export failed: ${t.message ?: "Unexpected error"}",
                    )
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (tempPdfFile.exists()) tempPdfFile.delete()
                }
                if (currentProjectId == projectId) {
                    startLiveEstimatorObserver(projectId)
                }
            }
        }
    }

    override fun onCancelExport() {
        pendingExportCancelMessage = null
        exportJob?.cancel()
    }

    fun onPauseExportFromBack() {
        pendingExportCancelMessage = "Export paused — progress saved"
        exportJob?.cancel()
    }

    fun flushPendingCommitsBeforeNavigation(onReady: () -> Unit) {
        val projectId = currentProjectId
        if (projectId.isBlank() || _isExiting.value) {
            onReady()
            return
        }
        viewModelScope.launch {
            withContext(NonCancellable) {
                filterAdjustJob?.cancel()
                flushPendingFilterCommitsNow(projectId)
                while (true) {
                    val pageJobs = pendingPageMutationJobs.values.filter { it.isActive }
                    val projJobs = pendingProjectMutationJobs.filter { it.isActive }
                    if (pageJobs.isEmpty() && projJobs.isEmpty()) break
                    pageJobs.forEach { runCatching { it.join() } }
                    projJobs.forEach { runCatching { it.join() } }
                }
            }
            onReady()
        }
    }

    fun flushPendingCommitsInPlace() {
        val projectId = currentProjectId
        if (projectId.isBlank() || _isExiting.value) return
        viewModelScope.launch {
            withContext(NonCancellable) {
                filterAdjustJob?.cancel()
                flushPendingFilterCommitsNow(projectId)
                while (true) {
                    val pageJobs = pendingPageMutationJobs.values.filter { it.isActive }
                    val projJobs = pendingProjectMutationJobs.filter { it.isActive }
                    if (pageJobs.isEmpty() && projJobs.isEmpty()) break
                    pageJobs.forEach { runCatching { it.join() } }
                    projJobs.forEach { runCatching { it.join() } }
                }
                orchestrator.launchProgressiveProcessedWarmup(projectId, _uiState.value.currentPage?.pageId)
            }
            postSnackbar("Edits saved")
        }
    }

    fun flushPendingCommitsAndExit(onFinished: () -> Unit) {
        if (_isExiting.value) return
        _isExiting.value = true
        _exitProgress.value = ExitProgress("Saving edits…", 0f)
        orchestrator.updateStageFocus(emptySet())
        val projectId = currentProjectId
        val activePageId = _uiState.value.currentPage?.pageId
        viewModelScope.launch {
            val t0 = SystemClock.elapsedRealtime()
            withContext(NonCancellable) {
                filterAdjustJob?.cancel()
                _exitProgress.value = ExitProgress("Saving filter settings…", 0.05f)
                flushPendingFilterCommitsNow(projectId)
                val tFilters = SystemClock.elapsedRealtime()
                joinPendingMutations { done, total ->
                    _exitProgress.value = if (total == 0) {
                        ExitProgress("Saving edits…", 0.9f)
                    } else {
                        ExitProgress("Saving page edits ($done of $total)…", 0.1f + 0.8f * done / total)
                    }
                }
                val tEdits = SystemClock.elapsedRealtime()
                _exitProgress.value = ExitProgress("Finishing up…", 0.95f)
                if (projectId.isNotBlank()) {
                    // Thumbnail / processed refresh continues in the background after leaving.
                    orchestrator.launchProgressiveProcessedWarmup(projectId, activePageId)
                    orchestrator.clearEphemeralRefinedCache(projectId)
                }
                Log.i(
                    TAG,
                    "Save & exit: filters ${tFilters - t0} ms, page edits ${tEdits - tFilters} ms, " +
                        "cleanup ${SystemClock.elapsedRealtime() - tEdits} ms",
                )
                _exitProgress.value = ExitProgress("Saved", 1f)
            }
            onFinished()
        }
    }

    fun discardSessionChangesAndExit(onFinished: () -> Unit) {
        if (_isExiting.value) return
        _isExiting.value = true
        _exitProgress.value = ExitProgress("Discarding changes…", null)
        orchestrator.updateStageFocus(emptySet())
        val projectId = currentProjectId
        val uiPageIds = _uiState.value.activePages.map { it.pageId }
        val entryManifest = sessionEntryManifest
        viewModelScope.launch {
            withContext(NonCancellable) {
                filterAdjustJob?.cancel()
                pendingFilterCommits.clear()
                resetAdaptiveCropNudgeState()
                exportJob?.cancel()
                estimatorJob?.cancel()
                runCatching { snapshotMasksJob?.join() }

                val allKnownPageIds = buildSet {
                    addAll(uiPageIds)
                    entryManifest?.pages?.forEach { add(it.pageId) }
                }
                allKnownPageIds.forEach { orchestrator.cancelPageWork(it) }
                while (true) {
                    val pageJobs = pendingPageMutationJobs.values.filter { it.isActive }
                    val projJobs = pendingProjectMutationJobs.filter { it.isActive }
                    if (pageJobs.isEmpty() && projJobs.isEmpty()) break
                    pageJobs.forEach { runCatching { it.join() } }
                    projJobs.forEach { runCatching { it.join() } }
                }

                if (projectId.isNotBlank() && entryManifest != null) {
                    val latestManifest = runCatching { projectRepository.loadManifest(projectId) }.getOrNull()
                    val entrySourcePaths = entryManifest.pages.map { it.sourceFile }.toSet()
                    val entryMaskPaths = entryManifest.pages.flatMap { it.maskFiles() }.toSet()
                    val entryPageIds = entryManifest.pages.map { it.pageId }.toSet()
                    val latestById = latestManifest?.pages?.associateBy { it.pageId }.orEmpty()

                    // 1. Delete any new sources, masks, or processed outputs added only during this session
                    for (latestPage in latestManifest?.pages.orEmpty()) {
                        if (latestPage.sourceFile !in entrySourcePaths) {
                            runCatching { projectRepository.deleteProjectFile(projectId, latestPage.sourceFile) }
                        }
                        for (latestMask in latestPage.maskFiles()) {
                            if (latestMask.isNotBlank() && latestMask !in entryMaskPaths) {
                                runCatching { projectRepository.deleteProjectFile(projectId, latestMask) }
                            }
                        }
                        if (latestPage.pageId !in entryPageIds) {
                            latestPage.processed.file?.let { procPath ->
                                runCatching { projectRepository.deleteProjectFile(projectId, procPath) }
                            }
                        }
                    }

                    // 2. Restore original mask bytes for pages whose masks were modified or removed
                    val tempRestoreDir = File(appContext.cacheDir, "discard_restore_${System.nanoTime()}")
                    try {
                        for (origPage in entryManifest.pages) for (layer in MaskLayer.entries) {
                            val origMask = origPage.mask(layer)
                            val origMaskPath = origMask.maskFile ?: continue
                            val curPage = latestById[origPage.pageId]
                            val curMask = curPage?.mask(layer)
                            val maskChanged = curMask == null ||
                                curMask.maskFile != origMaskPath ||
                                curMask.maskVersion != origMask.maskVersion ||
                                curMask.maskManuallyEdited != origMask.maskManuallyEdited
                            val origBytes = sessionEntryMaskSnapshots[origMaskPath]
                            if (maskChanged && origBytes != null && origBytes.isNotEmpty()) {
                                tempRestoreDir.mkdirs()
                                val tmpMask = File(tempRestoreDir, "restore_${origPage.pageId}.png")
                                tmpMask.writeBytes(origBytes)
                                runCatching {
                                    projectRepository.writeProjectFile(
                                        projectId = projectId,
                                        relativePath = origMaskPath,
                                        mimeType = "image/png",
                                        sourceFile = tmpMask,
                                    )
                                }
                                tmpMask.delete()
                            }
                        }
                    } finally {
                        tempRestoreDir.deleteRecursively()
                    }

                    // 3. Invalidate overwritten processed files for any page edited during this session
                    val restoredPages = entryManifest.pages.map { origPage ->
                        val curPage = latestById[origPage.pageId]
                        val wasModified = curPage == null ||
                            curPage.computePipelineHash() != origPage.computePipelineHash() ||
                            curPage.processed.pipelineHash != origPage.processed.pipelineHash ||
                            curPage.processed.file != origPage.processed.file
                        if (wasModified) {
                            curPage?.processed?.file?.let { procPath ->
                                runCatching { projectRepository.deleteProjectFile(projectId, procPath) }
                            }
                            origPage.processed.file?.let { procPath ->
                                if (procPath != curPage?.processed?.file) {
                                    runCatching { projectRepository.deleteProjectFile(projectId, procPath) }
                                }
                            }
                            origPage.copy(processed = ProcessedRecord())
                        } else {
                            origPage
                        }
                    }

                    val restoredManifest = entryManifest.copy(
                        pages = restoredPages,
                        exports = latestManifest?.exports ?: entryManifest.exports,
                    )
                    runCatching {
                        projectRepository.updateManifest(projectId) { restoredManifest }
                    }
                    orchestrator.clearEphemeralRefinedCache(projectId)
                } else if (projectId.isNotBlank()) {
                    orchestrator.clearEphemeralRefinedCache(projectId)
                }
            }
            onFinished()
        }
    }

    override fun onOpenExportedPdf(fileName: String) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        viewModelScope.launch {
            val uri = projectRepository.getExportPdfUri(projectId, fileName)
            if (uri == null) {
                postSnackbar("Unable to locate exported PDF")
                return@launch
            }
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/pdf")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                appContext.startActivity(viewIntent)
            }.onFailure {
                postSnackbar("No PDF viewer installed on device")
            }
        }
    }

    override fun onShareExportedPdf(fileName: String) {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        viewModelScope.launch {
            val uri = projectRepository.getExportPdfUri(projectId, fileName)
            if (uri == null) {
                postSnackbar("Unable to locate exported PDF")
                return@launch
            }
            val displayName = fileName.substringAfterLast('/')
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, displayName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(shareIntent, "Share $displayName").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching {
                appContext.startActivity(chooser)
            }.onFailure {
                postSnackbar("Unable to open share sheet")
            }
        }
    }

    // ---- PC Link ----

    private var linkRegisteredProjectId: String? = null

    private val linkHooks = object : LinkEditorHooks {
        override suspend fun quiesceForLink() = withContext(Dispatchers.Main.immediate) {
            val projectId = currentProjectId
            if (projectId.isBlank()) return@withContext
            withContext(NonCancellable) {
                filterAdjustJob?.cancel()
                flushPendingFilterCommitsNow(projectId)
                while (true) {
                    val pageJobs = pendingPageMutationJobs.values.filter { it.isActive }
                    val projJobs = pendingProjectMutationJobs.filter { it.isActive }
                    if (pageJobs.isEmpty() && projJobs.isEmpty()) break
                    pageJobs.forEach { runCatching { it.join() } }
                    projJobs.forEach { runCatching { it.join() } }
                }
            }
            if (exportJob?.isActive == true) {
                pendingExportCancelMessage = "Export paused — scan opened on the PC"
                exportJob?.cancel()
            }
            _uiState.value.manifest?.pages?.forEach { orchestrator.cancelPageWork(it.pageId) }
        }

        override fun reloadAfterCheckin() {
            val projectId = currentProjectId
            if (projectId.isBlank()) return
            val tab = _uiState.value.activeTab
            val pageId = _uiState.value.currentPage?.pageId.orEmpty()
            orchestrator.clearEphemeralRefinedCache(projectId)
            observeManifestJob?.cancel()
            observeManifestJob = null
            currentProjectId = ""
            initialize(projectId, tab.name, pageId)
        }
    }

    private fun registerWithPcLink(projectId: String) {
        linkRegisteredProjectId?.let { linkEditorRegistry.unregister(it, linkHooks) }
        linkEditorRegistry.register(projectId, linkHooks)
        linkRegisteredProjectId = projectId
    }

    /** "Take back on phone": clears the PC's lease so this scan can be edited here again. */
    fun takeBackFromPc() {
        val projectId = currentProjectId
        if (projectId.isBlank()) return
        viewModelScope.launch {
            runCatching { projectRepository.clearHostLease(projectId) }
                .onFailure { postSnackbar("Could not take the scan back: ${it.message}") }
        }
    }

    override fun onCleared() {
        super.onCleared()
        orchestrator.updateStageFocus(emptySet())
        linkRegisteredProjectId?.let { linkEditorRegistry.unregister(it, linkHooks) }
        if (currentProjectId.isNotBlank()) {
            orchestrator.clearEphemeralRefinedCache(currentProjectId)
        }
        exportJob?.cancel()
        estimatorJob?.cancel()
        resolveFilesJob?.cancel()
        filterAdjustJob?.cancel()
    }
}
