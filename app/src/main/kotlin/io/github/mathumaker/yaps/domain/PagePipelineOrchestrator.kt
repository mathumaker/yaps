package io.github.mathumaker.yaps.domain

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import io.github.mathumaker.yaps.core.cv.ContentIsolationEngine
import io.github.mathumaker.yaps.core.cv.DocumentBoxDetector
import io.github.mathumaker.yaps.core.cv.DocumentFilterEngine
import io.github.mathumaker.yaps.core.cv.FingerRemovalEngine
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.cv.SnapTargetField
import io.github.mathumaker.yaps.core.cv.TextUnskewEngine
import io.github.mathumaker.yaps.core.cv.WarpedContextBitmap
import io.github.mathumaker.yaps.core.model.AsyncStageStatus
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.DewarpEngineMode
import io.github.mathumaker.yaps.core.model.DewarpMeshData
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.FingerRefineData
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.MaskLayer
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.PageWorkStage
import io.github.mathumaker.yaps.core.model.PageWorkStatus
import io.github.mathumaker.yaps.core.model.ProcessedRecord
import io.github.mathumaker.yaps.core.model.TextUnskewMode
import io.github.mathumaker.yaps.core.model.mask
import io.github.mathumaker.yaps.core.model.updateMask
import io.github.mathumaker.yaps.core.pipeline.BatchProgressSummary
import io.github.mathumaker.yaps.core.pipeline.PageProcessingScheduler
import io.github.mathumaker.yaps.core.pipeline.PageWorkTask
import io.github.mathumaker.yaps.core.pipeline.PriorityTier
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt

data class BatchUnskewOutcome(
    val totalPages: Int,
    val alignedCount: Int,
    val alreadyStraightCount: Int,
    val skippedCount: Int,
)

data class BatchDewarpOutcome(
    val engineMode: DewarpEngineMode,
    val total: Int,
    val aligned: Int,
    val straight: Int,
    val skipped: Int,
)

/**
 * Coordinates zero-blocking per-page asynchronous CV execution across Crop, Text Unskew / Dewarp,
 * Guided Finger Detection/Inpainting, and Filters while keeping `source/`, `processed/`,
 * `processed/masks/`, persistent thumbnails, and `project.json` in exact sync.
 */
@Singleton
class PagePipelineOrchestrator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val projectRepository: ProjectRepository,
    private val scheduler: PageProcessingScheduler,
    private val boxDetector: DocumentBoxDetector,
    private val warpEngine: PerspectiveWarpEngine,
    private val textUnskewEngine: TextUnskewEngine,
    private val fingerEngine: FingerRemovalEngine,
    private val filterEngine: DocumentFilterEngine,
    private val contentEngine: ContentIsolationEngine = ContentIsolationEngine(),
) {
    val pageStatuses: StateFlow<Map<String, PageWorkStatus>> = scheduler.pageStatuses
    val batchSummary: StateFlow<BatchProgressSummary> = scheduler.activeBatchSummary

    private data class PreDewarpMaskSnapshot(
        val layer: MaskLayer,
        val maskRelPath: String,
        val maskPngBytes: ByteArray,
        val enabled: Boolean,
        val detectionStatus: AsyncStageStatus,
        val method: FingerRemovalMethod,
        val autoDetectedRegions: Int,
        val overlapsTextWarning: Boolean,
        val maskManuallyEdited: Boolean,
        val maskQuad: NormalizedQuad?,
        val maskRotationDegrees: Int?,
        val postDewarpMaskVersion: Int,
    )

    // Ephemeral pre-filter + filtered preview caches (never recycled on eviction so UI frames stay safe;
    // cleaned up automatically on editor exit and after PDF export!)
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val ephemeralMemoryCache = object : LruCache<String, Bitmap>(5) {}
    private val filteredPreviewMemoryCache = object : LruCache<String, Bitmap>(7) {}
    private val ephemeralDiskKeys = ConcurrentHashMap<String, String>()
    private val preDewarpBaseQuads = ConcurrentHashMap<String, NormalizedQuad>()
    private val preDewarpMaskSnapshots = ConcurrentHashMap<String, PreDewarpMaskSnapshot>()

    private fun maskSnapshotKey(projectId: String, pageId: String, layer: MaskLayer) = "$projectId|$pageId|${layer.name}"

    private fun forgetMaskSnapshots(projectId: String, pageId: String, layer: MaskLayer? = null) {
        for (l in MaskLayer.entries) if (layer == null || l == layer) preDewarpMaskSnapshots.remove(maskSnapshotKey(projectId, pageId, l))
    }

    fun updateViewportFocus(activePageId: String?, adjacentPageIds: Set<String> = emptySet()) {
        scheduler.updateViewportFocus(activePageId, adjacentPageIds)
    }

    /** Stages the user's current editor screen depends on; they run before other background stages. */
    fun updateStageFocus(stages: Set<PageWorkStage>) {
        scheduler.updateStageFocus(stages)
    }

    fun cancelPageWork(pageId: String, stage: PageWorkStage? = null) {
        scheduler.cancelPage(pageId, stage)
    }

    fun enqueueAccurateBoxing(
        projectId: String,
        pageId: String,
        priority: PriorityTier = PriorityTier.BACKGROUND_BATCH,
        alsoRenderProcessed: Boolean = true,
    ) {
        scheduler.enqueue(
            pageId = pageId,
            stage = PageWorkStage.BOXING,
            priority = priority,
        ) {
            runAccurateBoxingNow(projectId, pageId)
            if (alsoRenderProcessed) {
                enqueueProcessedRender(projectId, pageId, priority)
            }
        }
    }

    suspend fun enqueuePendingBoxesForProject(
        projectId: String,
        activePageId: String? = null,
    ) {
        val manifest = projectRepository.loadManifest(projectId) ?: return
        val active = manifest.activePages()
        if (active.isEmpty()) return
        val activeIdx = active.indexOfFirst { it.pageId == activePageId }
        val tasks = ArrayList<PageWorkTask>(active.size)

        for ((idx, page) in active.withIndex()) {
            val tier = priorityTierForIndex(idx, activeIdx)
            if (page.crop.status != AsyncStageStatus.READY) {
                tasks.add(
                    PageWorkTask(
                        pageId = page.pageId,
                        stage = PageWorkStage.BOXING,
                        basePriority = tier,
                    ) {
                        runAccurateBoxingNow(projectId, page.pageId)
                        val refreshed = projectRepository.getCachedManifestOrLoad(projectId)
                            ?.pages
                            ?.firstOrNull { it.pageId == page.pageId }
                        enqueueProcessedRender(
                            projectId = projectId,
                            pageId = page.pageId,
                            priority = PriorityTier.BACKGROUND_BATCH,
                            contentHash = refreshed?.computePipelineHash(),
                        )
                    },
                )
            } else {
                val targetHash = page.computePipelineHash()
                val needsRender = page.processed.file == null ||
                    page.processed.pipelineHash != targetHash ||
                    resolveThumbnailFile(projectId, page) == null
                if (needsRender) {
                    tasks.add(
                        PageWorkTask(
                            pageId = page.pageId,
                            stage = PageWorkStage.FILTER_RENDER,
                            contentHash = targetHash,
                            basePriority = tier,
                        ) {
                            renderAndCommitProcessedNow(
                                projectId = projectId,
                                pageId = page.pageId,
                                expectedHash = targetHash,
                            )
                        },
                    )
                }
            }
        }
        scheduler.enqueueBatch(tasks)
    }

    /**
     * Proactively enqueues canonical `FILTER_RENDER` passes for every active page whose canonical
     * `processed/page_<id>.jpg` or persistent `420px` thumbnail is missing or stale.
     */
    suspend fun enqueueProgressiveProcessedWarmup(
        projectId: String,
        activePageId: String? = null,
    ) {
        val manifest = projectRepository.loadManifest(projectId) ?: return
        val active = manifest.activePages()
        if (active.isEmpty()) return
        val activeIdx = active.indexOfFirst { it.pageId == activePageId }
        val tasks = active.mapIndexedNotNull { idx, page ->
            val targetHash = page.computePipelineHash()
            // Thumbnail first: it is a local file check. Only pages whose manifest record is current
            // pay for a (cheap, copy-free) existence check on the master folder; this used to pull a
            // full work-cache copy of every processed JPEG (SAF/SD card) on every editor exit.
            val thumbValid = resolveThumbnailFile(projectId, page) != null
            val processedValid = thumbValid &&
                page.processed.file != null &&
                page.processed.pipelineHash == targetHash &&
                projectRepository.projectFileExists(projectId, page.processed.file!!)
            if (processedValid) {
                return@mapIndexedNotNull null
            }
            PageWorkTask(
                pageId = page.pageId,
                stage = PageWorkStage.FILTER_RENDER,
                contentHash = targetHash,
                basePriority = priorityTierForIndex(idx, activeIdx),
            ) {
                renderAndCommitProcessedNow(
                    projectId = projectId,
                    pageId = page.pageId,
                    expectedHash = targetHash,
                )
            }
        }
        scheduler.enqueueBatch(tasks)
    }

    /**
     * Fire-and-forget [enqueueProgressiveProcessedWarmup] that outlives the editor, so leaving the
     * editor never waits on the per-page scan.
     */
    fun launchProgressiveProcessedWarmup(projectId: String, activePageId: String? = null) {
        backgroundScope.launch {
            runCatching { enqueueProgressiveProcessedWarmup(projectId, activePageId) }
        }
    }

    private fun priorityTierForIndex(idx: Int, activeIdx: Int): PriorityTier = when {
        idx == activeIdx -> PriorityTier.ACTIVE_PAGE
        activeIdx >= 0 && (idx == activeIdx - 1 || idx == activeIdx + 1) -> PriorityTier.ADJACENT_PAGE
        else -> PriorityTier.BACKGROUND_BATCH
    }

    private suspend fun runAccurateBoxingNow(projectId: String, pageId: String) = withContext(Dispatchers.Default) {
        val manifest = projectRepository.getCachedManifestOrLoad(projectId) ?: return@withContext
        val page = manifest.pages.firstOrNull { it.pageId == pageId } ?: return@withContext
        val srcFile = projectRepository.resolveReadableFile(projectId, page.sourceFile) ?: return@withContext
        val bmp = BitmapDecodeUtils.decodeSubsampled(srcFile, maxDim = 1440) ?: return@withContext
        try {
            val candidates = boxDetector.detectCandidates(bmp, maxCandidates = 4)
            projectRepository.updatePage(projectId, pageId) { current ->
                val keepManual = current.crop.manualEdited && current.crop.customQuad != null
                val chosenId = if (keepManual) {
                    current.crop.activeCandidateId
                } else {
                    candidates.firstOrNull()?.id
                }
                current.copy(
                    crop = current.crop.copy(
                        status = AsyncStageStatus.READY,
                        candidates = candidates,
                        activeCandidateId = chosenId,
                    ),
                )
            }
        } finally {
            bmp.recycle()
        }
    }

    fun enqueueDewarp(
        projectId: String,
        pageId: String,
        engineMode: DewarpEngineMode,
        priority: PriorityTier = PriorityTier.ACTIVE_PAGE,
        onComplete: ((TextUnskewEngine.DewarpResult) -> Unit)? = null,
    ) {
        scheduler.enqueue(
            pageId = pageId,
            stage = PageWorkStage.TEXT_UNSKEW,
            priority = priority,
        ) {
            val res = runDewarpNow(projectId, pageId, engineMode, renderPriority = priority)
            onComplete?.invoke(res)
        }
    }

    suspend fun runDewarpNow(
        projectId: String,
        pageId: String,
        engineMode: DewarpEngineMode,
        renderPriority: PriorityTier = PriorityTier.ACTIVE_PAGE,
    ): TextUnskewEngine.DewarpResult = withContext(Dispatchers.Default) {
        if (engineMode == DewarpEngineMode.NONE) {
            clearDewarpMesh(projectId, pageId)
            return@withContext TextUnskewEngine.DewarpResult(
                mesh = null,
                reliable = true,
                message = "Switched to flat crop",
            )
        }

        val manifest = projectRepository.getCachedManifestOrLoad(projectId)
            ?: return@withContext TextUnskewEngine.DewarpResult(null, false, "Project not found")
        val page = manifest.pages.firstOrNull { it.pageId == pageId }
            ?: return@withContext TextUnskewEngine.DewarpResult(null, false, "Page not found")

        val oldActiveQuad = page.crop.resolvedActiveQuad()
        val baseKey = "$projectId|$pageId"
        val hadActiveMesh = page.crop.dewarpMesh?.isValid() == true
        val baseQuad = if (hadActiveMesh) {
            preDewarpBaseQuads[baseKey] ?: page.crop.copy(dewarpMesh = null).resolvedActiveQuad()
        } else {
            oldActiveQuad.also { preDewarpBaseQuads[baseKey] = it }
        }
        // Snapshot the original unclipped masks (both layers) before applying dewarp so toggling
        // dewarp OFF restores them losslessly instead of double-warping and clipping edge strokes.
        val capturedMaskSnapshots: List<PreDewarpMaskSnapshot> = if (hadActiveMesh) emptyList() else MaskLayer.entries.mapNotNull { layer ->
            val data = page.mask(layer)
            val rel = data.maskFile?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val resolvedMask = withContext(Dispatchers.IO) {
                projectRepository.resolveReadableFile(projectId, rel)
                    ?.takeIf { it.isFile && it.length() > 0L }
                    ?.let { runCatching { it.readBytes() }.getOrNull() }
            }
            if (resolvedMask == null || resolvedMask.isEmpty()) return@mapNotNull null
            PreDewarpMaskSnapshot(
                layer = layer,
                maskRelPath = rel,
                maskPngBytes = resolvedMask,
                enabled = data.enabled,
                detectionStatus = data.detectionStatus,
                method = data.method,
                autoDetectedRegions = data.autoDetectedRegions,
                overlapsTextWarning = data.overlapsTextWarning,
                maskManuallyEdited = data.maskManuallyEdited,
                maskQuad = data.maskQuad ?: oldActiveQuad,
                maskRotationDegrees = data.maskRotationDegrees ?: page.rotationDegrees,
                postDewarpMaskVersion = data.maskVersion,
            )
        }
        val basePage = page.copy(
            crop = page.crop.copy(
                dewarpMesh = null,
                customQuad = baseQuad,
                manualEdited = true,
            ),
        )

        val warpedUpright = renderWarpedCroppedBitmap(
            projectId = projectId,
            page = basePage,
            maxDim = 1600,
            ignoreTextUnskew = true,
            ignoreDewarpMesh = true,
        ) ?: return@withContext TextUnskewEngine.DewarpResult(
            mesh = null,
            reliable = false,
            message = "Unable to decode page image for dewarping",
        )

        try {
            val result = when (engineMode) {
                // Legacy manifests carrying NEURAL_UVDOC fall back to the classical spline engine.
                DewarpEngineMode.CLASSICAL_SPLINE,
                DewarpEngineMode.NEURAL_UVDOC,
                -> textUnskewEngine.analyzeCurvedDewarp(
                    warpedUprightBitmap = warpedUpright,
                    currentRawQuad = baseQuad,
                    rotationDegrees = page.rotationDegrees,
                    intrinsics = page.cameraIntrinsics,
                )
                DewarpEngineMode.NONE -> TextUnskewEngine.DewarpResult(null, true, "Switched to flat crop")
            }

            currentCoroutineContext().ensureActive()
            val validMesh = result.mesh?.takeIf { result.reliable && it.isValid() }
            if (validMesh != null) {
                currentCoroutineContext().ensureActive()
                clearEphemeralRefinedCache(projectId, pageId)
                // Preserve customQuad and manualEdited untouched so clearing dewarpMesh later
                // always restores the exact pre-dewarp crop (even across app restarts).
                projectRepository.updatePage(projectId, pageId) { current ->
                    current.copy(
                        crop = current.crop.copy(
                            dewarpMesh = validMesh,
                        ),
                    )
                }
                val newQuad = validMesh.activeQuad().canonicalOrdered()
                currentCoroutineContext().ensureActive()
                reprojectOrClearMaskForCropChange(
                    projectId = projectId,
                    pageId = pageId,
                    oldQuad = oldActiveQuad,
                    oldRotationDegrees = page.rotationDegrees,
                    newQuad = newQuad,
                    newRotationDegrees = page.rotationDegrees,
                )
                currentCoroutineContext().ensureActive()
                val refreshed = projectRepository.getCachedManifestOrLoad(projectId)
                    ?.pages
                    ?.firstOrNull { it.pageId == pageId }
                if (refreshed != null) {
                    for (snap in capturedMaskSnapshots) {
                        preDewarpMaskSnapshots[maskSnapshotKey(projectId, pageId, snap.layer)] = snap.copy(
                            postDewarpMaskVersion = refreshed.mask(snap.layer).maskVersion,
                        )
                    }
                }
                enqueueProcessedRender(
                    projectId = projectId,
                    pageId = pageId,
                    priority = renderPriority,
                    contentHash = refreshed?.computePipelineHash(),
                )
            }
            result
        } finally {
            if (!warpedUpright.isRecycled) warpedUpright.recycle()
        }
    }

    suspend fun enqueueDewarpAll(
        projectId: String,
        engineMode: DewarpEngineMode,
        activePageId: String?,
        onComplete: (BatchDewarpOutcome) -> Unit,
    ) {
        val manifest = projectRepository.loadManifest(projectId)
        val activePages = manifest?.activePages().orEmpty()
        if (activePages.isEmpty()) {
            onComplete(BatchDewarpOutcome(engineMode, total = 0, aligned = 0, straight = 0, skipped = 0))
            return
        }

        val activeIdx = activePages.indexOfFirst { it.pageId == activePageId }
        val remaining = AtomicInteger(activePages.size)
        val aligned = AtomicInteger(0)
        val straight = AtomicInteger(0)
        val skipped = AtomicInteger(0)

        val tasks = activePages.mapIndexed { idx, page ->
            val tier = priorityTierForIndex(idx, activeIdx)
            PageWorkTask(
                pageId = page.pageId,
                stage = PageWorkStage.TEXT_UNSKEW,
                basePriority = tier,
            ) {
                try {
                    val res = runDewarpNow(
                        projectId = projectId,
                        pageId = page.pageId,
                        engineMode = engineMode,
                        renderPriority = PriorityTier.BACKGROUND_BATCH,
                    )
                    when {
                        res.reliable && res.mesh?.isValid() == true -> aligned.incrementAndGet()
                        res.message.contains("straight", ignoreCase = true) ||
                            res.message.contains("flat", ignoreCase = true) -> straight.incrementAndGet()
                        else -> skipped.incrementAndGet()
                    }
                } catch (_: Throwable) {
                    skipped.incrementAndGet()
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        onComplete(
                            BatchDewarpOutcome(
                                engineMode = engineMode,
                                total = activePages.size,
                                aligned = aligned.get(),
                                straight = straight.get(),
                                skipped = skipped.get(),
                            ),
                        )
                    }
                }
            }
        }
        scheduler.enqueueBatch(tasks)
    }

    suspend fun clearDewarpMesh(projectId: String, pageId: String) {
        scheduler.cancelPage(pageId, PageWorkStage.TEXT_UNSKEW)
        scheduler.cancelPage(pageId, PageWorkStage.FILTER_RENDER)
        clearEphemeralRefinedCache(projectId, pageId)

        val key = "$projectId|$pageId"
        val baseQuad = preDewarpBaseQuads.remove(key)
        val maskSnapshots = MaskLayer.entries.associateWith { preDewarpMaskSnapshots.remove(maskSnapshotKey(projectId, pageId, it)) }
        val manifest = projectRepository.getCachedManifestOrLoad(projectId) ?: return
        val existingPage = manifest.pages.firstOrNull { it.pageId == pageId } ?: return
        val oldQuad = existingPage.crop.resolvedActiveQuad()

        val updatedManifest = projectRepository.updatePage(projectId, pageId) { current ->
            val noMeshCrop = current.crop.copy(dewarpMesh = null)
            val fallbackQuad = noMeshCrop.resolvedActiveQuad()
            val shouldRestoreManual = baseQuad != null && baseQuad.maxCornerDistanceTo(fallbackQuad) > 0.002f
            current.copy(
                crop = if (shouldRestoreManual) {
                    noMeshCrop.copy(customQuad = baseQuad, manualEdited = true)
                } else {
                    noMeshCrop
                },
            )
        }
        val updatedPage = updatedManifest.pages.firstOrNull { it.pageId == pageId }
        if (updatedPage != null) {
            val notRestored = MaskLayer.entries.filter { layer ->
                val maskSnapshot = maskSnapshots[layer]
                val restoredLosslessly = maskSnapshot != null &&
                    existingPage.mask(layer).maskVersion == maskSnapshot.postDewarpMaskVersion &&
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val tmp = File(context.cacheDir, "mask_restore_${pageId}_${System.nanoTime()}.png")
                            try {
                                tmp.writeBytes(maskSnapshot.maskPngBytes)
                                projectRepository.writeProjectFile(projectId, maskSnapshot.maskRelPath, "image/png", tmp)
                            } finally {
                                tmp.delete()
                            }
                        }
                        projectRepository.updatePage(projectId, pageId) { current ->
                            current.updateMask(layer) { m ->
                                m.copy(
                                    enabled = maskSnapshot.enabled,
                                    detectionStatus = maskSnapshot.detectionStatus,
                                    inpaintStatus = if (maskSnapshot.enabled) {
                                        AsyncStageStatus.PENDING
                                    } else {
                                        AsyncStageStatus.READY
                                    },
                                    method = maskSnapshot.method,
                                    autoDetectedRegions = maskSnapshot.autoDetectedRegions,
                                    maskFile = maskSnapshot.maskRelPath,
                                    maskVersion = m.maskVersion + 1,
                                    overlapsTextWarning = maskSnapshot.overlapsTextWarning,
                                    maskManuallyEdited = maskSnapshot.maskManuallyEdited,
                                    maskQuad = maskSnapshot.maskQuad,
                                    maskRotationDegrees = maskSnapshot.maskRotationDegrees,
                                )
                            }
                        }
                        true
                    }.getOrDefault(false)
                !restoredLosslessly
            }
            if (notRestored.isNotEmpty()) {
                reprojectOrClearMaskForCropChange(
                    projectId = projectId,
                    pageId = pageId,
                    oldQuad = oldQuad,
                    oldRotationDegrees = existingPage.rotationDegrees,
                    newQuad = updatedPage.crop.resolvedActiveQuad(),
                    newRotationDegrees = updatedPage.rotationDegrees,
                    layers = notRestored,
                )
            }
            val refreshedPage = projectRepository.getCachedManifestOrLoad(projectId)
                ?.pages
                ?.firstOrNull { it.pageId == pageId }
                ?: updatedPage
            enqueueProcessedRender(
                projectId = projectId,
                pageId = pageId,
                priority = PriorityTier.ACTIVE_PAGE,
                contentHash = refreshedPage.computePipelineHash(),
            )
        }
    }

    fun forgetBaseCropSnapshot(projectId: String, pageId: String) {
        val key = "$projectId|$pageId"
        preDewarpBaseQuads.remove(key)
        forgetMaskSnapshots(projectId, pageId)
    }

    fun enqueueTextUnskew(
        projectId: String,
        pageId: String,
        selectIfReliable: Boolean = true,
        priority: PriorityTier = PriorityTier.ACTIVE_PAGE,
    ) {
        scheduler.enqueue(
            pageId = pageId,
            stage = PageWorkStage.TEXT_UNSKEW,
            priority = priority,
        ) {
            runTextUnskewNow(projectId, pageId, selectIfReliable)
        }
    }

    suspend fun enqueueTextUnskewAll(
        projectId: String,
        activePageId: String?,
        onBatchCompleted: ((BatchUnskewOutcome) -> Unit)? = null,
    ) {
        val manifest = projectRepository.loadManifest(projectId) ?: return
        val activePages = manifest.activePages()
        if (activePages.isEmpty()) return

        val remaining = AtomicInteger(activePages.size)
        val aligned = AtomicInteger(0)
        val straight = AtomicInteger(0)
        val skipped = AtomicInteger(0)

        val activeIdx = activePages.indexOfFirst { it.pageId == activePageId }
        val tasks = activePages.mapIndexed { idx, page ->
            val tier = priorityTierForIndex(idx, activeIdx)
            PageWorkTask(
                pageId = page.pageId,
                stage = PageWorkStage.TEXT_UNSKEW,
                basePriority = tier,
            ) {
                val res = runTextUnskewNow(projectId, page.pageId, selectIfReliable = true)
                when {
                    res != null && res.reliable && res.quad != null -> aligned.incrementAndGet()
                    res != null && res.mode == TextUnskewMode.NONE -> straight.incrementAndGet()
                    else -> skipped.incrementAndGet()
                }
                if (remaining.decrementAndGet() == 0) {
                    onBatchCompleted?.invoke(
                        BatchUnskewOutcome(
                            totalPages = activePages.size,
                            alignedCount = aligned.get(),
                            alreadyStraightCount = straight.get(),
                            skippedCount = skipped.get(),
                        ),
                    )
                }
            }
        }
        scheduler.enqueueBatch(tasks)
    }

    private suspend fun runTextUnskewNow(
        projectId: String,
        pageId: String,
        selectIfReliable: Boolean,
    ) = withContext(Dispatchers.Default) {
        val manifest = projectRepository.getCachedManifestOrLoad(projectId) ?: return@withContext null
        val page = manifest.pages.firstOrNull { it.pageId == pageId } ?: return@withContext null
        val currentRawQuad = page.crop.resolvedActiveQuad()

        // Warp and rotate the CURRENT crop upright first so text lines are horizontal & isolated
        // from desk clutter or facing book pages, then adjust the crop polygon to align its grid lines!
        val warpedUpright = renderWarpedCroppedBitmap(
            projectId = projectId,
            page = page,
            maxDim = 1280,
            ignoreTextUnskew = true,
        ) ?: return@withContext null
        try {
            val result = textUnskewEngine.analyzeWithinCrop(
                warpedUprightBitmap = warpedUpright,
                currentRawQuad = currentRawQuad,
                rotationDegrees = page.rotationDegrees,
                intrinsics = page.cameraIntrinsics,
            )
            val newQuad = if (selectIfReliable && result.reliable && result.quad != null) {
                result.quad
            } else {
                null
            }
            projectRepository.updatePage(projectId, pageId) { current ->
                val updatedCrop = current.crop.copy(
                    textUnskew = result,
                    activeCandidateId = if (newQuad != null) {
                        CropData.TEXT_UNSKEW_CANDIDATE_ID
                    } else {
                        current.crop.activeCandidateId
                    },
                    manualEdited = if (newQuad != null) {
                        false
                    } else {
                        current.crop.manualEdited
                    },
                )
                current.copy(crop = updatedCrop)
            }
            if (newQuad != null) {
                reprojectOrClearMaskForCropChange(
                    projectId = projectId,
                    pageId = pageId,
                    oldQuad = currentRawQuad,
                    oldRotationDegrees = page.rotationDegrees,
                    newQuad = newQuad,
                    newRotationDegrees = page.rotationDegrees,
                )
                enqueueProcessedRender(projectId, pageId, PriorityTier.BACKGROUND_BATCH)
            }
            result
        } finally {
            warpedUpright.recycle()
        }
    }

    fun enqueueFingerDetect(
        projectId: String,
        pageId: String,
        priority: PriorityTier = PriorityTier.ACTIVE_PAGE,
        layer: MaskLayer = MaskLayer.FINGERS,
    ) {
        scheduler.enqueue(
            pageId = pageId,
            stage = detectStage(layer),
            priority = priority,
        ) {
            runFingerDetectNow(projectId, pageId, layer)
        }
    }

    private fun detectStage(layer: MaskLayer) = when (layer) {
        MaskLayer.FINGERS -> PageWorkStage.FINGER_DETECT
        MaskLayer.CONTENT -> PageWorkStage.CONTENT_DETECT
    }

    suspend fun enqueueFingerDetectAll(
        projectId: String,
        activePageId: String?,
        preserveManualMasks: Boolean = true,
        skipAlreadyDetected: Boolean = false,
        layer: MaskLayer = MaskLayer.FINGERS,
    ): Int {
        val manifest = projectRepository.loadManifest(projectId) ?: return 0
        val activePages = manifest.activePages()
        val activeIdx = activePages.indexOfFirst { it.pageId == activePageId }
        val targets = activePages.mapIndexedNotNull { idx, page ->
            val m = page.mask(layer)
            val keepManual = preserveManualMasks && m.maskManuallyEdited && m.maskFile != null
            val keepReady = skipAlreadyDetected &&
                m.detectionStatus == AsyncStageStatus.READY &&
                m.maskFile != null
            if (keepManual || keepReady) {
                null
            } else {
                idx to page
            }
        }
        val tasks = targets.map { (idx, page) ->
            val tier = priorityTierForIndex(idx, activeIdx)
            PageWorkTask(
                pageId = page.pageId,
                stage = detectStage(layer),
                basePriority = tier,
            ) {
                runFingerDetectNow(projectId, page.pageId, layer)
            }
        }
        scheduler.enqueueBatch(tasks)
        return targets.size
    }

    private suspend fun runFingerDetectNow(
        projectId: String,
        pageId: String,
        layer: MaskLayer = MaskLayer.FINGERS,
    ) = withContext(Dispatchers.Default) {
        val manifest = projectRepository.getCachedManifestOrLoad(projectId) ?: return@withContext
        val page = manifest.pages.firstOrNull { it.pageId == pageId } ?: return@withContext
        val activeQuad = page.crop.resolvedActiveQuad()

        // Fingers use padded outside-crop context so small edge fingertips backed by finger body
        // outside the crop quad are reliably detected. Content isolation runs on the exact crop.
        val maskBitmap: Bitmap
        val regions: Int
        val overlapsText: Boolean
        when (layer) {
            MaskLayer.FINGERS -> {
                val warpedCtx = renderWarpedCroppedBitmapWithContext(
                    projectId = projectId,
                    page = page,
                    maxInnerDim = 1024,
                    padFraction = 0.14f,
                ) ?: return@withContext
                try {
                    val r = fingerEngine.detectFingersWithContext(warpedCtx, maskMaxDim = 512)
                    maskBitmap = r.maskBitmap
                    regions = r.regionCount
                    overlapsText = r.overlapsTextWarning
                } finally {
                    if (!warpedCtx.bitmap.isRecycled) warpedCtx.bitmap.recycle()
                }
            }
            MaskLayer.CONTENT -> {
                val warped = renderWarpedCroppedBitmap(projectId, page, maxDim = 1024) ?: return@withContext
                try {
                    val r = contentEngine.isolateContent(warped, maskMaxDim = 512)
                    maskBitmap = r.maskBitmap
                    regions = if (r.found) r.edgeRegions.coerceAtLeast(1) else 0
                    overlapsText = false
                } finally {
                    if (!warped.isRecycled) warped.recycle()
                }
            }
        }
        try {
            val maskRelPath = layer.maskRelPath(page.pageId)
            val tmp = File(context.cacheDir, "mask_${page.pageId}_${System.nanoTime()}.png")
            try {
                BitmapDecodeUtils.saveAlphaMaskPng(maskBitmap, tmp)
                projectRepository.writeProjectFile(projectId, maskRelPath, "image/png", tmp)
            } finally {
                tmp.delete()
            }
            projectRepository.updatePage(projectId, pageId) { current ->
                current.updateMask(layer) { m ->
                    m.copy(
                        detectionStatus = AsyncStageStatus.READY,
                        autoDetectedRegions = regions,
                        maskFile = maskRelPath,
                        maskVersion = m.maskVersion + 1,
                        overlapsTextWarning = overlapsText,
                        maskManuallyEdited = false,
                        maskQuad = activeQuad,
                        maskRotationDegrees = current.rotationDegrees,
                    )
                }
            }
            forgetMaskSnapshots(projectId, pageId, layer)
            clearEphemeralRefinedCache(projectId, pageId)
        } finally {
            maskBitmap.recycle()
        }
    }

    suspend fun saveEditedMask(
        projectId: String,
        pageId: String,
        maskBitmap: Bitmap,
        method: FingerRemovalMethod,
        enableAndRender: Boolean,
        markAsManualEdit: Boolean = true,
        layer: MaskLayer = MaskLayer.FINGERS,
    ) = withContext(Dispatchers.IO) {
        val maskRelPath = layer.maskRelPath(pageId)
        val tmp = File(context.cacheDir, "mask_edit_${pageId}_${System.nanoTime()}.png")
        try {
            BitmapDecodeUtils.saveAlphaMaskPng(maskBitmap, tmp)
            projectRepository.writeProjectFile(projectId, maskRelPath, "image/png", tmp)
        } finally {
            tmp.delete()
        }
        val hasMaskPixels = hasAnyNonZeroAlpha(maskBitmap)
        forgetMaskSnapshots(projectId, pageId, layer)
        clearEphemeralRefinedCache(projectId, pageId)
        projectRepository.updatePage(projectId, pageId) { current ->
            current.updateMask(layer) { m ->
                val nextEnabled = when {
                    enableAndRender -> hasMaskPixels
                    !hasMaskPixels -> false
                    else -> m.enabled
                }
                m.copy(
                    enabled = nextEnabled,
                    detectionStatus = AsyncStageStatus.READY,
                    inpaintStatus = if (nextEnabled && enableAndRender) {
                        AsyncStageStatus.PENDING
                    } else if (!nextEnabled) {
                        AsyncStageStatus.READY
                    } else {
                        m.inpaintStatus
                    },
                    method = method,
                    maskFile = maskRelPath,
                    maskVersion = m.maskVersion + 1,
                    maskManuallyEdited = markAsManualEdit || m.maskManuallyEdited,
                    maskQuad = current.crop.resolvedActiveQuad(),
                    maskRotationDegrees = current.rotationDegrees,
                )
            }
        }
        if (enableAndRender) {
            enqueueProcessedRender(
                projectId = projectId,
                pageId = pageId,
                priority = PriorityTier.ACTIVE_PAGE,
                stage = PageWorkStage.FINGER_INPAINT,
            )
        }
    }

    /**
     * Reprojects an existing finger mask into the new crop/rotation coordinate space via exact
     * projective homography whenever a page is re-cropped or rotated. If all masked finger pixels
     * were cropped outside the new page bounds, cleanly clears finger-removal state so the UI
     * never misaligns masks or falsely reports "Fingers removed".
     */
    suspend fun reprojectOrClearMaskForCropChange(
        projectId: String,
        pageId: String,
        oldQuad: NormalizedQuad,
        oldRotationDegrees: Int,
        newQuad: NormalizedQuad,
        newRotationDegrees: Int,
        layers: Collection<MaskLayer> = MaskLayer.entries,
    ) {
        for (layer in layers) {
            reprojectOrClearLayer(projectId, pageId, oldQuad, oldRotationDegrees, newQuad, newRotationDegrees, layer)
        }
    }

    private suspend fun reprojectOrClearLayer(
        projectId: String,
        pageId: String,
        oldQuad: NormalizedQuad,
        oldRotationDegrees: Int,
        newQuad: NormalizedQuad,
        newRotationDegrees: Int,
        layer: MaskLayer,
    ) = withContext(Dispatchers.Default) {
        val manifest = projectRepository.getCachedManifestOrLoad(projectId) ?: return@withContext
        val page = manifest.pages.firstOrNull { it.pageId == pageId } ?: return@withContext
        val layerMask = page.mask(layer)
        val maskRelPath = layerMask.maskFile ?: return@withContext
        val refQuad = layerMask.maskQuad ?: oldQuad
        val refRot = layerMask.maskRotationDegrees ?: oldRotationDegrees

        val sameCrop = refRot == newRotationDegrees && refQuad.maxCornerDistanceTo(newQuad) < 0.002f
        if (sameCrop) return@withContext

        val maskFile = projectRepository.resolveReadableFile(projectId, maskRelPath)
        val oldMaskBmp = maskFile?.let { BitmapDecodeUtils.loadAlphaMaskPng(it) }
        if (oldMaskBmp == null) {
            projectRepository.updatePage(projectId, pageId) { current ->
                current.updateMask(layer) { clearedMask(it) }
            }
            return@withContext
        }

        // Compute new mask dimensions preserving the new crop's upright aspect ratio
        val srcW = page.sourceWidth.coerceAtLeast(1)
        val srcH = page.sourceHeight.coerceAtLeast(1)
        val (unrotW, unrotH) = PerspectiveWarpEngine.computeOutputDimensions(
            quad = newQuad.canonicalOrdered(),
            imageWidth = srcW,
            imageHeight = srcH,
            intrinsics = page.cameraIntrinsics,
            maxOutputDim = 512,
        )
        val normNewRot = ((newRotationDegrees % 360) + 360) % 360
        val targetMaskW = if (normNewRot == 90 || normNewRot == 270) unrotH else unrotW
        val targetMaskH = if (normNewRot == 90 || normNewRot == 270) unrotW else unrotH

        var newMaskBmp: Bitmap? = null
        try {
            val (reprojected, survivingPixels) = PerspectiveWarpEngine.reprojectAlphaMask(
                oldMask = oldMaskBmp,
                oldQuad = refQuad,
                oldRotationDegrees = refRot,
                newQuad = newQuad,
                newRotationDegrees = newRotationDegrees,
                targetWidth = targetMaskW,
                targetHeight = targetMaskH,
            )
            newMaskBmp = reprojected

            if (survivingPixels >= 16) {
                val tmp = File(context.cacheDir, "mask_reproj_${pageId}_${System.nanoTime()}.png")
                try {
                    BitmapDecodeUtils.saveAlphaMaskPng(reprojected, tmp)
                    projectRepository.writeProjectFile(projectId, maskRelPath, "image/png", tmp)
                } finally {
                    tmp.delete()
                }
                projectRepository.updatePage(projectId, pageId) { current ->
                    current.updateMask(layer) { m ->
                        m.copy(
                            inpaintStatus = if (m.enabled) AsyncStageStatus.PENDING else m.inpaintStatus,
                            maskVersion = m.maskVersion + 1,
                            maskQuad = newQuad,
                            maskRotationDegrees = newRotationDegrees,
                        )
                    }
                }
            } else {
                // Masked fingers were completely cropped out of the page -> reset refine state cleanly!
                runCatching { projectRepository.deleteProjectFile(projectId, maskRelPath) }
                projectRepository.updatePage(projectId, pageId) { current ->
                    current.updateMask(layer) { clearedMask(it) }
                }
            }
        } finally {
            if (!oldMaskBmp.isRecycled) oldMaskBmp.recycle()
            if (newMaskBmp != null && !newMaskBmp.isRecycled) newMaskBmp.recycle()
        }
    }

    private fun clearedMask(m: FingerRefineData) = m.copy(
        enabled = false,
        detectionStatus = AsyncStageStatus.PENDING,
        inpaintStatus = AsyncStageStatus.PENDING,
        autoDetectedRegions = 0,
        maskFile = null,
        maskVersion = m.maskVersion + 1,
        overlapsTextWarning = false,
        maskManuallyEdited = false,
        maskQuad = null,
        maskRotationDegrees = null,
    )

    suspend fun applyBatchFingerRemoval(
        projectId: String,
        method: FingerRemovalMethod,
        activePageId: String?,
        layer: MaskLayer = MaskLayer.FINGERS,
    ) {
        val updated = projectRepository.updateManifest(projectId) { manifest ->
            manifest.copy(
                pages = manifest.pages.map { page ->
                    val m = page.mask(layer)
                    if (!page.isDeleted && m.maskFile != null &&
                        (m.autoDetectedRegions > 0 || m.maskVersion > 0)
                    ) {
                        page.updateMask(layer) {
                            it.copy(enabled = true, method = method, inpaintStatus = AsyncStageStatus.PENDING)
                        }
                    } else {
                        page
                    }
                },
            )
        }
        val activePages = updated.activePages()
        val activeIdx = activePages.indexOfFirst { it.pageId == activePageId }
        val tasks = activePages
            .mapIndexedNotNull { idx, page ->
                if (!page.mask(layer).enabled || page.mask(layer).maskFile == null) return@mapIndexedNotNull null
                val tier = priorityTierForIndex(idx, activeIdx)
                val targetHash = page.computePipelineHash()
                PageWorkTask(
                    pageId = page.pageId,
                    stage = PageWorkStage.FINGER_INPAINT,
                    contentHash = targetHash,
                    basePriority = tier,
                ) {
                    renderAndCommitProcessedNow(projectId, page.pageId, expectedHash = targetHash)
                }
            }
        scheduler.enqueueBatch(tasks)
    }

    suspend fun applyFilterToAll(
        projectId: String,
        filterConfig: FilterConfig,
        activePageId: String?,
    ) {
        val updated = projectRepository.updateManifest(projectId) { manifest ->
            manifest.copy(
                pages = manifest.pages.map { page ->
                    if (!page.isDeleted) page.copy(filter = filterConfig) else page
                },
            )
        }
        val active = updated.activePages()
        val activeIdx = active.indexOfFirst { it.pageId == activePageId }
        val tasks = active.mapIndexed { idx, page ->
            val targetHash = page.computePipelineHash()
            PageWorkTask(
                pageId = page.pageId,
                stage = PageWorkStage.FILTER_RENDER,
                contentHash = targetHash,
                basePriority = priorityTierForIndex(idx, activeIdx),
            ) {
                renderAndCommitProcessedNow(projectId, page.pageId, expectedHash = targetHash)
            }
        }
        scheduler.enqueueBatch(tasks)
    }

    suspend fun applyDeshadowToAll(
        projectId: String,
        enabled: Boolean,
        activePageId: String?,
    ) {
        val updated = projectRepository.updateManifest(projectId) { manifest ->
            manifest.copy(
                pages = manifest.pages.map { page ->
                    if (!page.isDeleted) {
                        val migratedFilterId = if (page.filter.filterId == DocumentFilterId.DEEP_DESHADOW) {
                            DocumentFilterId.ORIGINAL
                        } else {
                            page.filter.filterId
                        }
                        page.copy(
                            filter = page.filter.copy(
                                filterId = migratedFilterId,
                                deshadowEnabled = enabled,
                            ),
                        )
                    } else {
                        page
                    }
                },
            )
        }
        val active = updated.activePages()
        val activeIdx = active.indexOfFirst { it.pageId == activePageId }
        val tasks = active.mapIndexed { idx, page ->
            val targetHash = page.computePipelineHash()
            PageWorkTask(
                pageId = page.pageId,
                stage = PageWorkStage.FILTER_RENDER,
                contentHash = targetHash,
                basePriority = priorityTierForIndex(idx, activeIdx),
            ) {
                renderAndCommitProcessedNow(projectId, page.pageId, expectedHash = targetHash)
            }
        }
        scheduler.enqueueBatch(tasks)
    }

    fun enqueueProcessedRender(
        projectId: String,
        pageId: String,
        priority: PriorityTier = PriorityTier.ACTIVE_PAGE,
        stage: PageWorkStage = PageWorkStage.FILTER_RENDER,
        contentHash: String? = null,
    ) {
        scheduler.enqueue(
            pageId = pageId,
            stage = stage,
            contentHash = contentHash,
            priority = priority,
        ) {
            renderAndCommitProcessedNow(projectId, pageId, expectedHash = contentHash)
        }
    }

    /**
     * Pure in-memory render directly from `page.sourceFile` for PDF export and Stage-2 size
     * calibration. Never writes `processed/page_<id>.jpg`, never writes thumbnails, and never
     * mutates `project.json`. Falls back to `page.processed.file` ONLY if `page.sourceFile`
     * was deleted from disk (e.g. Clear Storage Mode 2).
     */
    suspend fun renderBitmapFromSourceForExport(
        projectId: String,
        page: PageEntry,
        maxOutputDim: Int = 3508,
    ): Bitmap? = withContext(Dispatchers.Default) {
        currentCoroutineContext().ensureActive()
        val srcFile = projectRepository.resolveReadableFile(projectId, page.sourceFile)
            ?.takeIf { it.isFile && it.length() > 0L }
        if (srcFile == null) {
            val procRel = page.processed.file ?: return@withContext null
            val procFile = projectRepository.resolveReadableFile(projectId, procRel)
                ?.takeIf { it.isFile && it.length() > 0L }
                ?: return@withContext null
            return@withContext BitmapDecodeUtils.decodeSubsampled(procFile, maxDim = maxOutputDim)
        }

        val warped = renderWarpedCroppedBitmap(
            projectId = projectId,
            page = page,
            maxDim = maxOutputDim,
        ) ?: return@withContext null
        var refined: Bitmap = warped
        var filtered: Bitmap? = null
        try {
            currentCoroutineContext().ensureActive()
            refined = applyRemovalMasks(projectId, page, warped)
            currentCoroutineContext().ensureActive()
            filtered = filterEngine.applyFilter(refined, page.filter)
            filtered
        } finally {
            if (refined !== filtered && refined !== warped && !refined.isRecycled) {
                refined.recycle()
            }
            if (warped !== filtered && !warped.isRecycled) {
                warped.recycle()
            }
        }
    }

    /**
     * Full non-destructive high-resolution render pipeline for a single page:
     * `source/` -> ROI Full-Res Perspective Warp (+ Rotation) -> Finger Inpaint (PRE-FILTER!) -> Filter ->
     * canonical single `processed/page_<pageId>.jpg` (overwrites in-place, zero storage bloat!).
     */
    suspend fun renderAndCommitProcessedNow(
        projectId: String,
        pageId: String,
        maxOutputDim: Int = 3508,
        expectedHash: String? = null,
    ): File? = withContext(Dispatchers.Default) {
        val manifest = projectRepository.getCachedManifestOrLoad(projectId) ?: return@withContext null
        val page = manifest.pages.firstOrNull { it.pageId == pageId } ?: return@withContext null
        val targetHash = page.computePipelineHash()
        if (expectedHash != null && targetHash != expectedHash) {
            return@withContext null
        }
        val canonicalRelPath = "processed/page_${page.pageId}.jpg"

        // Short-circuit if processed render is already fresh and at sufficient resolution
        val existingDim = max(page.processed.width, page.processed.height)
        if (page.processed.pipelineHash == targetHash &&
            page.processed.file == canonicalRelPath &&
            existingDim > 0
        ) {
            val existing = projectRepository.resolveReadableFile(projectId, canonicalRelPath)
            if (existing != null && existing.isFile && existing.length() > 0L) {
                if (resolveThumbnailFile(projectId, page) == null) {
                    val thumbSrc = BitmapDecodeUtils.decodeSubsampled(existing, maxDim = 420)
                    if (thumbSrc != null) {
                        try {
                            savePersistentThumbnail(projectId, page.pageId, targetHash, thumbSrc)
                        } finally {
                            if (!thumbSrc.isRecycled) thumbSrc.recycle()
                        }
                    }
                }
                deleteEphemeralRefinedDiskFile(projectId, page.pageId)
                return@withContext existing
            }
        }

        val warped = renderWarpedCroppedBitmap(projectId, page, maxDim = maxOutputDim) ?: return@withContext null
        var refined: Bitmap = warped
        var filtered: Bitmap? = null
        try {
            currentCoroutineContext().ensureActive()
            // Stage 2: Finger removal + Isolate Content strictly AFTER warp and strictly BEFORE filters!
            refined = applyRemovalMasks(projectId, page, warped)

            currentCoroutineContext().ensureActive()
            // Stage 3: Document enhancement filter (with optional composable Deshadow pre-pass)
            filtered = filterEngine.applyFilter(refined, page.filter)

            currentCoroutineContext().ensureActive()
            val tmp = File(context.cacheDir, "render_${page.pageId}_${System.nanoTime()}.jpg")
            val writtenBytes = try {
                // High quality (96) preserves razor-sharp text edges through downstream PDF export
                BitmapDecodeUtils.compressJpegToFile(filtered, tmp, quality = 96)
                currentCoroutineContext().ensureActive()
                projectRepository.writeProjectFile(projectId, canonicalRelPath, "image/jpeg", tmp)
            } finally {
                tmp.delete()
            }

            // Persist lightweight 420px thumbnail in filesDir/page_thumbs/ (immune to cacheDir purges!)
            runCatching {
                savePersistentThumbnail(projectId, page.pageId, targetHash, filtered)
            }

            // Remove any legacy hashed processed files (`page_<id>_<hash>.jpg`) so processed/ never bloats!
            val prevFile = page.processed.file
            if (!prevFile.isNullOrBlank() && prevFile != canonicalRelPath) {
                runCatching { projectRepository.deleteProjectFile(projectId, prevFile) }
            }
            runCatching {
                projectRepository.cleanupLegacyProcessedFilesForPage(projectId, page.pageId, canonicalRelPath)
            }

            val outW = filtered.width
            val outH = filtered.height
            currentCoroutineContext().ensureActive()
            projectRepository.updatePage(projectId, pageId) { current ->
                if (current.computePipelineHash() != targetHash) {
                    current
                } else {
                    current.copy(
                        refine = if (current.refine.enabled) {
                            current.refine.copy(inpaintStatus = AsyncStageStatus.READY)
                        } else {
                            current.refine
                        },
                        content = if (current.content.enabled) {
                            current.content.copy(inpaintStatus = AsyncStageStatus.READY)
                        } else {
                            current.content
                        },
                        processed = ProcessedRecord(
                            file = canonicalRelPath,
                            pipelineHash = targetHash,
                            width = outW,
                            height = outH,
                            sizeBytes = writtenBytes,
                        ),
                    )
                }
            }
            deleteEphemeralRefinedDiskFile(projectId, page.pageId)
            projectRepository.resolveReadableFile(projectId, canonicalRelPath)
        } finally {
            if (filtered != null && filtered !== refined && !filtered.isRecycled) filtered.recycle()
            if (refined !== warped && !refined.isRecycled) refined.recycle()
            if (!warped.isRecycled) warped.recycle()
        }
    }

    /**
     * Resolves a persistent 420px Arrange thumbnail inside `filesDir/page_thumbs/` so Android
     * low-storage cache pruning can never blank Arrange tiles.
     */
    fun resolveThumbnailFile(projectId: String, page: PageEntry): File? {
        val dir = File(context.filesDir, "page_thumbs/$projectId")
        val targetHash = page.computePipelineHash()
        val exact = File(dir, "thumb_${page.pageId}_$targetHash.jpg")
        if (exact.isFile && exact.length() > 0L) return exact
        val procHash = page.processed.pipelineHash
        if (procHash.isNotBlank() && procHash != targetHash) {
            val matchingProc = File(dir, "thumb_${page.pageId}_$procHash.jpg")
            if (matchingProc.isFile && matchingProc.length() > 0L) return matchingProc
        }
        return null
    }

    private fun savePersistentThumbnail(
        projectId: String,
        pageId: String,
        pipelineHash: String,
        sourceBitmap: Bitmap,
    ) {
        val dir = File(context.filesDir, "page_thumbs/$projectId").apply { mkdirs() }
        val targetFile = File(dir, "thumb_${pageId}_${pipelineHash}.jpg")
        val w = sourceBitmap.width
        val h = sourceBitmap.height
        if (w <= 0 || h <= 0) return

        val longest = max(w, h)
        val maxThumbDim = 420
        val (tw, th) = if (longest > maxThumbDim) {
            val scale = maxThumbDim.toFloat() / longest.toFloat()
            max(1, (w * scale).roundToInt()) to max(1, (h * scale).roundToInt())
        } else {
            w to h
        }

        val scaled = if (tw != w || th != h) {
            BitmapDecodeUtils.scaleDownAntiAliased(sourceBitmap, tw, th)
        } else {
            sourceBitmap
        }
        try {
            val tmp = File(dir, "tmp_${pageId}_${System.nanoTime()}.jpg")
            BitmapDecodeUtils.compressJpegToFile(scaled, tmp, quality = 86)
            if (targetFile.exists()) targetFile.delete()
            if (!tmp.renameTo(targetFile)) {
                tmp.copyTo(targetFile, overwrite = true)
                tmp.delete()
            }
            val prefix = "thumb_${pageId}_"
            dir.listFiles()?.forEach { f ->
                if (f.name.startsWith(prefix) && f.name != targetFile.name) {
                    f.delete()
                }
            }
        } finally {
            if (scaled !== sourceBitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    fun clearEphemeralRefinedCache(projectId: String, pageId: String? = null) {
        val prefix = if (pageId != null) "${projectId}_${pageId}_" else "${projectId}_"
        val keys = ephemeralMemoryCache.snapshot().keys
        for (k in keys) {
            if (k.startsWith(prefix)) {
                ephemeralMemoryCache.remove(k)
            }
        }
        val filtKeys = filteredPreviewMemoryCache.snapshot().keys
        for (k in filtKeys) {
            if (k.startsWith(prefix)) {
                filteredPreviewMemoryCache.remove(k)
            }
        }
        if (pageId != null) {
            deleteEphemeralRefinedDiskFile(projectId, pageId)
            deleteEphemeralFilteredDiskFiles(projectId, pageId)
        } else {
            val keyPrefix = "$projectId|"
            ephemeralDiskKeys.keys.removeAll { it.startsWith(keyPrefix) }
            runCatching { File(context.filesDir, "ephemeral_refined/$projectId").deleteRecursively() }
            runCatching { File(context.filesDir, "ephemeral_filtered/$projectId").deleteRecursively() }
        }
    }

    fun clearAllEphemeralCaches() {
        ephemeralMemoryCache.evictAll()
        filteredPreviewMemoryCache.evictAll()
        ephemeralDiskKeys.clear()
        preDewarpBaseQuads.clear()
        preDewarpMaskSnapshots.clear()
        runCatching { File(context.filesDir, "ephemeral_refined").deleteRecursively() }
        runCatching { File(context.filesDir, "ephemeral_filtered").deleteRecursively() }
    }

    private fun deleteEphemeralRefinedDiskFile(projectId: String, pageId: String) {
        ephemeralDiskKeys.remove("$projectId|$pageId")
        val dir = File(context.filesDir, "ephemeral_refined/$projectId")
        runCatching { File(dir, "refined_${pageId}.jpg").delete() }
        runCatching { File(dir, "refined_${pageId}.key").delete() }
    }

    private fun deleteEphemeralFilteredDiskFiles(projectId: String, pageId: String, keepName: String? = null) {
        val dir = File(context.filesDir, "ephemeral_filtered/$projectId")
        if (!dir.isDirectory) return
        val prefix = "filt_${pageId}_"
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith(prefix) && f.name != keepName) {
                runCatching { f.delete() }
            }
        }
    }

    fun peekCachedFilteredPreview(
        projectId: String,
        page: PageEntry,
        overrideFilter: FilterConfig? = null,
    ): Bitmap? {
        val effective = if (overrideFilter != null) page.copy(filter = overrideFilter) else page
        val key = "${projectId}_${page.pageId}_${effective.computePipelineHash()}"
        return filteredPreviewMemoryCache.get(key)?.takeIf { !it.isRecycled }
    }

    /**
     * Loads or renders a pipelineHash-exact filtered preview for the Filters carousel (active + adjacent
     * peeking pages). Backed by RAM LRU + temporary session disk cache in `filesDir/ephemeral_filtered`
     * (cleaned up automatically when exiting Editor or after PDF export), eliminating Deshadow popping
     * and raw-photo flashes while swiping.
     */
    suspend fun renderFilteredPreviewBitmap(
        projectId: String,
        page: PageEntry,
        overrideFilter: FilterConfig? = null,
        maxDim: Int = 1800,
    ): Bitmap? = withContext(Dispatchers.Default) {
        val effective = if (overrideFilter != null) page.copy(filter = overrideFilter) else page
        val targetHash = effective.computePipelineHash()
        val memKey = "${projectId}_${page.pageId}_$targetHash"
        filteredPreviewMemoryCache.get(memKey)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        val filtDir = File(context.filesDir, "ephemeral_filtered/$projectId")
        val filtName = "filt_${page.pageId}_$targetHash.jpg"
        val filtFile = File(filtDir, filtName)
        if (filtFile.isFile && filtFile.length() > 0L) {
            val decoded = BitmapDecodeUtils.decodeSubsampled(filtFile, maxDim = maxDim)
            if (decoded != null && !decoded.isRecycled) {
                filteredPreviewMemoryCache.put(memKey, decoded)
                return@withContext decoded
            }
        }

        // Reuse canonical on-disk processed file immediately if its hash already matches!
        val procRel = page.processed.file
        if (!procRel.isNullOrBlank() && page.processed.pipelineHash == targetHash) {
            val procFile = projectRepository.resolveReadableFile(projectId, procRel)
                ?.takeIf { it.isFile && it.length() > 0L }
            if (procFile != null) {
                val decoded = BitmapDecodeUtils.decodeSubsampled(procFile, maxDim = maxDim)
                if (decoded != null && !decoded.isRecycled) {
                    filteredPreviewMemoryCache.put(memKey, decoded)
                    return@withContext decoded
                }
            }
        }

        val base = renderRefinePreviewBitmap(
            projectId = projectId,
            page = effective,
            applyInpainting = true,
            maxDim = maxDim,
        ) ?: return@withContext null

        val rendered = filterEngine.applyFilter(base, effective.filter)
        if (!rendered.isRecycled) {
            filteredPreviewMemoryCache.put(memKey, rendered)
            runCatching {
                filtDir.mkdirs()
                val tmp = File(filtDir, "tmp_${page.pageId}_${System.nanoTime()}.jpg")
                BitmapDecodeUtils.compressJpegToFile(rendered, tmp, quality = 90)
                if (filtFile.exists()) filtFile.delete()
                if (!tmp.renameTo(filtFile)) {
                    tmp.copyTo(filtFile, overwrite = true)
                    tmp.delete()
                }
                deleteEphemeralFilteredDiskFiles(projectId, page.pageId, keepName = filtName)
            }
        }
        rendered
    }

    private fun computePreFilterKey(
        page: PageEntry,
        applyInpainting: Boolean,
        maxDim: Int,
    ): String {
        val preFilterHash = page.copy(filter = FilterConfig()).computePipelineHash()
        return "${preFilterHash}_${if (applyInpainting) 1 else 0}_$maxDim"
    }

    /**
     * Renders cropped pre-filter preview for Refine or live Filter preview, backed by a compact
     * ephemeral cache (3-entry LRU in memory + optional ephemeral disk file in `filesDir/ephemeral_refined`)
     * so switching filters on a page is instantaneous without re-warping or re-inpainting.
     */
    suspend fun renderRefinePreviewBitmap(
        projectId: String,
        page: PageEntry,
        applyInpainting: Boolean,
        maxDim: Int = 1800,
    ): Bitmap? = withContext(Dispatchers.Default) {
        val preFilterKey = computePreFilterKey(page, applyInpainting, maxDim)
        val memKey = "${projectId}_${page.pageId}_$preFilterKey"
        val memHit = ephemeralMemoryCache.get(memKey)
        if (memHit != null && !memHit.isRecycled) {
            return@withContext memHit
        }

        val ephDir = File(context.filesDir, "ephemeral_refined/$projectId")
        val ephImgFile = File(ephDir, "refined_${page.pageId}.jpg")
        val ephKeyFile = File(ephDir, "refined_${page.pageId}.key")

        if (applyInpainting) {
            val diskKey = ephemeralDiskKeys["$projectId|${page.pageId}"]
                ?: runCatching { ephKeyFile.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
            if (diskKey == preFilterKey && ephImgFile.isFile && ephImgFile.length() > 0L) {
                val decoded = BitmapDecodeUtils.decodeSubsampled(ephImgFile, maxDim = maxDim)
                if (decoded != null && !decoded.isRecycled) {
                    ephemeralMemoryCache.put(memKey, decoded)
                    return@withContext decoded
                }
            }
        }

        val warped = renderWarpedCroppedBitmap(projectId, page, maxDim = maxDim) ?: return@withContext null
        val result: Bitmap = if (!applyInpainting) {
            warped
        } else {
            val inpainted = applyRemovalMasks(projectId, page, warped)
            if (inpainted !== warped && !warped.isRecycled) warped.recycle()
            inpainted
        }

        if (applyInpainting && !result.isRecycled) {
            runCatching {
                ephDir.mkdirs()
                val tmp = File(ephDir, "tmp_${page.pageId}_${System.nanoTime()}.jpg")
                BitmapDecodeUtils.compressJpegToFile(result, tmp, quality = 94)
                if (ephImgFile.exists()) ephImgFile.delete()
                if (!tmp.renameTo(ephImgFile)) {
                    tmp.copyTo(ephImgFile, overwrite = true)
                    tmp.delete()
                }
                ephKeyFile.writeText(preFilterKey)
                ephemeralDiskKeys["$projectId|${page.pageId}"] = preFilterKey
            }
        }
        if (!result.isRecycled) {
            ephemeralMemoryCache.put(memKey, result)
        }
        result
    }

    /** Fast on-the-fly in-memory filter compute for responsive preview without disk churn. */
    suspend fun computeLiveFilterPreview(
        basePreFilterBitmap: Bitmap,
        filterConfig: FilterConfig,
    ): Bitmap = withContext(Dispatchers.Default) {
        filterEngine.applyFilter(basePreFilterBitmap, filterConfig)
    }

    suspend fun renderWarpedCroppedBitmap(
        projectId: String,
        page: PageEntry,
        maxDim: Int = 1400,
        ignoreTextUnskew: Boolean = false,
        ignoreDewarpMesh: Boolean = false,
    ): Bitmap? = withContext(Dispatchers.Default) {
        val srcFile = projectRepository.resolveReadableFile(projectId, page.sourceFile) ?: return@withContext null
        val mesh = if (!ignoreDewarpMesh) page.crop.dewarpMesh?.takeIf { it.isValid() } else null
        if (mesh != null) {
            val (roiBmp, adjustedMesh) = BitmapDecodeUtils.decodeRegionForMesh(
                file = srcFile,
                mesh = mesh,
                targetMaxDim = maxDim,
            ) ?: return@withContext null
            return@withContext try {
                warpEngine.warpDocumentWithMesh(
                    source = roiBmp,
                    mesh = adjustedMesh,
                    maxOutputDim = maxDim,
                )
            } finally {
                if (!roiBmp.isRecycled) roiBmp.recycle()
            }
        }

        val activeQuad = page.crop.resolvedActiveQuad()
        val (src, remappedQuad) = BitmapDecodeUtils.decodeRegionForQuad(
            file = srcFile,
            quad = activeQuad,
            targetMaxDim = maxDim,
        ) ?: return@withContext null
        try {
            val unskewToUse = if (
                !ignoreTextUnskew &&
                !page.crop.manualEdited &&
                page.crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID &&
                page.crop.textUnskew.reliable &&
                page.crop.textUnskew.homography3x3.size == 9
            ) {
                page.crop.textUnskew
            } else {
                null
            }
            warpEngine.warpDocument(
                source = src,
                quad = remappedQuad,
                rotationDegrees = page.rotationDegrees,
                intrinsics = page.cameraIntrinsics,
                textUnskew = unskewToUse,
                maxOutputDim = maxDim,
            )
        } finally {
            if (!src.isRecycled) src.recycle()
        }
    }

    /**
     * Renders the cropped page together with a padded border of surrounding raw pixels (alpha = 0
     * outside camera frame bounds) for outside-crop context finger detection.
     */
    suspend fun renderWarpedCroppedBitmapWithContext(
        projectId: String,
        page: PageEntry,
        maxInnerDim: Int = 1024,
        padFraction: Float = 0.14f,
        ignoreTextUnskew: Boolean = false,
        ignoreDewarpMesh: Boolean = false,
    ): WarpedContextBitmap? = withContext(Dispatchers.Default) {
        val srcFile = projectRepository.resolveReadableFile(projectId, page.sourceFile) ?: return@withContext null
        val decodePadRatio = (padFraction + 0.02f).coerceAtLeast(0.16f)
        val mesh = if (!ignoreDewarpMesh) page.crop.dewarpMesh?.takeIf { it.isValid() } else null
        if (mesh != null) {
            val (roiBmp, adjustedMesh) = BitmapDecodeUtils.decodeRegionForMesh(
                file = srcFile,
                mesh = mesh,
                targetMaxDim = maxInnerDim,
                padRatio = decodePadRatio,
            ) ?: return@withContext null
            return@withContext try {
                warpEngine.warpDocumentWithMeshContext(
                    source = roiBmp,
                    mesh = adjustedMesh,
                    padFraction = padFraction,
                    maxInnerDim = maxInnerDim,
                )
            } finally {
                if (!roiBmp.isRecycled) roiBmp.recycle()
            }
        }

        val activeQuad = page.crop.resolvedActiveQuad()
        val (src, remappedQuad) = BitmapDecodeUtils.decodeRegionForQuad(
            file = srcFile,
            quad = activeQuad,
            targetMaxDim = maxInnerDim,
            padRatio = decodePadRatio,
        ) ?: return@withContext null
        try {
            val unskewToUse = if (
                !ignoreTextUnskew &&
                !page.crop.manualEdited &&
                page.crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID &&
                page.crop.textUnskew.reliable &&
                page.crop.textUnskew.homography3x3.size == 9
            ) {
                page.crop.textUnskew
            } else {
                null
            }
            warpEngine.warpDocumentWithContext(
                source = src,
                quad = remappedQuad,
                rotationDegrees = page.rotationDegrees,
                padFraction = padFraction,
                maxInnerDim = maxInnerDim,
                intrinsics = page.cameraIntrinsics,
                textUnskew = unskewToUse,
            )
        } finally {
            if (!src.isRecycled) src.recycle()
        }
    }

    private fun hasAnyNonZeroAlpha(maskBitmap: Bitmap): Boolean {
        val w = maskBitmap.width
        val h = maskBitmap.height
        if (w <= 0 || h <= 0) return false
        return if (maskBitmap.config == Bitmap.Config.ALPHA_8) {
            val buf = java.nio.ByteBuffer.allocate(w * h)
            maskBitmap.copyPixelsToBuffer(buf)
            val arr = buf.array()
            arr.any { (it.toInt() and 0xFF) >= 128 }
        } else {
            val px = IntArray(w * h)
            maskBitmap.getPixels(px, 0, w, 0, 0, w, h)
            px.any { ((it ushr 24) and 0xFF) >= 128 }
        }
    }

    /**
     * Applies the page's enabled removal masks to [warped] in order - Fingers, then Content
     * (Isolate Content) - each with its own method. Returns [warped] itself when no mask applies;
     * otherwise a new bitmap (intermediates are recycled, [warped] never is).
     */
    private suspend fun applyRemovalMasks(projectId: String, page: PageEntry, warped: Bitmap): Bitmap {
        var current = warped
        for (layer in MaskLayer.entries) {
            val m = page.mask(layer)
            val rel = m.maskFile ?: continue
            if (!m.enabled) continue
            currentCoroutineContext().ensureActive()
            val maskFile = projectRepository.resolveReadableFile(projectId, rel)
            val maskBmp = maskFile?.let { BitmapDecodeUtils.loadAlphaMaskPng(it) } ?: continue
            try {
                val next = fingerEngine.inpaintFingers(current, maskBmp, m.method)
                if (current !== warped && current !== next && !current.isRecycled) current.recycle()
                current = next
            } finally {
                if (!maskBmp.isRecycled) maskBmp.recycle()
            }
        }
        return current
    }

    suspend fun buildSnapTargetField(projectId: String, page: PageEntry): SnapTargetField =
        withContext(Dispatchers.Default) {
            val srcFile = projectRepository.resolveReadableFile(projectId, page.sourceFile)
                ?: return@withContext SnapTargetField.EMPTY
            val bmp = BitmapDecodeUtils.decodeSubsampled(srcFile, maxDim = 720)
                ?: return@withContext SnapTargetField.EMPTY
            try {
                SnapTargetField.buildFromBitmap(bmp, page.crop.candidates)
            } finally {
                bmp.recycle()
            }
        }

    suspend fun loadFingerMask(projectId: String, page: PageEntry, layer: MaskLayer = MaskLayer.FINGERS): Bitmap? =
        withContext(Dispatchers.IO) {
            val rel = page.mask(layer).maskFile ?: return@withContext null
            val f = projectRepository.resolveReadableFile(projectId, rel) ?: return@withContext null
            BitmapDecodeUtils.loadAlphaMaskPng(f)
        }
}
