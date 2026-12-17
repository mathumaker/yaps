package io.github.mathumaker.yaps.ui.editor

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.cv.SnapTargetField
import io.github.mathumaker.yaps.core.model.DewarpEngineMode
import io.github.mathumaker.yaps.core.model.DewarpMeshData
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.EditTab
import io.github.mathumaker.yaps.core.model.ExportCodec
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportRecord
import io.github.mathumaker.yaps.core.model.ExportSettings
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.MaskLayer
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.PageSizeMode
import io.github.mathumaker.yaps.core.model.PageWorkStatus
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.core.model.mask
import io.github.mathumaker.yaps.core.pdf.ExportProgress
import io.github.mathumaker.yaps.core.pdf.PdfSizeEstimate
import io.github.mathumaker.yaps.core.pipeline.BatchProgressSummary
import java.io.File

data class ExportOverwritePrompt(
    val requestedFileName: String,
    val suggestedUniqueName: String,
)

data class EditorUiState(
    val projectId: String = "",
    val projectName: String = "",
    val manifest: ProjectManifest? = null,
    val activePages: List<PageEntry> = emptyList(),
    val activeTab: EditTab = EditTab.CROP,
    val currentPageIndex: Int = 0,
    val pageStatuses: Map<String, PageWorkStatus> = emptyMap(),
    val batchSummary: BatchProgressSummary = BatchProgressSummary(),
    val resolvedSourceFiles: Map<String, File> = emptyMap(),
    val resolvedProcessedFiles: Map<String, File> = emptyMap(),
    val resolvedThumbFiles: Map<String, File> = emptyMap(),
    val showAllCandidateBoxes: Boolean = true,
    val showPerspectiveGrid: Boolean = true,
    val cropCornerAutoZoom: Boolean = true,
    val edgeSnapHapticsEnabled: Boolean = true,
    val snapFields: Map<String, SnapTargetField> = emptyMap(),
    val fingerReviewBatchMode: Boolean = false,
    val fingerEditActive: Boolean = false,
    val fingerEditTargetPageId: String? = null,
    /** Which removal mask the Refine mask workspace edits: Finger Remove or Isolate Content. */
    val fingerEditLayer: MaskLayer = MaskLayer.FINGERS,
    val selectedFingerMethod: FingerRemovalMethod = FingerRemovalMethod.FAST_PAPER_FILL,
    val arrangeColumns: Int = 3,
    val selectedArrangeIds: List<String> = emptyList(),
    val exportSettings: ExportSettings = ExportSettings.forProfile(ExportProfile.MEDIUM),
    val exportFilename: String = "",
    val sizeEstimate: PdfSizeEstimate? = null,
    val exportProgress: ExportProgress? = null,
    val lastExportedRecord: ExportRecord? = null,
    val hasResumableCheckpoint: Boolean = false,
    val pendingExportOverwritePrompt: ExportOverwritePrompt? = null,
    val snackbarMessage: String? = null,
) {
    val currentPage: PageEntry?
        get() = activePages.getOrNull(currentPageIndex.coerceIn(0, (activePages.size - 1).coerceAtLeast(0)))

    fun manuallyEditedMaskCount(layer: MaskLayer = fingerEditLayer): Int =
        activePages.count { it.mask(layer).maskManuallyEdited && it.mask(layer).maskFile != null }
}

interface CropTabCallbacks {
    fun onPageSelected(index: Int)
    fun onSelectCandidate(pageId: String, candidateId: String)
    fun onCommitManualQuad(pageId: String, quad: NormalizedQuad)
    fun onToggleShowAllBoxes()
    fun onRotatePage(pageId: String)
    fun onResetFullFrame(pageId: String)
    fun onSoftDeletePage(pageId: String)
    fun onTriggerTextUnskew(pageId: String)
    fun onTriggerTextUnskewAll()
    fun onTriggerDewarp(pageId: String, engineMode: DewarpEngineMode)
    fun onTriggerDewarpAll(engineMode: DewarpEngineMode)
    fun onCommitDewarpMesh(pageId: String, mesh: DewarpMeshData?)
    fun onClearDewarpMesh(pageId: String)
    fun onRequestSnapField(pageId: String)
}

interface RefineTabCallbacks {
    fun onPageSelected(index: Int)
    fun onStartSingleFingerEdit(pageId: String, layer: MaskLayer = MaskLayer.FINGERS)
    fun onStartBatchFingerReview(preserveManualMasks: Boolean = true, layer: MaskLayer = MaskLayer.FINGERS)
    fun onSwitchSingleEditToBatchMode(editedPageId: String, draftMaskBitmap: Bitmap?)
    fun onCancelFingerEdit()
    fun onSelectFingerMethod(method: FingerRemovalMethod)
    fun onSaveMaskAndInpaint(pageId: String, maskBitmap: Bitmap, method: FingerRemovalMethod)
    fun onSaveBatchMaskDraft(pageId: String, maskBitmap: Bitmap)
    fun onApplyBatchFingerRemoval()
    fun onSoftDeletePage(pageId: String)
    suspend fun loadRefinePreviewBitmap(page: PageEntry, applyInpainting: Boolean): Bitmap?
    suspend fun loadMaskForPage(page: PageEntry): Bitmap?
}

interface FiltersTabCallbacks {
    fun onPageSelected(index: Int)
    fun onSelectFilter(pageId: String, filterId: DocumentFilterId)
    fun onToggleDeshadow(pageId: String)
    fun onUpdateFilterAdjustments(pageId: String, intensity: Float, contrast: Float, brightness: Float)
    fun onApplyFilterToAll(filterConfig: FilterConfig)
    fun onApplyDeshadowToAll(enabled: Boolean)
    fun onSoftDeletePage(pageId: String)
    suspend fun loadPreFilterBitmapForFilters(page: PageEntry): Bitmap?
    suspend fun renderLiveFilterBitmap(basePreFilterBitmap: Bitmap, config: FilterConfig): Bitmap
    fun peekCachedFilteredPreview(page: PageEntry, overrideFilter: FilterConfig? = null): Bitmap?
    suspend fun loadFilteredPreviewForFilters(page: PageEntry, overrideFilter: FilterConfig? = null): Bitmap?
}

interface ArrangeTabCallbacks {
    fun onSetColumns(cols: Int)

    /** More (+) or fewer (-) pages per row, e.g. Ctrl + mouse wheel on the PC. */
    fun onStepColumns(delta: Int)
    fun onToggleSelection(pageId: String)
    fun onSetSelection(pageIds: List<String>)
    fun onClearSelection()
    fun onReorderPages(orderedPageIds: List<String>)
    fun onSoftDeleteSelected()
    fun onOpenPageInFilters(pageId: String)
}

interface ExportTabCallbacks {
    fun onSelectProfile(profile: ExportProfile)
    fun onUpdateDpi(dpi: Int)
    fun onUpdateQuality(quality: Int)
    fun onSelectCodec(codec: ExportCodec)
    fun onSelectPageSizeMode(mode: PageSizeMode)
    fun onUpdateFilename(name: String)
    fun onStartExport()
    fun onConfirmExportOverwrite()
    fun onConfirmExportUniqueName()
    fun onDismissExportOverwritePrompt()
    fun onCancelExport()
    fun onOpenExportedPdf(fileName: String)
    fun onShareExportedPdf(fileName: String)
}
