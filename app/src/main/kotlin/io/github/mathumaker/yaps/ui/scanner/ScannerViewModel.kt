package io.github.mathumaker.yaps.ui.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.mathumaker.yaps.core.cv.DocumentBoxDetector
import io.github.mathumaker.yaps.core.cv.OneEuroCornerSmoother
import io.github.mathumaker.yaps.core.model.CameraIntrinsics
import io.github.mathumaker.yaps.core.model.CaptureAnimationStyle
import io.github.mathumaker.yaps.core.model.CaptureOrigin
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.TorchMode
import io.github.mathumaker.yaps.core.model.maskFiles
import io.github.mathumaker.yaps.core.pipeline.PriorityTier
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import io.github.mathumaker.yaps.core.storage.SettingsRepository
import io.github.mathumaker.yaps.core.storage.SourceCaptureInput
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import io.github.mathumaker.yaps.domain.PagePipelineOrchestrator
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

data class ScannerEditorDestination(
    val projectId: String,
    val focusPageId: String = "",
)

data class ScannerUiState(
    val projectId: String = "",
    val projectName: String = "",
    val replacePageId: String = "",
    val replacePageNumber: Int = 0,
    val insertAtIndex: Int = -1,
    val torchMode: TorchMode = TorchMode.AUTO,
    val continuousScanningEnabled: Boolean = true,
    val tapAnywhereToCapture: Boolean = true,
    val prewarmCropsDuringScan: Boolean = true,
    val captureAnimationStyle: CaptureAnimationStyle = CaptureAnimationStyle.IRIS,
    val initialPageCount: Int = 0,
    val sessionCapturedPageIds: List<String> = emptyList(),
    val capturedCount: Int = 0,
    val pendingSaveCount: Int = 0,
    val isFlushingSaves: Boolean = false,
    val lastCapturedThumbnailFile: File? = null,
    val liveQuad: NormalizedQuad? = null,
    val previewFrameAspectRatio: Float = 3f / 4f,
    val detectionConfidence: Float = 0f,
    val isCapturing: Boolean = false,
    val isImporting: Boolean = false,
    val captureFeedbackSeq: Long = 0L,
    val showExitDialog: Boolean = false,
    val isExiting: Boolean = false,
    val torchMaxStrengthLevel: Int = 1,
    val statusBanner: String? = null,
) {
    val isRescanMode: Boolean get() = replacePageId.isNotBlank()
    val isInsertMode: Boolean get() = !isRescanMode && insertAtIndex >= 0
}

@HiltViewModel
class ScannerViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val projectRepository: ProjectRepository,
    private val settingsRepository: SettingsRepository,
    private val orchestrator: PagePipelineOrchestrator,
    private val boxDetector: DocumentBoxDetector,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ScannerUiState())
    val uiState: StateFlow<ScannerUiState> = _uiState.asStateFlow()

    private val _navigateToEditor = MutableSharedFlow<ScannerEditorDestination>(extraBufferCapacity = 4)
    val navigateToEditor: SharedFlow<ScannerEditorDestination> = _navigateToEditor.asSharedFlow()

    private val _rescanCompleted = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val rescanCompleted: SharedFlow<String> = _rescanCompleted.asSharedFlow()

    private val _closeScanner = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val closeScanner: SharedFlow<Unit> = _closeScanner.asSharedFlow()

    private val cornerSmoother = OneEuroCornerSmoother()
    private val smootherLock = Any()
    private var missedFrames = 0
    private var pendingJumpQuad: NormalizedQuad? = null
    private var pendingJumpFrames = 0
    private var torchInitializedFromSettings = false

    private var manifestJob: Job? = null
    private var settingsJob: Job? = null
    private var boundProjectId: String = ""
    private var boundReplacePageId: String = ""
    private var boundInsertAtIndex: Int = -1
    @Volatile
    private var nextInsertIndex: Int = -1
    private var initialPageCountResolved = false
    @Volatile
    private var latestManifestActiveCount: Int = 0
    @Volatile
    private var lastResolvedThumbnailPageId: String? = null
    @Volatile
    private var lastCommittedThumbnailFile: File? = null
    @Volatile
    private var shutterFeedbackFiredForCurrentShot: Boolean = false
    private val inFlightPersistenceJobs = ConcurrentHashMap.newKeySet<Job>()

    private val captureQueue = CaptureCommitQueue(
        scope = viewModelScope,
        commitRegularBatch = { projectId, items ->
            val targetInsertIdx = nextInsertIndex.takeIf { it >= 0 }
            val entries = projectRepository.addSourceFiles(
                projectId = projectId,
                items = items.map { item ->
                    SourceCaptureInput(
                        tempFile = item.tempFile,
                        extension = "jpg",
                        origin = CaptureOrigin.CAMERA,
                        width = 0,
                        height = 0,
                        intrinsics = item.intrinsics,
                    )
                },
                insertAtIndex = targetInsertIdx,
            )
            if (targetInsertIdx != null && entries.isNotEmpty()) {
                nextInsertIndex = targetInsertIdx + entries.size
            }
            entries
        },
        commitRescan = { item ->
            projectRepository.replacePageWithSourceFile(
                projectId = item.projectId,
                replacePageId = item.replacePageId,
                tempFile = item.tempFile,
                extension = "jpg",
                origin = CaptureOrigin.CAMERA,
                width = 0,
                height = 0,
                intrinsics = item.intrinsics,
            )
        },
        onRegularBatchCommitted = { projectId, items, entries, remainingCounts ->
            handleRegularBatchCommitted(projectId, items, entries, remainingCounts)
        },
        onRescanCommitted = { projectId, item, entry, remainingCounts ->
            handleRescanCommitted(projectId, item, entry, remainingCounts)
        },
        onBatchFailed = { items, error, remainingCounts ->
            handleCaptureBatchFailed(items, error, remainingCounts)
        },
    )

    init {
        observeSettings()
        viewModelScope.launch(Dispatchers.IO) {
            cleanupStalePendingCaptures()
        }
    }

    override fun onCleared() {
        super.onCleared()
        captureQueue.close()
    }

    private fun cleanupStalePendingCaptures() {
        runCatching {
            val dir = File(context.filesDir, "pending_captures")
            if (!dir.isDirectory) return
            val cutoff = System.currentTimeMillis() - 10 * 60 * 1000L
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.lastModified() < cutoff) {
                    file.delete()
                }
            }
        }
    }

    private fun trackInFlightJob(job: Job) {
        inFlightPersistenceJobs.add(job)
        job.invokeOnCompletion {
            inFlightPersistenceJobs.remove(job)
        }
    }

    private suspend fun awaitInFlightPersistenceJobs() {
        while (true) {
            val active = inFlightPersistenceJobs.filter { it.isActive }
            if (active.isEmpty()) break
            active.forEach { runCatching { it.join() } }
        }
    }

    fun bindProject(projectId: String, replacePageId: String = "", insertAtIndex: Int = -1) {
        if (projectId.isBlank()) return
        val normalizedInsert = if (replacePageId.isBlank() && insertAtIndex >= 0) insertAtIndex else -1
        if (projectId == boundProjectId &&
            replacePageId == boundReplacePageId &&
            normalizedInsert == boundInsertAtIndex
        ) {
            return
        }
        boundProjectId = projectId
        boundReplacePageId = replacePageId
        boundInsertAtIndex = normalizedInsert
        nextInsertIndex = normalizedInsert
        initialPageCountResolved = false
        _uiState.update {
            it.copy(
                projectId = projectId,
                replacePageId = replacePageId,
                replacePageNumber = 0,
                insertAtIndex = normalizedInsert,
            )
        }

        manifestJob?.cancel()
        manifestJob = viewModelScope.launch {
            launch {
                val loaded = runCatching { projectRepository.loadManifest(projectId) }.getOrNull()
                if (loaded != null && !initialPageCountResolved) {
                    initialPageCountResolved = true
                    val active = loaded.activePages()
                    val replaceNum = if (replacePageId.isNotBlank()) {
                        active.indexOfFirst { it.pageId == replacePageId }.takeIf { it >= 0 }?.plus(1) ?: 0
                    } else {
                        0
                    }
                    _uiState.update { current ->
                        val baseCount = (active.size - current.sessionCapturedPageIds.size)
                            .coerceAtLeast(0)
                        current.copy(
                            initialPageCount = baseCount,
                            replacePageNumber = replaceNum,
                        )
                    }
                }
            }
            projectRepository.observeManifest(projectId).collect { manifest ->
                if (manifest == null) return@collect
                val activePages = manifest.activePages()
                latestManifestActiveCount = activePages.size
                val lastPage = activePages.lastOrNull()
                val queueCounts = captureQueue.currentCounts()
                val hasFreshLocalThumb = _uiState.value.lastCapturedThumbnailFile?.let { f ->
                    f.isFile && f.length() > 0L
                } == true
                val thumbFile = if (lastPage != null &&
                    lastPage.pageId != lastResolvedThumbnailPageId &&
                    queueCounts.regularPending == 0 &&
                    !hasFreshLocalThumb
                ) {
                    projectRepository.resolveReadableFile(projectId, lastPage.sourceFile)?.also {
                        lastResolvedThumbnailPageId = lastPage.pageId
                        lastCommittedThumbnailFile = it
                    }
                } else {
                    if (lastPage != null && lastPage.pageId == lastResolvedThumbnailPageId) {
                        lastCommittedThumbnailFile ?: _uiState.value.lastCapturedThumbnailFile
                    } else {
                        _uiState.value.lastCapturedThumbnailFile
                    }
                }
                val replaceNum = if (replacePageId.isNotBlank()) {
                    activePages.indexOfFirst { it.pageId == replacePageId }.takeIf { it >= 0 }?.plus(1)
                        ?: _uiState.value.replacePageNumber
                } else {
                    0
                }
                _uiState.update { current ->
                    val resolvedInitial = if (!initialPageCountResolved) {
                        initialPageCountResolved = true
                        (activePages.size - current.sessionCapturedPageIds.size).coerceAtLeast(0)
                    } else {
                        current.initialPageCount
                    }
                    val alreadyCommittedInManifest = (activePages.size - resolvedInitial - current.sessionCapturedPageIds.size)
                        .coerceAtLeast(0)
                    val effectivePending = (queueCounts.regularPending - alreadyCommittedInManifest)
                        .coerceAtLeast(0)
                    current.copy(
                        projectName = manifest.name,
                        replacePageNumber = replaceNum,
                        initialPageCount = resolvedInitial,
                        capturedCount = activePages.size + effectivePending,
                        pendingSaveCount = queueCounts.totalPending,
                        lastCapturedThumbnailFile = thumbFile,
                    )
                }
            }
        }
    }

    private fun observeSettings() {
        settingsJob?.cancel()
        settingsJob = viewModelScope.launch {
            settingsRepository.settings.collect { settings ->
                val defaultTorch = runCatching { TorchMode.valueOf(settings.defaultTorchMode) }
                    .getOrDefault(TorchMode.AUTO)
                val animStyle = runCatching { CaptureAnimationStyle.valueOf(settings.captureAnimationStyle) }
                    .getOrDefault(CaptureAnimationStyle.IRIS)
                _uiState.update { current ->
                    val nextTorch = if (!torchInitializedFromSettings) {
                        torchInitializedFromSettings = true
                        defaultTorch
                    } else {
                        current.torchMode
                    }
                    current.copy(
                        torchMode = nextTorch,
                        continuousScanningEnabled = settings.continuousScanningEnabled,
                        tapAnywhereToCapture = settings.tapAnywhereToCapture,
                        prewarmCropsDuringScan = settings.prewarmCropsDuringScan,
                        captureAnimationStyle = animStyle,
                    )
                }
            }
        }
    }

    fun selectTorchMode(mode: TorchMode) {
        _uiState.update { it.copy(torchMode = mode) }
    }

    fun updateTorchMaxStrengthLevel(level: Int) {
        _uiState.update { it.copy(torchMaxStrengthLevel = level.coerceAtLeast(1)) }
    }

    fun toggleContinuousScanning() {
        val next = !_uiState.value.continuousScanningEnabled
        _uiState.update { it.copy(continuousScanningEnabled = next) }
        viewModelScope.launch {
            runCatching { settingsRepository.setContinuousScanningEnabled(next) }
        }
    }

    fun toggleTapAnywhereToCapture() {
        val next = !_uiState.value.tapAnywhereToCapture
        _uiState.update { it.copy(tapAnywhereToCapture = next) }
        viewModelScope.launch {
            runCatching { settingsRepository.setTapAnywhereToCapture(next) }
        }
    }

    fun clearStatusBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }

    /**
     * Processes a live CameraX Y-plane frame on the analyzer background executor.
     * Rotates normalized coordinates into upright display space and feeds [OneEuroCornerSmoother].
     */
    fun analyzeLumaFrame(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        rotationDegrees: Int,
        timestampNs: Long,
    ) {
        if (width <= 0 || height <= 0) return

        val detection = boxDetector.detectFastPreviewQuadFromLuma(
            yPlane = yPlane,
            width = width,
            height = height,
            rowStride = rowStride,
        )

        val normRot = ((rotationDegrees % 360) + 360) % 360
        val uprightW = if (normRot == 90 || normRot == 270) height else width
        val uprightH = if (normRot == 90 || normRot == 270) width else height
        val aspect = uprightW.toFloat() / uprightH.coerceAtLeast(1).toFloat()

        val smoothed: NormalizedQuad? = synchronized(smootherLock) {
            val rawQuad = detection.quad
            val currentLive = _uiState.value.liveQuad
            if (rawQuad != null) {
                missedFrames = 0
                val rotated = rotateNormalizedQuad(rawQuad, normRot).canonicalOrdered().clamped()
                // Reject sudden 1-frame erratic jumps: require 2 consecutive agreeing frames to switch targets
                if (currentLive != null && rotated.iouWith(currentLive) < 0.35f) {
                    val pending = pendingJumpQuad
                    if (pending != null && rotated.iouWith(pending) >= 0.60f) {
                        pendingJumpFrames++
                    } else {
                        pendingJumpQuad = rotated
                        pendingJumpFrames = 1
                    }
                    if (pendingJumpFrames >= 2) {
                        pendingJumpQuad = null
                        pendingJumpFrames = 0
                        cornerSmoother.reset()
                        cornerSmoother.update(rotated, timestampNs)
                    } else {
                        currentLive
                    }
                } else {
                    pendingJumpQuad = null
                    pendingJumpFrames = 0
                    cornerSmoother.update(rotated, timestampNs)
                }
            } else {
                missedFrames++
                pendingJumpQuad = null
                pendingJumpFrames = 0
                if (missedFrames >= 4) {
                    cornerSmoother.update(null, timestampNs)
                    null
                } else {
                    currentLive
                }
            }
        }

        _uiState.update { current ->
            current.copy(
                liveQuad = smoothed,
                previewFrameAspectRatio = aspect,
                detectionConfidence = detection.presenceScore,
            )
        }
    }

    fun resetLiveQuad() {
        synchronized(smootherLock) {
            missedFrames = 0
            pendingJumpQuad = null
            pendingJumpFrames = 0
            cornerSmoother.reset()
        }
        _uiState.update { it.copy(liveQuad = null, detectionConfidence = 0f) }
    }

    fun onCaptureStarted() {
        shutterFeedbackFiredForCurrentShot = false
        _uiState.update { it.copy(isCapturing = true, statusBanner = null) }
    }

    fun onShutterFired() {
        shutterFeedbackFiredForCurrentShot = true
        _uiState.update { it.copy(captureFeedbackSeq = it.captureFeedbackSeq + 1L) }
    }

    fun onCaptureFailed(message: String?) {
        shutterFeedbackFiredForCurrentShot = false
        _uiState.update {
            it.copy(
                isCapturing = false,
                statusBanner = message,
            )
        }
    }

    fun onPhotoCaptured(
        tempFile: File,
        intrinsics: CameraIntrinsics?,
    ) {
        val projectId = _uiState.value.projectId.ifBlank { boundProjectId }
        if (projectId.isBlank()) {
            tempFile.delete()
            shutterFeedbackFiredForCurrentShot = false
            _uiState.update { it.copy(isCapturing = false) }
            return
        }
        if (!tempFile.isFile || tempFile.length() <= 0L) {
            tempFile.delete()
            onCaptureFailed("Capture interrupted — please tap shutter again")
            return
        }

        val replaceTargetId = _uiState.value.replacePageId.ifBlank { boundReplacePageId }
        val shouldTriggerFeedback = !shutterFeedbackFiredForCurrentShot
        shutterFeedbackFiredForCurrentShot = false

        val previousThumb = if (replaceTargetId.isBlank()) _uiState.value.lastCapturedThumbnailFile else null

        captureQueue.enqueue(
            item = PendingCaptureItem(
                projectId = projectId,
                tempFile = tempFile,
                intrinsics = intrinsics,
                replacePageId = replaceTargetId,
            ),
            beforeSignal = { counts ->
                if (replaceTargetId.isNotBlank()) {
                    _uiState.update { current ->
                        current.copy(
                            isCapturing = false,
                            isFlushingSaves = true,
                            pendingSaveCount = counts.totalPending,
                            captureFeedbackSeq = if (shouldTriggerFeedback) current.captureFeedbackSeq + 1L else current.captureFeedbackSeq,
                        )
                    }
                } else {
                    _uiState.update { current ->
                        val committedBase = maxOf(
                            latestManifestActiveCount,
                            current.initialPageCount + current.sessionCapturedPageIds.size,
                        )
                        current.copy(
                            isCapturing = false,
                            pendingSaveCount = counts.totalPending,
                            capturedCount = committedBase + counts.regularPending,
                            lastCapturedThumbnailFile = tempFile,
                            captureFeedbackSeq = if (shouldTriggerFeedback) current.captureFeedbackSeq + 1L else current.captureFeedbackSeq,
                        )
                    }
                }
            },
        )

        if (replaceTargetId.isNotBlank()) {
            return
        }
        if (previousThumb != null &&
            previousThumb.absolutePath != tempFile.absolutePath &&
            isPendingCaptureFile(previousThumb)
        ) {
            runCatching { previousThumb.delete() }
        }

        if (!_uiState.value.continuousScanningEnabled &&
            !_uiState.value.showExitDialog &&
            !_uiState.value.isExiting
        ) {
            onDoneToEditor()
        }
    }

    fun onDoneToEditor() {
        val stateNow = _uiState.value
        val projectId = stateNow.projectId.ifBlank { boundProjectId }
        if (projectId.isBlank() || stateNow.isExiting || stateNow.isFlushingSaves) return
        if (stateNow.pendingSaveCount == 0 && !captureQueue.hasPendingWork() && stateNow.capturedCount > 0) {
            val focusId = if (stateNow.isInsertMode) stateNow.sessionCapturedPageIds.firstOrNull().orEmpty() else ""
            _navigateToEditor.tryEmit(ScannerEditorDestination(projectId, focusId))
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isFlushingSaves = true) }
            try {
                withContext(NonCancellable) {
                    flushPendingCaptures()
                }
            } finally {
                _uiState.update { it.copy(isFlushingSaves = false) }
            }
            val latest = _uiState.value
            if (latest.capturedCount > 0 && !latest.isExiting) {
                val focusId = if (latest.isInsertMode) latest.sessionCapturedPageIds.firstOrNull().orEmpty() else ""
                _navigateToEditor.tryEmit(ScannerEditorDestination(projectId, focusId))
            }
        }
    }

    suspend fun flushPendingCaptures() {
        captureQueue.flush()
    }

    private suspend fun handleRegularBatchCommitted(
        projectId: String,
        items: List<PendingCaptureItem>,
        entries: List<io.github.mathumaker.yaps.core.model.PageEntry>,
        remainingCounts: CaptureQueueCounts,
    ) {
        if (_uiState.value.prewarmCropsDuringScan) {
            for (entry in entries) {
                orchestrator.enqueueAccurateBoxing(
                    projectId = projectId,
                    pageId = entry.pageId,
                    priority = PriorityTier.BACKGROUND_BATCH,
                )
            }
        }

        val lastEntry = entries.lastOrNull()
        val resolvedThumb = if (lastEntry != null) {
            withContext(Dispatchers.IO) {
                projectRepository.resolveReadableFile(projectId, lastEntry.sourceFile)
            }
        } else {
            null
        }
        if (lastEntry != null && resolvedThumb != null) {
            lastResolvedThumbnailPageId = lastEntry.pageId
            lastCommittedThumbnailFile = resolvedThumb
        }

        val addedIds = entries.map { it.pageId }
        val batchTempPaths = items.map { it.tempFile.absolutePath }.toSet()
        _uiState.update { current ->
            val nextSessionIds = (current.sessionCapturedPageIds + addedIds).distinct()
            val committedBase = maxOf(
                latestManifestActiveCount,
                current.initialPageCount + nextSessionIds.size,
            )
            val currentThumb = current.lastCapturedThumbnailFile
            val nextThumb = when {
                resolvedThumb != null && (currentThumb == null || currentThumb.absolutePath in batchTempPaths || remainingCounts.regularPending == 0) ->
                    resolvedThumb
                else -> currentThumb
            }
            current.copy(
                sessionCapturedPageIds = nextSessionIds,
                pendingSaveCount = remainingCounts.totalPending,
                capturedCount = committedBase + remainingCounts.regularPending,
                lastCapturedThumbnailFile = nextThumb,
            )
        }

        val activeThumbPath = _uiState.value.lastCapturedThumbnailFile?.absolutePath
        for (item in items) {
            if (item.tempFile.absolutePath != activeThumbPath) {
                runCatching { item.tempFile.delete() }
            }
        }
    }

    private fun handleRescanCommitted(
        projectId: String,
        item: PendingCaptureItem,
        entry: io.github.mathumaker.yaps.core.model.PageEntry,
        remainingCounts: CaptureQueueCounts,
    ) {
        runCatching { item.tempFile.delete() }
        orchestrator.cancelPageWork(item.replacePageId)
        orchestrator.clearEphemeralRefinedCache(projectId, item.replacePageId)
        orchestrator.enqueueAccurateBoxing(
            projectId = projectId,
            pageId = entry.pageId,
            priority = PriorityTier.ACTIVE_PAGE,
            alsoRenderProcessed = true,
        )
        _uiState.update { current ->
            current.copy(
                isCapturing = false,
                isFlushingSaves = false,
                pendingSaveCount = remainingCounts.totalPending,
            )
        }
        _rescanCompleted.tryEmit(entry.pageId)
    }

    private fun handleCaptureBatchFailed(
        items: List<PendingCaptureItem>,
        error: Throwable,
        remainingCounts: CaptureQueueCounts,
    ) {
        val failedPaths = items.map { it.tempFile.absolutePath }.toSet()
        _uiState.update { current ->
            val committedBase = maxOf(
                latestManifestActiveCount,
                current.initialPageCount + current.sessionCapturedPageIds.size,
            )
            val thumbPath = current.lastCapturedThumbnailFile?.absolutePath
            val restoredThumb = if (thumbPath != null && thumbPath in failedPaths) {
                lastCommittedThumbnailFile
            } else {
                current.lastCapturedThumbnailFile
            }
            current.copy(
                isCapturing = false,
                isFlushingSaves = false,
                pendingSaveCount = remainingCounts.totalPending,
                capturedCount = committedBase + remainingCounts.regularPending,
                lastCapturedThumbnailFile = restoredThumb,
                statusBanner = error.message ?: "Failed to save captured page",
            )
        }
        for (item in items) {
            runCatching { item.tempFile.delete() }
        }
    }

    private fun isPendingCaptureFile(file: File): Boolean {
        val pendingDir = File(context.filesDir, "pending_captures")
        return file.parentFile?.absolutePath == pendingDir.absolutePath
    }

    fun importGalleryUris(uris: List<Uri>) {
        val projectId = _uiState.value.projectId.ifBlank { boundProjectId }
        if (projectId.isBlank() || uris.isEmpty()) return
        val replaceTargetId = _uiState.value.replacePageId.ifBlank { boundReplacePageId }

        val job = viewModelScope.launch {
            _uiState.update { it.copy(isImporting = true) }
            try {
                if (replaceTargetId.isNotBlank()) {
                    val replaced = withContext(Dispatchers.IO + NonCancellable) {
                        projectRepository.replacePageWithImportedUri(
                            projectId = projectId,
                            replacePageId = replaceTargetId,
                            uri = uris.first(),
                        )
                    }
                    withContext(NonCancellable) {
                        _uiState.update { it.copy(isImporting = false) }
                        if (replaced != null) {
                            orchestrator.cancelPageWork(replaceTargetId)
                            orchestrator.clearEphemeralRefinedCache(projectId, replaceTargetId)
                            orchestrator.enqueueAccurateBoxing(
                                projectId = projectId,
                                pageId = replaced.pageId,
                                priority = PriorityTier.ACTIVE_PAGE,
                                alsoRenderProcessed = true,
                            )
                        }
                    }
                    if (replaced != null) {
                        _rescanCompleted.tryEmit(replaced.pageId)
                    } else {
                        _uiState.update { it.copy(statusBanner = "Failed to import replacement image") }
                    }
                    return@launch
                }

                val targetInsertIdx = nextInsertIndex.takeIf { it >= 0 }
                val imported = withContext(Dispatchers.IO + NonCancellable) {
                    projectRepository.importImageUris(projectId, uris, insertAtIndex = targetInsertIdx)
                }
                if (targetInsertIdx != null && imported.isNotEmpty()) {
                    nextInsertIndex = targetInsertIdx + imported.size
                }
                withContext(NonCancellable) {
                    if (_uiState.value.prewarmCropsDuringScan) {
                        for (entry in imported) {
                            orchestrator.enqueueAccurateBoxing(
                                projectId = projectId,
                                pageId = entry.pageId,
                                priority = PriorityTier.BACKGROUND_BATCH,
                            )
                        }
                    }
                    val addedIds = imported.map { it.pageId }
                    _uiState.update { current ->
                        current.copy(
                            isImporting = false,
                            sessionCapturedPageIds = (current.sessionCapturedPageIds + addedIds).distinct(),
                        )
                    }
                }
                if (!_uiState.value.continuousScanningEnabled &&
                    imported.isNotEmpty() &&
                    !_uiState.value.showExitDialog &&
                    !_uiState.value.isExiting
                ) {
                    val focusId = if (_uiState.value.isInsertMode) imported.first().pageId else ""
                    _navigateToEditor.tryEmit(ScannerEditorDestination(projectId, focusId))
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update {
                    it.copy(
                        isImporting = false,
                        statusBanner = e.message ?: "Failed to import images",
                    )
                }
            }
        }
        trackInFlightJob(job)
    }

    /**
     * Generates a realistic skewed high-resolution invoice/document bitmap on a dark desk
     * so end-to-end scanning, edge detection, unskewing, filtering, and PDF export work
     * cleanly even on headless emulators or devices without camera permission.
     */
    fun captureDemoDocument(alreadyMarkedCapturing: Boolean = false) {
        val projectId = _uiState.value.projectId.ifBlank { boundProjectId }
        if (projectId.isBlank() || (!alreadyMarkedCapturing && _uiState.value.isCapturing)) return

        val nextPageNumber = _uiState.value.capturedCount + 1
        val job = viewModelScope.launch {
            _uiState.update { it.copy(isCapturing = true) }
            try {
                val tempFile = withContext(Dispatchers.Default) {
                    val bmp = renderSyntheticSkewedDocument(nextPageNumber)
                    val out = File(context.cacheDir, "demo_capture_${System.nanoTime()}.jpg")
                    try {
                        BitmapDecodeUtils.compressJpegToFile(bmp, out, quality = 94)
                    } finally {
                        bmp.recycle()
                    }
                    out
                }
                val demoIntrinsics = CameraIntrinsics(
                    focalLengthMm = 4.7f,
                    sensorWidthMm = 6.4f,
                    sensorHeightMm = 4.8f,
                    focusDistanceDiopters = 2.5f,
                )
                onPhotoCaptured(tempFile, demoIntrinsics)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _uiState.update {
                    it.copy(
                        isCapturing = false,
                        statusBanner = e.message ?: "Failed to capture demo document",
                    )
                }
            }
        }
        trackInFlightJob(job)
    }

    fun onAttemptExit() {
        val stateNow = _uiState.value
        if (stateNow.isExiting || stateNow.showExitDialog || stateNow.isFlushingSaves) return
        if (stateNow.isRescanMode) {
            if (captureQueue.hasPendingWork()) return
            _uiState.update { it.copy(isExiting = true) }
            _closeScanner.tryEmit(Unit)
            return
        }
        val projectId = stateNow.projectId.ifBlank { boundProjectId }
        val pendingCounts = captureQueue.currentCounts()
        if (stateNow.sessionCapturedPageIds.isNotEmpty() || pendingCounts.regularPending > 0) {
            _uiState.update { it.copy(showExitDialog = true) }
            return
        }

        viewModelScope.launch {
            awaitInFlightPersistenceJobs()
            flushPendingCaptures()
            if (!initialPageCountResolved && projectId.isNotBlank()) {
                val loaded = runCatching { projectRepository.loadManifest(projectId) }.getOrNull()
                if (loaded != null && !initialPageCountResolved) {
                    initialPageCountResolved = true
                    _uiState.update { current ->
                        val baseCount = (loaded.activePages().size - current.sessionCapturedPageIds.size)
                            .coerceAtLeast(0)
                        current.copy(initialPageCount = baseCount)
                    }
                }
            }

            val settled = _uiState.value
            when {
                settled.sessionCapturedPageIds.isNotEmpty() -> {
                    _uiState.update { it.copy(showExitDialog = true) }
                }

                settled.initialPageCount == 0 -> {
                    _uiState.update { it.copy(isExiting = true) }
                    withContext(NonCancellable) {
                        deleteEmptyProjectIfUnused(projectId)
                    }
                    _closeScanner.tryEmit(Unit)
                }

                else -> {
                    _uiState.update { it.copy(isExiting = true) }
                    _closeScanner.tryEmit(Unit)
                }
            }
        }
    }

    fun onDismissExitDialog() {
        _uiState.update { it.copy(showExitDialog = false) }
    }

    fun onConfirmExitSave() {
        if (_uiState.value.isExiting) return
        _uiState.update { it.copy(showExitDialog = false, isExiting = true, isFlushingSaves = true) }
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    flushPendingCaptures()
                    awaitInFlightPersistenceJobs()
                }
            } finally {
                _uiState.update { it.copy(isFlushingSaves = false) }
            }
            _closeScanner.tryEmit(Unit)
        }
    }

    fun onConfirmExitDiscard() {
        val stateNow = _uiState.value
        if (stateNow.isExiting) return
        val projectId = stateNow.projectId.ifBlank { boundProjectId }
        val (droppedQueued, remainingCounts) = captureQueue.discardQueued()
        val droppedPaths = droppedQueued.map { it.tempFile.absolutePath }.toSet()
        for (item in droppedQueued) {
            runCatching { item.tempFile.delete() }
        }
        _uiState.update { current ->
            val committedBase = maxOf(
                latestManifestActiveCount,
                current.initialPageCount + current.sessionCapturedPageIds.size,
            )
            val thumbPath = current.lastCapturedThumbnailFile?.absolutePath
            val safeThumb = if (thumbPath != null && thumbPath in droppedPaths) {
                lastCommittedThumbnailFile
            } else {
                current.lastCapturedThumbnailFile
            }
            current.copy(
                showExitDialog = false,
                isExiting = true,
                isFlushingSaves = true,
                pendingSaveCount = remainingCounts.totalPending,
                capturedCount = committedBase + remainingCounts.regularPending,
                lastCapturedThumbnailFile = safeThumb,
            )
        }

        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    flushPendingCaptures()
                    awaitInFlightPersistenceJobs()
                    val latest = _uiState.value
                    val discardIds = latest.sessionCapturedPageIds.toSet()
                    for (pid in discardIds) {
                        orchestrator.cancelPageWork(pid)
                        orchestrator.clearEphemeralRefinedCache(projectId, pid)
                    }
                    if (latest.initialPageCount == 0) {
                        if (projectId.isNotBlank()) {
                            runCatching { projectRepository.deleteProject(projectId) }
                        }
                    } else if (discardIds.isNotEmpty()) {
                        discardSessionPagesFromProject(projectId, discardIds)
                    }
                }
            } finally {
                _uiState.update { it.copy(isFlushingSaves = false) }
            }
            _closeScanner.tryEmit(Unit)
        }
    }

    private suspend fun deleteEmptyProjectIfUnused(projectId: String) {
        if (projectId.isBlank()) return
        runCatching {
            val manifest = projectRepository.loadManifest(projectId)
            if (manifest != null && manifest.pages.isEmpty() && manifest.exports.isEmpty()) {
                projectRepository.deleteProject(projectId)
            }
        }
    }

    private suspend fun discardSessionPagesFromProject(
        projectId: String,
        discardIds: Set<String>,
    ) {
        if (projectId.isBlank() || discardIds.isEmpty()) return
        runCatching {
            var removedPages: List<io.github.mathumaker.yaps.core.model.PageEntry> = emptyList()
            var remainingSourcePaths: Set<String> = emptySet()
            projectRepository.updateManifest(projectId) { current ->
                removedPages = current.pages.filter { it.pageId in discardIds }
                val remaining = current.pages.filterNot { it.pageId in discardIds }
                remainingSourcePaths = remaining.map { it.sourceFile }.toSet()
                val active = remaining.filter { !it.isDeleted }
                    .sortedBy { it.order }
                    .mapIndexed { idx, p -> p.copy(order = idx) }
                val deleted = remaining.filter { it.isDeleted }
                    .sortedBy { it.order }
                    .mapIndexed { idx, p -> p.copy(order = active.size + idx) }
                current.copy(pages = active + deleted)
            }
            for (page in removedPages) {
                if (page.sourceFile !in remainingSourcePaths) {
                    runCatching { projectRepository.deleteProjectFile(projectId, page.sourceFile) }
                }
                page.processed.file?.let { procPath ->
                    runCatching { projectRepository.deleteProjectFile(projectId, procPath) }
                }
                for (maskPath in page.maskFiles()) {
                    runCatching { projectRepository.deleteProjectFile(projectId, maskPath) }
                }
            }
        }
    }

    private fun renderSyntheticSkewedDocument(pageIndex: Int): Bitmap {
        val width = 1200
        val height = 1600
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        // Rich dark desk backdrop for clean high-contrast document edge detection
        val deskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                width.toFloat(),
                height.toFloat(),
                intArrayOf(Color.rgb(34, 38, 46), Color.rgb(24, 27, 33), Color.rgb(42, 46, 54)),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), deskPaint)

        // Slight perspective trapezoid (distinct skew per page)
        val tilt = if (pageIndex % 2 == 1) 1f else -1f
        val tlX = 165f + tilt * 18f
        val tlY = 175f
        val trX = 1045f + tilt * 10f
        val trY = 225f - tilt * 16f
        val brX = 1005f - tilt * 12f
        val brY = 1435f + tilt * 10f
        val blX = 125f - tilt * 14f
        val blY = 1385f

        val paperPath = Path().apply {
            moveTo(tlX, tlY)
            lineTo(trX, trY)
            lineTo(brX, brY)
            lineTo(blX, blY)
            close()
        }

        // Subtle desk drop shadow behind paper
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 8, 10, 14)
        }
        canvas.save()
        canvas.translate(10f, 14f)
        canvas.drawPath(paperPath, shadowPaint)
        canvas.restore()

        // Warm-white paper sheet with subtle lighting gradient
        val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                tlX,
                tlY,
                brX,
                brY,
                Color.rgb(249, 248, 244),
                Color.rgb(236, 234, 228),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawPath(paperPath, paperPaint)

        // Draw crisp invoice/document typography rotated to match paper slope
        canvas.save()
        canvas.clipPath(paperPath)
        val cx = (tlX + trX + brX + blX) * 0.25f
        val cy = (tlY + trY + brY + blY) * 0.25f
        canvas.rotate(tilt * 3.0f, cx, cy)

        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(20, 24, 32)
            textSize = 44f
            isFakeBoldText = true
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(72, 82, 98)
            textSize = 26f
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(34, 39, 48)
            textSize = 27f
        }
        val rulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(185, 192, 204)
            strokeWidth = 2.5f
        }
        val accentRulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(42, 68, 142)
            strokeWidth = 5f
        }

        val leftMargin = 225f
        val rightMargin = 955f
        var y = 290f

        canvas.drawText("YAPS STATEMENT  #${202600 + pageIndex}", leftMargin, y, headerPaint)
        y += 42f
        canvas.drawText("Document Archive · Page $pageIndex · Offline Verified", leftMargin, y, subPaint)
        y += 26f
        canvas.drawLine(leftMargin, y, rightMargin, y, accentRulePaint)
        y += 58f

        val lines = listOf(
            "1. Precision optical capture with multi-candidate document boxing",
            "2. Perspective rectification using projective aspect ratio recovery",
            "3. Non-destructive local storage inside user Master Folder tree",
            "4. Guided margin finger detection and local ROI reconstruction",
            "5. Crisp document enhancement filters with full adjustment controls",
            "6. High-efficiency streaming PDF export with MRC layer encoding",
            "7. Hardware-backed page ordering and recoverable archive safety",
        )
        for ((idx, line) in lines.withIndex()) {
            canvas.drawText(line, leftMargin, y, bodyPaint)
            y += 46f
            if (idx == 2 || idx == 5) {
                canvas.drawLine(leftMargin, y - 16f, rightMargin, y - 16f, rulePaint)
                y += 18f
            }
        }

        y += 40f
        canvas.drawLine(leftMargin, y, rightMargin, y, rulePaint)
        y += 48f
        canvas.drawText("Line Item", leftMargin, y, headerPaint.apply { textSize = 28f })
        canvas.drawText("Qty", leftMargin + 430f, y, headerPaint)
        canvas.drawText("Amount", rightMargin - 140f, y, headerPaint)
        y += 22f
        canvas.drawLine(leftMargin, y, rightMargin, y, rulePaint)
        y += 44f

        val rows = listOf(
            Triple("Archival Scanning & Indexing", "12", "$140.00"),
            Triple("Perspective & Text Unskew", "12", "$85.00"),
            Triple("High-DPI PDF Mastering", "1", "$60.00"),
        )
        for ((desc, qty, amt) in rows) {
            canvas.drawText(desc, leftMargin, y, bodyPaint)
            canvas.drawText(qty, leftMargin + 440f, y, bodyPaint)
            canvas.drawText(amt, rightMargin - 140f, y, bodyPaint)
            y += 46f
        }
        canvas.drawLine(leftMargin, y, rightMargin, y, accentRulePaint)
        y += 52f
        canvas.drawText("TOTAL DUE", leftMargin + 360f, y, headerPaint.apply { textSize = 32f })
        canvas.drawText("$285.00", rightMargin - 148f, y, headerPaint)

        canvas.drawText("Page $pageIndex", rightMargin - 110f, 1345f, subPaint)
        canvas.restore()

        return bmp
    }

    private fun rotateNormalizedQuad(quad: NormalizedQuad, degreesCw: Int): NormalizedQuad {
        fun rot(p: NormalizedPoint): NormalizedPoint = when (degreesCw) {
            90 -> NormalizedPoint(1f - p.y, p.x)
            180 -> NormalizedPoint(1f - p.x, 1f - p.y)
            270 -> NormalizedPoint(p.y, 1f - p.x)
            else -> p
        }
        return NormalizedQuad(
            topLeft = rot(quad.topLeft),
            topRight = rot(quad.topRight),
            bottomRight = rot(quad.bottomRight),
            bottomLeft = rot(quad.bottomLeft),
        )
    }
}
