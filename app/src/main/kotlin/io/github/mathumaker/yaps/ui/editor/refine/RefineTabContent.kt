package io.github.mathumaker.yaps.ui.editor.refine

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint as AndroidPaint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.outlined.FilterCenterFocus
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material.icons.rounded.AutoFixNormal
import androidx.compose.material.icons.rounded.Brush
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import io.github.mathumaker.yaps.core.designsystem.components.PerPageStatusChip
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.MaskLayer
import io.github.mathumaker.yaps.core.model.mask
import io.github.mathumaker.yaps.core.model.AsyncStageStatus
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.PageWorkStage
import io.github.mathumaker.yaps.core.model.PageWorkStatus
import io.github.mathumaker.yaps.core.model.clockEmojiBadge
import io.github.mathumaker.yaps.ui.editor.EditorUiState
import io.github.mathumaker.yaps.ui.editor.RefineTabCallbacks
import io.github.mathumaker.yaps.ui.editor.ZoomInspectState
import io.github.mathumaker.yaps.ui.editor.SyncPagerWithPageIndex
import io.github.mathumaker.yaps.ui.editor.ZoomableImageOverlay
import io.github.mathumaker.yaps.ui.editor.mouseWheelZoom
import io.github.mathumaker.yaps.ui.editor.pinchToOpenZoom
import io.github.mathumaker.yaps.ui.editor.wheelToOpenZoom
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.absoluteValue
import kotlin.math.max
import kotlin.math.roundToInt

private const val MAX_UNDO_SNAPSHOTS = 25
private const val CORAL_FILL_ARGB = 0x61F43F5E
private const val CORAL_STROKE_ARGB = 0xFFF43F5E.toInt()

private enum class BatchPaintTool {
    NONE,
    BRUSH,
    ERASER,
}

/**
 * Mutable in-memory ALPHA_8 finger mask editor with undo/redo byte-snapshot stack
 * and fast ARGB coral-red fill + stroke overlay builder.
 */
private class PageMaskController private constructor(
    val width: Int,
    val height: Int,
    private val alphaMask: Bitmap,
) {
    val overlayBitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private val alphaBytes = ByteArray(width * height)
    private val overlayPixels = IntArray(width * height)
    private val maskCanvas = AndroidCanvas(alphaMask)
    private val undoStack = ArrayDeque<ByteArray>()
    private val redoStack = ArrayDeque<ByteArray>()

    var revision by mutableIntStateOf(0)
        private set

    var hasAnyMaskPixels by mutableStateOf(false)
        private set

    var canUndo by mutableStateOf(false)
        private set

    var canRedo by mutableStateOf(false)
        private set

    var isDirty by mutableStateOf(false)
        private set

    /**
     * Set once this controller is replaced or the editor leaves mask mode. A pointer gesture that
     * captured this controller at touch-down may still call into it for the rest of the stroke
     * (Wave 10 crash: `copyPixelsToBuffer` on a freed bitmap), so every entry point is a no-op
     * once released and the bitmaps are left to the GC instead of being recycled eagerly.
     */
    var isReleased: Boolean = false
        private set

    private val addPaint = AndroidPaint().apply {
        color = AndroidColor.argb(255, 255, 255, 255)
        style = AndroidPaint.Style.STROKE
        strokeCap = AndroidPaint.Cap.ROUND
        strokeJoin = AndroidPaint.Join.ROUND
        isAntiAlias = false
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    }

    private val addFillPaint = AndroidPaint().apply {
        color = AndroidColor.argb(255, 255, 255, 255)
        style = AndroidPaint.Style.FILL
        isAntiAlias = false
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    }

    private val erasePaint = AndroidPaint().apply {
        style = AndroidPaint.Style.STROKE
        strokeCap = AndroidPaint.Cap.ROUND
        strokeJoin = AndroidPaint.Join.ROUND
        isAntiAlias = false
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }

    private val eraseFillPaint = AndroidPaint().apply {
        style = AndroidPaint.Style.FILL
        isAntiAlias = false
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }

    init {
        rebuildCoralOverlay()
    }

    fun pushUndoSnapshot() {
        if (isReleased) return
        val snap = snapshotAlphaBytes()
        if (undoStack.size >= MAX_UNDO_SNAPSHOTS) {
            undoStack.removeFirst()
        }
        undoStack.addLast(snap)
        redoStack.clear()
        updateHistoryFlags()
    }

    fun paintSegment(
        x0Norm: Float,
        y0Norm: Float,
        x1Norm: Float,
        y1Norm: Float,
        radiusMaskPx: Float,
        erase: Boolean,
    ) {
        if (isReleased) return
        val r = radiusMaskPx.coerceAtLeast(1.5f)
        val sx = x0Norm.coerceIn(0f, 1f) * (width - 1)
        val sy = y0Norm.coerceIn(0f, 1f) * (height - 1)
        val ex = x1Norm.coerceIn(0f, 1f) * (width - 1)
        val ey = y1Norm.coerceIn(0f, 1f) * (height - 1)

        if (erase) {
            erasePaint.strokeWidth = r * 2f
            maskCanvas.drawLine(sx, sy, ex, ey, erasePaint)
            maskCanvas.drawCircle(ex, ey, r, eraseFillPaint)
        } else {
            addPaint.strokeWidth = r * 2f
            maskCanvas.drawLine(sx, sy, ex, ey, addPaint)
            maskCanvas.drawCircle(ex, ey, r, addFillPaint)
        }
        rebuildCoralOverlay()
        isDirty = true
    }

    fun undo(): Boolean {
        if (isReleased || undoStack.isEmpty()) return false
        redoStack.addLast(snapshotAlphaBytes())
        val prev = undoStack.removeLast()
        restoreAlphaBytes(prev)
        updateHistoryFlags()
        isDirty = true
        return true
    }

    fun redo(): Boolean {
        if (isReleased || redoStack.isEmpty()) return false
        undoStack.addLast(snapshotAlphaBytes())
        val next = redoStack.removeLast()
        restoreAlphaBytes(next)
        updateHistoryFlags()
        isDirty = true
        return true
    }

    fun copyAlphaMaskForSave(): Bitmap {
        val copy = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
        if (isReleased) return copy
        val bytes = snapshotAlphaBytes()
        copy.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        return copy
    }

    /**
     * Marks the controller dead. Deliberately does NOT call [Bitmap.recycle]: an in-flight stroke or
     * a frame still drawing [overlayBitmap] may hold this instance, and the masks are tiny
     * (<= 512 px), so the GC reclaims them once every reference is gone.
     */
    fun recycle() {
        isReleased = true
        undoStack.clear()
        redoStack.clear()
    }

    private fun snapshotAlphaBytes(): ByteArray {
        val out = ByteArray(width * height)
        alphaMask.copyPixelsToBuffer(ByteBuffer.wrap(out))
        return out
    }

    private fun restoreAlphaBytes(bytes: ByteArray) {
        if (bytes.size != width * height) return
        alphaMask.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        rebuildCoralOverlay()
    }

    private fun updateHistoryFlags() {
        canUndo = undoStack.isNotEmpty()
        canRedo = redoStack.isNotEmpty()
    }

    private fun rebuildCoralOverlay() {
        alphaMask.copyPixelsToBuffer(ByteBuffer.wrap(alphaBytes))
        var anyMask = false
        val w = width
        val h = height

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val idx = rowOff + x
                val a = alphaBytes[idx].toInt() and 0xFF
                if (a >= 128) {
                    anyMask = true
                    val isEdge = x <= 1 || y <= 1 || x >= w - 2 || y >= h - 2 ||
                        (alphaBytes[idx - 1].toInt() and 0xFF) < 128 ||
                        (alphaBytes[idx + 1].toInt() and 0xFF) < 128 ||
                        (alphaBytes[idx - w].toInt() and 0xFF) < 128 ||
                        (alphaBytes[idx + w].toInt() and 0xFF) < 128 ||
                        (alphaBytes[idx - 2].toInt() and 0xFF) < 128 ||
                        (alphaBytes[idx + 2].toInt() and 0xFF) < 128 ||
                        (alphaBytes[idx - 2 * w].toInt() and 0xFF) < 128 ||
                        (alphaBytes[idx + 2 * w].toInt() and 0xFF) < 128
                    overlayPixels[idx] = if (isEdge) CORAL_STROKE_ARGB else CORAL_FILL_ARGB
                } else {
                    overlayPixels[idx] = 0
                }
            }
        }
        overlayBitmap.setPixels(overlayPixels, 0, w, 0, 0, w, h)
        hasAnyMaskPixels = anyMask
        revision++
    }

    companion object {
        fun fromLoadedMask(loaded: Bitmap): PageMaskController {
            val w = loaded.width.coerceAtLeast(32)
            val h = loaded.height.coerceAtLeast(32)
            val mutableAlpha = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
            if (loaded.config == Bitmap.Config.ALPHA_8) {
                val buf = ByteArray(w * h)
                loaded.copyPixelsToBuffer(ByteBuffer.wrap(buf))
                mutableAlpha.copyPixelsFromBuffer(ByteBuffer.wrap(buf))
            } else {
                val px = IntArray(w * h)
                loaded.getPixels(px, 0, w, 0, 0, w, h)
                val buf = ByteArray(w * h)
                for (i in px.indices) {
                    buf[i] = ((px[i] ushr 24) and 0xFF).toByte()
                }
                mutableAlpha.copyPixelsFromBuffer(ByteBuffer.wrap(buf))
            }
            return PageMaskController(w, h, mutableAlpha)
        }

        fun createEmpty(refWidth: Int, refHeight: Int, maxDim: Int = 512): PageMaskController {
            val safeW = refWidth.coerceAtLeast(1)
            val safeH = refHeight.coerceAtLeast(1)
            val longest = max(safeW, safeH)
            val scale = if (longest > maxDim) maxDim.toFloat() / longest else 1f
            val w = max(32, (safeW * scale).roundToInt())
            val h = max(32, (safeH * scale).roundToInt())
            val empty = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
            return PageMaskController(w, h, empty)
        }
    }
}

@Composable
fun RefineTabContent(
    state: EditorUiState,
    callbacks: RefineTabCallbacks,
    onLongPressPage: (String) -> Unit = {},
) {
    val pages = state.activePages
    if (pages.isEmpty()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(YapsColors.StudioCanvas),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "No pages to refine",
                style = MaterialTheme.typography.bodyMedium,
                color = YapsColors.StudioMuted,
            )
        }
        return
    }

    val initialPage = state.currentPageIndex.coerceIn(0, pages.lastIndex)
    val pagerState = rememberPagerState(initialPage = initialPage) { pages.size }

    var isPaintingMask by remember { mutableStateOf(false) }
    var isMaskZoomed by remember { mutableStateOf(false) }
    var isEraserSingle by remember { mutableStateOf(false) }
    var batchPaintTool by remember { mutableStateOf(BatchPaintTool.BRUSH) }
    var brushSizePx by remember { mutableFloatStateOf(22f) }
    var isAdjustingBrushSlider by remember { mutableStateOf(false) }
    var showSliderBrushPreview by remember { mutableStateOf(false) }
    var batchConfirmLayer by remember { mutableStateOf<MaskLayer?>(null) }
    val maskLayer = state.fingerEditLayer
    var showSwitchToBatchDialog by remember { mutableStateOf(false) }
    var pendingSwitchDirection by remember { mutableIntStateOf(0) }
    var zoomInspectBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val refineZoomState = remember { ZoomInspectState() }
    var comingSoonNotice by remember { mutableStateOf<String?>(null) }
    val coroutineScope = rememberCoroutineScope()
    val density = LocalDensity.current

    val maskControllers = remember { mutableStateMapOf<String, PageMaskController>() }
    val loadedMaskVersions = remember { mutableMapOf<String, Int>() }
    val pendingDraftSaves = remember { mutableMapOf<String, Int>() }

    DisposableEffect(Unit) {
        onDispose {
            maskControllers.values.forEach { it.recycle() }
            maskControllers.clear()
        }
    }

    // Clean up cached edit masks when leaving both single and batch finger edit modes
    LaunchedEffect(state.fingerEditActive, state.fingerReviewBatchMode) {
        if (!state.fingerEditActive && !state.fingerReviewBatchMode) {
            isPaintingMask = false
            isMaskZoomed = false
            showSwitchToBatchDialog = false
            pendingSwitchDirection = 0
            batchPaintTool = BatchPaintTool.BRUSH
            isEraserSingle = false
            maskControllers.values.forEach { it.recycle() }
            maskControllers.clear()
            loadedMaskVersions.clear()
            pendingDraftSaves.clear()
        } else if (state.fingerReviewBatchMode) {
            showSwitchToBatchDialog = false
            zoomInspectBitmap = null
        } else {
            zoomInspectBitmap = null
        }
    }

    // Reset to Brush only when Multi-Page edit is ENTERED. (Keyed on the batch flag alone: the
    // single->multi switch flips fingerEditActive in a later state emission, which used to re-run
    // the effect above and silently undo a Brush -> none (scroll mode) toggle.)
    LaunchedEffect(state.fingerReviewBatchMode) {
        if (state.fingerReviewBatchMode) batchPaintTool = BatchPaintTool.BRUSH
    }

    // Transient auto-dismiss for future tool notices
    LaunchedEffect(comingSoonNotice) {
        if (comingSoonNotice != null) {
            delay(1300L)
            comingSoonNotice = null
        }
    }

    // Keep brush-size circle preview visible throughout slider drag & fade out cleanly after release
    LaunchedEffect(brushSizePx, isAdjustingBrushSlider, showSliderBrushPreview) {
        if (showSliderBrushPreview && !isAdjustingBrushSlider) {
            delay(450L)
            showSliderBrushPreview = false
        }
    }

    // Pager <-> editor page index (tab switches, PC arrow keys, swipes).
    SyncPagerWithPageIndex(pagerState, state.currentPageIndex, pages.size, animate = true) { settled ->
        callbacks.onPageSelected(settled)
    }

    val activeIndex = pagerState.currentPage.coerceIn(0, pages.lastIndex)
    val activePage = pages[activeIndex]
    val isSingleFingerEditMode = state.fingerEditActive && !state.fingerReviewBatchMode
    val singleTargetPageId = if (isSingleFingerEditMode) {
        state.fingerEditTargetPageId ?: activePage.pageId
    } else {
        null
    }
    val activeController = maskControllers[singleTargetPageId ?: activePage.pageId]

    val detectedPagesCount = pages.count { p ->
        val ctrl = maskControllers[p.pageId]
        p.mask(maskLayer).autoDetectedRegions > 0 || (ctrl?.hasAnyMaskPixels == true)
    }

    val showMaskOverlay = state.fingerEditActive || state.fingerReviewBatchMode
    val canPaintOnActivePage = when {
        state.fingerReviewBatchMode -> batchPaintTool != BatchPaintTool.NONE
        isSingleFingerEditMode -> activePage.pageId == singleTargetPageId
        else -> false
    }
    val activeIsEraser = when {
        state.fingerReviewBatchMode -> batchPaintTool == BatchPaintTool.ERASER
        else -> isEraserSingle
    }

    val latestSingleEditMode by rememberUpdatedState(isSingleFingerEditMode)
    val latestPageCount by rememberUpdatedState(pages.size)
    val latestIsPainting by rememberUpdatedState(isPaintingMask)
    val latestIsMaskZoomed by rememberUpdatedState(isMaskZoomed)
    val latestShowSwitchDialog by rememberUpdatedState(showSwitchToBatchDialog)
    val swipePromptSlopPx = with(density) { 24.dp.toPx() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(YapsColors.StudioCanvas),
    ) {
        // Top contextual batch review banner
        AnimatedVisibility(visible = state.fingerReviewBatchMode) {
            BatchFingerReviewBanner(
                layer = maskLayer,
                detectedCount = detectedPagesCount,
                totalCount = pages.size,
                onCancel = callbacks::onCancelFingerEdit,
                onApplyAll = callbacks::onApplyBatchFingerRemoval,
            )
        }

        // Main center stage + floating overlays
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(Unit) {
                    // In single-page finger edit mode, HorizontalPager is locked to the target page.
                    // If the user tries to swipe horizontally outside the mask-paint area to edit
                    // another page, prompt them to switch into Multi-Page Edit mode instead of
                    // silently dropping edits on other pages!
                    awaitEachGesture {
                        val down = awaitFirstDown(
                            requireUnconsumed = false,
                            pass = PointerEventPass.Final,
                        )
                        if (!latestSingleEditMode || latestPageCount <= 1 || latestShowSwitchDialog) {
                            return@awaitEachGesture
                        }
                        if (down.isConsumed || latestIsPainting || latestIsMaskZoomed) {
                            return@awaitEachGesture
                        }
                        val startPos = down.position
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                            if (event.changes.count { it.pressed } >= 2 ||
                                latestIsPainting ||
                                latestIsMaskZoomed
                            ) {
                                return@awaitEachGesture
                            }
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: return@awaitEachGesture
                            if (!change.pressed) return@awaitEachGesture
                            if (change.isConsumed) return@awaitEachGesture
                            val dx = change.position.x - startPos.x
                            val dy = change.position.y - startPos.y
                            if (abs(dx) > swipePromptSlopPx && abs(dx) > abs(dy) * 1.35f) {
                                pendingSwitchDirection = if (dx < 0f) 1 else -1
                                showSwitchToBatchDialog = true
                                return@awaitEachGesture
                            }
                        }
                    }
                },
        ) {
            // Keep pager swipeable in browsing & batch review modes, while strictly locking to the
            // edited page during single-page mask editing (attempting to switch prompts Multi-Edit!).
            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = 10.dp)
                    .testTag("refine_pager"),
                contentPadding = PaddingValues(horizontal = 42.dp),
                pageSpacing = 12.dp,
                userScrollEnabled = !isPaintingMask && !isMaskZoomed && !isSingleFingerEditMode,
                beyondViewportPageCount = 1,
                key = { idx -> pages.getOrNull(idx)?.pageId ?: idx },
            ) { pageIdx ->
                val page = pages.getOrNull(pageIdx) ?: return@HorizontalPager
                val isActiveCard = pageIdx == pagerState.currentPage
                val cardShowMaskOverlay = when {
                    state.fingerReviewBatchMode -> true
                    isSingleFingerEditMode -> page.pageId == singleTargetPageId
                    else -> false
                }
                val pageOffset = ((pagerState.currentPage - pageIdx) + pagerState.currentPageOffsetFraction)
                    .absoluteValue
                    .coerceIn(0f, 1f)
                val pageStatus = state.pageStatuses[page.pageId]

                // When viewing in Refine (!cardShowMaskOverlay), display the finger-INPAINTED result immediately!
                // When editing this card's mask (cardShowMaskOverlay), display the un-inpainted warped page underneath.
                val previewBitmap by produceState<Bitmap?>(
                    initialValue = null,
                    key1 = page.pageId,
                    key2 = page.computePipelineHash(),
                    key3 = Triple(
                        listOf(page.refine.inpaintStatus, page.content.inpaintStatus),
                        listOf(page.refine.enabled, page.content.enabled),
                        cardShowMaskOverlay,
                    ),
                ) {
                    value = callbacks.loadRefinePreviewBitmap(
                        page = page,
                        applyInpainting = !cardShowMaskOverlay,
                    )
                }

                // Load or initialize editable ALPHA_8 finger mask ONLY for cards actively showing mask overlay
                LaunchedEffect(
                    cardShowMaskOverlay,
                    page.pageId,
                    maskLayer,
                    page.mask(maskLayer).maskFile,
                    page.mask(maskLayer).maskVersion,
                    previewBitmap?.width,
                    previewBitmap?.height,
                ) {
                    if (!cardShowMaskOverlay) return@LaunchedEffect
                    val prevVersion = loadedMaskVersions[page.pageId]
                    val existing = maskControllers[page.pageId]

                    // Skip re-reading disk for our own draft save increment so undo stack stays intact
                    val pendingSelf = pendingDraftSaves[page.pageId] ?: 0
                    if (existing != null && pendingSelf > 0 && prevVersion != page.mask(maskLayer).maskVersion) {
                        pendingDraftSaves[page.pageId] = pendingSelf - 1
                        loadedMaskVersions[page.pageId] = page.mask(maskLayer).maskVersion
                        return@LaunchedEffect
                    }

                    if (existing == null || prevVersion != page.mask(maskLayer).maskVersion) {
                        val diskMask = callbacks.loadMaskForPage(page)
                        val nextCtrl = if (diskMask != null) {
                            try {
                                PageMaskController.fromLoadedMask(diskMask)
                            } finally {
                                if (!diskMask.isRecycled) diskMask.recycle()
                            }
                        } else if (previewBitmap != null) {
                            PageMaskController.createEmpty(
                                refWidth = previewBitmap!!.width,
                                refHeight = previewBitmap!!.height,
                                maxDim = 512,
                            )
                        } else {
                            null
                        }

                        if (nextCtrl != null) {
                            maskControllers.put(page.pageId, nextCtrl)?.recycle()
                            loadedMaskVersions[page.pageId] = page.mask(maskLayer).maskVersion
                        }
                    }
                }

                val cardScale = lerp(1f, 0.90f, pageOffset)
                val cardAlpha = if (pageStatus?.inProgress == true) {
                    lerp(1f, 0.84f, pageOffset)
                } else {
                    lerp(1f, 0.40f, pageOffset)
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = cardScale
                            scaleY = cardScale
                            alpha = cardAlpha
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    RefinePageCard(
                        page = page,
                        maskLayer = maskLayer,
                        pageNumber = pageIdx + 1,
                        isActiveCard = isActiveCard,
                        previewBitmap = previewBitmap,
                        maskController = if (cardShowMaskOverlay) maskControllers[page.pageId] else null,
                        showMaskOverlay = cardShowMaskOverlay,
                        paintEnabled = isActiveCard && cardShowMaskOverlay && canPaintOnActivePage,
                        isEraser = activeIsEraser,
                        brushSizePx = brushSizePx,
                        showCenteredBrushPreview = isActiveCard && showSliderBrushPreview && cardShowMaskOverlay,
                        pageStatus = pageStatus,
                        inBatchReviewMode = state.fingerReviewBatchMode,
                        onPaintingStateChanged = { painting ->
                            if (isActiveCard) isPaintingMask = painting
                        },
                        onMaskZoomChanged = { zoomed ->
                            if (isActiveCard) isMaskZoomed = zoomed
                        },
                        onTapToInspectZoom = {
                            if (isSingleFingerEditMode && !cardShowMaskOverlay && pages.size > 1) {
                                pendingSwitchDirection = if (pageIdx > activeIndex) 1 else -1
                                showSwitchToBatchDialog = true
                            } else if (isActiveCard && !showMaskOverlay && previewBitmap != null && !previewBitmap!!.isRecycled) {
                                refineZoomState.reset()
                                zoomInspectBitmap = previewBitmap
                            }
                        },
                        onLongPressPage = {
                            if (isActiveCard && !showMaskOverlay) {
                                onLongPressPage(page.pageId)
                            }
                        },
                        onStrokeFinished = { controller ->
                            if (state.fingerReviewBatchMode) {
                                pendingDraftSaves[page.pageId] = (pendingDraftSaves[page.pageId] ?: 0) + 1
                                val draftCopy = controller.copyAlphaMaskForSave()
                                try {
                                    callbacks.onSaveBatchMaskDraft(page.pageId, draftCopy)
                                } finally {
                                    if (!draftCopy.isRecycled) draftCopy.recycle()
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .pinchToOpenZoom(
                                enabled = isActiveCard && !cardShowMaskOverlay && !showMaskOverlay,
                                state = refineZoomState,
                                onPinchStart = {
                                    val bmp = previewBitmap
                                    if (bmp != null && !bmp.isRecycled) zoomInspectBitmap = bmp
                                },
                                onPinchEndedUnzoomed = { zoomInspectBitmap = null },
                            )
                            .wheelToOpenZoom(
                                enabled = isActiveCard && !cardShowMaskOverlay && !showMaskOverlay,
                                state = refineZoomState,
                            ) {
                                val bmp = previewBitmap
                                if (bmp != null && !bmp.isRecycled) {
                                    zoomInspectBitmap = bmp
                                    true
                                } else {
                                    false
                                }
                            },
                    )
                }
            }

            // Coming soon notice for future Refine tools (De-glare / Creases), plus the persistent
            // Wave 10 "scroll mode" hint while no paint tool is selected in Multi-Page edit.
            val scrollModeActive = state.fingerReviewBatchMode && batchPaintTool == BatchPaintTool.NONE
            androidx.compose.animation.AnimatedVisibility(
                visible = comingSoonNotice != null || scrollModeActive,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = YapsColors.StudioElevated.copy(alpha = 0.94f),
                    border = BorderStroke(1.dp, YapsColors.StudioBorder),
                ) {
                    Text(
                        text = comingSoonNotice ?: "👆 Scroll mode: swipe freely, tap Brush/Eraser to paint",
                        style = MaterialTheme.typography.labelSmall,
                        color = YapsColors.OnStudio,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }

            // Single-page finger edit -> attempted to move to another page -> prompt Multi-Edit mode!
            androidx.compose.animation.AnimatedVisibility(
                visible = showSwitchToBatchDialog && isSingleFingerEditMode,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                val targetId = singleTargetPageId ?: activePage.pageId
                val targetPageNum = pages.indexOfFirst { it.pageId == targetId }
                    .takeIf { it >= 0 }
                    ?.plus(1)
                    ?: (activeIndex + 1)
                val hasCurrentEdits = activeController?.isDirty == true
                SwitchToMultiEditDialog(
                    currentPageNumber = targetPageNum,
                    hasCurrentPageEdits = hasCurrentEdits,
                    onStaySingle = {
                        showSwitchToBatchDialog = false
                        pendingSwitchDirection = 0
                    },
                    onSwitchToMultiEdit = {
                        showSwitchToBatchDialog = false
                        val dir = pendingSwitchDirection
                        pendingSwitchDirection = 0
                        val ctrl = maskControllers[targetId]
                        val draftCopy = if (ctrl != null && ctrl.isDirty) {
                            pendingDraftSaves[targetId] = (pendingDraftSaves[targetId] ?: 0) + 1
                            ctrl.copyAlphaMaskForSave()
                        } else {
                            null
                        }
                        try {
                            callbacks.onSwitchSingleEditToBatchMode(targetId, draftCopy)
                        } finally {
                            if (draftCopy != null && !draftCopy.isRecycled) draftCopy.recycle()
                        }
                        if (dir != 0) {
                            val nextIdx = (activeIndex + dir).coerceIn(0, pages.lastIndex)
                            if (nextIdx != activeIndex) {
                                coroutineScope.launch {
                                    pagerState.animateScrollToPage(nextIdx)
                                }
                            }
                        }
                    },
                )
            }

            // Long-press "Finger Remove" -> Batch Finger Review confirmation dialog
            androidx.compose.animation.AnimatedVisibility(
                visible = batchConfirmLayer != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                val confirmLayer = batchConfirmLayer ?: MaskLayer.FINGERS
                BatchFingerConfirmDialog(
                    layer = confirmLayer,
                    pageCount = pages.size,
                    manualMaskCount = state.manuallyEditedMaskCount(confirmLayer),
                    onCancel = { batchConfirmLayer = null },
                    onConfirmPreserveManual = {
                        batchConfirmLayer = null
                        callbacks.onStartBatchFingerReview(preserveManualMasks = true, layer = confirmLayer)
                    },
                    onConfirmOverwriteAll = {
                        batchConfirmLayer = null
                        callbacks.onStartBatchFingerReview(preserveManualMasks = false, layer = confirmLayer)
                    },
                )
            }
        }

        // Bottom Stacked Dock (Single-Page Sub-Toolbar OR Batch Quick Bar + 3-Column Refine Tool Dock)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(YapsColors.StudioSurface),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(YapsColors.StudioBorder),
            )

            // Single-page mask editing sub-toolbar
            if (state.fingerEditActive && !state.fingerReviewBatchMode) {
                SinglePageMaskSubToolbar(
                    isEraser = isEraserSingle,
                    canUndo = activeController?.canUndo == true,
                    canRedo = activeController?.canRedo == true,
                    brushSizePx = brushSizePx,
                    selectedMethod = state.selectedFingerMethod,
                    onSelectBrush = { isEraserSingle = false },
                    onSelectEraser = { isEraserSingle = true },
                    onUndo = { activeController?.undo() },
                    onRedo = { activeController?.redo() },
                    onCancel = callbacks::onCancelFingerEdit,
                    onConfirm = {
                        val savePageId = singleTargetPageId ?: activePage.pageId
                        val ctrl = maskControllers[savePageId] ?: PageMaskController.createEmpty(512, 512)
                        val maskCopy = ctrl.copyAlphaMaskForSave()
                        if (maskControllers[savePageId] == null) ctrl.recycle()
                        try {
                            callbacks.onSaveMaskAndInpaint(
                                savePageId,
                                maskCopy,
                                state.selectedFingerMethod,
                            )
                        } finally {
                            if (!maskCopy.isRecycled) maskCopy.recycle()
                        }
                    },
                    onBrushSizeChange = { next ->
                        brushSizePx = next
                        isAdjustingBrushSlider = true
                        showSliderBrushPreview = true
                    },
                    onBrushSizeChangeFinished = {
                        isAdjustingBrushSlider = false
                    },
                    onSelectMethod = callbacks::onSelectFingerMethod,
                )
            }

            // Batch Quick Mask Bar — NOW includes full Brush/Eraser Size Slider & Undo/Redo!
            if (state.fingerReviewBatchMode) {
                BatchQuickMaskBar(
                    activeTool = batchPaintTool,
                    canUndo = activeController?.canUndo == true,
                    canRedo = activeController?.canRedo == true,
                    brushSizePx = brushSizePx,
                    selectedMethod = state.selectedFingerMethod,
                    // Wave 10: tapping the selected tool again deselects it (NONE = no paint tool,
                    // one-finger drags swipe/scroll pages; pinch still zooms).
                    onSelectBrush = {
                        batchPaintTool = if (batchPaintTool == BatchPaintTool.BRUSH) BatchPaintTool.NONE else BatchPaintTool.BRUSH
                    },
                    onSelectEraser = {
                        batchPaintTool = if (batchPaintTool == BatchPaintTool.ERASER) BatchPaintTool.NONE else BatchPaintTool.ERASER
                    },
                    onUndo = {
                        if (activeController?.undo() == true) {
                            pendingDraftSaves[activePage.pageId] = (pendingDraftSaves[activePage.pageId] ?: 0) + 1
                            val draftCopy = activeController.copyAlphaMaskForSave()
                            try {
                                callbacks.onSaveBatchMaskDraft(activePage.pageId, draftCopy)
                            } finally {
                                if (!draftCopy.isRecycled) draftCopy.recycle()
                            }
                        }
                    },
                    onRedo = {
                        if (activeController?.redo() == true) {
                            pendingDraftSaves[activePage.pageId] = (pendingDraftSaves[activePage.pageId] ?: 0) + 1
                            val draftCopy = activeController.copyAlphaMaskForSave()
                            try {
                                callbacks.onSaveBatchMaskDraft(activePage.pageId, draftCopy)
                            } finally {
                                if (!draftCopy.isRecycled) draftCopy.recycle()
                            }
                        }
                    },
                    onBrushSizeChange = { next ->
                        brushSizePx = next
                        isAdjustingBrushSlider = true
                        showSliderBrushPreview = true
                    },
                    onBrushSizeChangeFinished = {
                        isAdjustingBrushSlider = false
                    },
                    onCycleMethod = {
                        val entries = FingerRemovalMethod.entries
                        val nextIdx = (entries.indexOf(state.selectedFingerMethod) + 1) % entries.size
                        callbacks.onSelectFingerMethod(entries[nextIdx])
                    },
                )
            }

            // 3-Column Refine Tool Dock (Finger Remove / De-glare / Creases)
            val maskWorkspaceOpen = state.fingerEditActive || state.fingerReviewBatchMode
            RefineBottomToolDock(
                fingerRemoveActive = maskWorkspaceOpen && maskLayer == MaskLayer.FINGERS,
                onFingerRemoveTap = {
                    if (!maskWorkspaceOpen) callbacks.onStartSingleFingerEdit(activePage.pageId, MaskLayer.FINGERS)
                },
                onFingerRemoveLongPress = {
                    if (!maskWorkspaceOpen) batchConfirmLayer = MaskLayer.FINGERS
                },
                isolateActive = maskWorkspaceOpen && maskLayer == MaskLayer.CONTENT,
                onIsolateTap = {
                    if (!maskWorkspaceOpen) callbacks.onStartSingleFingerEdit(activePage.pageId, MaskLayer.CONTENT)
                },
                onIsolateLongPress = {
                    if (!maskWorkspaceOpen) batchConfirmLayer = MaskLayer.CONTENT
                },
                onDeglareTap = {
                    comingSoonNotice = "De-glare refinement coming soon"
                },
                onCreasesTap = {
                    comingSoonNotice = "Crease flattening coming soon"
                },
            )
        }
    }

    // Tap-to-zoom full-screen inspection overlay when browsing Refine pages
    val inspectBmp = zoomInspectBitmap
    if (inspectBmp != null && !inspectBmp.isRecycled && !showMaskOverlay) {
        ZoomableImageOverlay(
            bitmap = inspectBmp,
            imageFile = null,
            cacheKey = "refine_zoom_${activePage.pageId}_${activePage.computePipelineHash()}",
            contentDescription = "Zoomed page ${activeIndex + 1}",
            onDismiss = { zoomInspectBitmap = null },
            zoomState = refineZoomState,
        )
    }
}

@Composable
private fun BatchFingerReviewBanner(
    layer: MaskLayer,
    detectedCount: Int,
    totalCount: Int,
    onCancel: () -> Unit,
    onApplyAll: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(YapsColors.StudioSurface)
            .testTag("refine_batch_banner"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (layer == MaskLayer.CONTENT) "Batch Isolate Content" else "Batch Finger Review",
                    style = MaterialTheme.typography.labelMedium,
                    color = YapsColors.OnStudio,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (layer == MaskLayer.CONTENT) {
                        "$detectedCount of $totalCount pages have content isolated"
                    } else {
                        "$detectedCount of $totalCount pages have detected fingers"
                    },
                    style = LocalYapsMono.current.monoSm,
                    color = YapsColors.StudioMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(
                    onClick = onCancel,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("refine_batch_cancel_btn"),
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelSmall,
                        color = YapsColors.StudioMuted,
                    )
                }

                Button(
                    onClick = onApplyAll,
                    enabled = detectedCount > 0,
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                        disabledContainerColor = YapsColors.StudioElevated,
                        disabledContentColor = YapsColors.StudioMuted,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("refine_batch_apply_all_btn"),
                ) {
                    Text(
                        text = "Apply All ($detectedCount)",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(YapsColors.StudioBorder),
        )
    }
}

@Composable
private fun RefinePageCard(
    page: PageEntry,
    maskLayer: MaskLayer,
    pageNumber: Int,
    isActiveCard: Boolean,
    previewBitmap: Bitmap?,
    maskController: PageMaskController?,
    showMaskOverlay: Boolean,
    paintEnabled: Boolean,
    isEraser: Boolean,
    brushSizePx: Float,
    showCenteredBrushPreview: Boolean,
    pageStatus: PageWorkStatus?,
    inBatchReviewMode: Boolean,
    onPaintingStateChanged: (Boolean) -> Unit,
    onMaskZoomChanged: (Boolean) -> Unit,
    onTapToInspectZoom: () -> Unit,
    onLongPressPage: () -> Unit,
    onStrokeFinished: (PageMaskController) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var cursorPositionPx by remember(page.pageId) { mutableStateOf<Offset?>(null) }
    var maskZoomScale by remember(page.pageId) { mutableFloatStateOf(1.0f) }
    var maskPanOffset by remember(page.pageId) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(showMaskOverlay, isActiveCard) {
        if (!showMaskOverlay || !isActiveCard) {
            if (maskZoomScale != 1.0f || maskPanOffset != Offset.Zero) {
                maskZoomScale = 1.0f
                maskPanOffset = Offset.Zero
                onMaskZoomChanged(false)
            }
        }
    }

    fun clampMaskPan(raw: Offset, s: Float, cSize: IntSize): Offset {
        if (s <= 1.02f || cSize.width <= 0 || cSize.height <= 0) return Offset.Zero
        val maxX = cSize.width * (s - 1f) * 0.5f
        val maxY = cSize.height * (s - 1f) * 0.5f
        return Offset(
            x = raw.x.coerceIn(-maxX, maxX),
            y = raw.y.coerceIn(-maxY, maxY),
        )
    }

    val zoomTx = containerSize.width * 0.5f * (1f - maskZoomScale) + maskPanOffset.x
    val zoomTy = containerSize.height * 0.5f * (1f - maskZoomScale) + maskPanOffset.y

    // Reserve clean top/bottom swipe padding while mask editing so users can swipe between pages
    // effortlessly above/below the image even when Brush+ or Eraser- is active!
    val verticalSwipePaddingPx = with(density) { if (showMaskOverlay) 36.dp.toPx() else 0f }

    val imageRect = remember(containerSize, previewBitmap, verticalSwipePaddingPx) {
        val availH = (containerSize.height.toFloat() - verticalSwipePaddingPx * 2f).coerceAtLeast(1f)
        val rawFit = computeRefineFitRect(
            containerW = containerSize.width.toFloat(),
            containerH = availH,
            imageW = (previewBitmap?.width ?: 3).coerceAtLeast(1).toFloat(),
            imageH = (previewBitmap?.height ?: 4).coerceAtLeast(1).toFloat(),
        )
        Rect(
            left = rawFit.left,
            top = rawFit.top + verticalSwipePaddingPx,
            right = rawFit.right,
            bottom = rawFit.bottom + verticalSwipePaddingPx,
        )
    }

    // Keep fresh references for pointerInput so mid-stroke state changes never cancel touches
    val latestPaintEnabled by rememberUpdatedState(paintEnabled)
    val latestShowMaskOverlay by rememberUpdatedState(showMaskOverlay)
    val latestIsEraser by rememberUpdatedState(isEraser)
    val latestController by rememberUpdatedState(maskController)
    val latestImageRect by rememberUpdatedState(imageRect)
    val latestContainerSize by rememberUpdatedState(containerSize)
    val latestZoomScale by rememberUpdatedState(maskZoomScale)
    val latestZoomTx by rememberUpdatedState(zoomTx)
    val latestZoomTy by rememberUpdatedState(zoomTy)
    val latestOnPaintingChanged by rememberUpdatedState(onPaintingStateChanged)
    val latestOnMaskZoomChanged by rememberUpdatedState(onMaskZoomChanged)
    val latestOnTapToZoom by rememberUpdatedState(onTapToInspectZoom)
    val latestOnLongPressPage by rememberUpdatedState(onLongPressPage)
    val latestIsActiveCard by rememberUpdatedState(isActiveCard)
    val latestHaptics by rememberUpdatedState(haptics)
    val latestOnStrokeFinished by rememberUpdatedState(onStrokeFinished)

    val viewBrushRadiusPx = with(density) { (brushSizePx * 0.5f).dp.toPx() }
    val latestViewBrushRadiusPx by rememberUpdatedState(viewBrushRadiusPx)
    val tapSlopPx = with(density) { 12.dp.toPx() }
    val paintStartSlopPx = with(density) { 4.dp.toPx() }

    // Observe revision integer to recompose Canvas smoothly after each mask update
    val maskRevision = maskController?.revision ?: 0

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(YapsColors.StudioSurface)
            .border(1.dp, YapsColors.StudioBorder, RoundedCornerShape(6.dp))
            .onSizeChanged { containerSize = it }
            // Mouse wheel = the phone's pinch while editing the mask (zoom toward the cursor).
            .mouseWheelZoom(page.pageId) { ratio, c ->
                if (!latestShowMaskOverlay || !latestIsActiveCard) return@mouseWheelZoom false
                val cur = maskZoomScale.coerceAtLeast(1f)
                val nextZ = (cur * ratio).coerceIn(1.0f, 4.5f)
                val size = latestContainerSize
                maskPanOffset = if (nextZ <= 1.02f) {
                    Offset.Zero
                } else {
                    val r = nextZ / cur
                    val focalShift = Offset((size.width * 0.5f - c.x) * (r - 1f), (size.height * 0.5f - c.y) * (r - 1f))
                    clampMaskPan(maskPanOffset * r + focalShift, nextZ, size)
                }
                maskZoomScale = if (nextZ <= 1.02f) 1.0f else nextZ
                latestOnMaskZoomChanged(maskZoomScale > 1.02f)
                true
            }
            .pointerInput(page.pageId) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val ctrl = latestController
                    val rect = latestImageRect
                    if (rect.width <= 1f || rect.height <= 1f) return@awaitEachGesture

                    // When NOT in mask editing mode, detect a quick tap to enter zoom view OR a
                    // stationary long-press to open the page action popup ("Re-scan") without
                    // blocking HorizontalPager swipes!
                    if (!latestShowMaskOverlay) {
                        if (!rect.contains(down.position)) {
                            if (!latestIsActiveCard) {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if ((change.position - down.position).getDistance() > tapSlopPx) break
                                    if (!change.pressed) {
                                        latestOnTapToZoom()
                                        break
                                    }
                                }
                            }
                            return@awaitEachGesture
                        }
                        if (!latestIsActiveCard) {
                            var moved = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if ((change.position - down.position).getDistance() > tapSlopPx) {
                                    moved = true
                                    break
                                }
                                if (!change.pressed) {
                                    if (!moved) latestOnTapToZoom()
                                    break
                                }
                            }
                            return@awaitEachGesture
                        }
                        val preResult = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                            var outcome = 0 // 1 = tap release, 2 = moved/swipe
                            while (outcome == 0) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                if (change == null || change.isConsumed || event.changes.count { it.pressed } >= 2) {
                                    outcome = 2
                                } else if ((change.position - down.position).getDistance() > tapSlopPx) {
                                    outcome = 2
                                } else if (!change.pressed) {
                                    outcome = 1
                                }
                            }
                            outcome
                        }
                        when (preResult) {
                            1 -> latestOnTapToZoom()
                            null -> {
                                latestHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                latestOnLongPressPage()
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    ev.changes.forEach { it.consume() }
                                    if (ev.changes.none { it.pressed }) break
                                }
                            }
                            else -> Unit
                        }
                        return@awaitEachGesture
                    }

                    fun screenToUnzoomed(pos: Offset): Offset {
                        val z = latestZoomScale.coerceAtLeast(1f)
                        return Offset(
                            x = (pos.x - latestZoomTx) / z,
                            y = (pos.y - latestZoomTy) / z,
                        )
                    }

                    fun screenToNorm(pos: Offset): Offset {
                        val u = screenToUnzoomed(pos)
                        return Offset(
                            x = ((u.x - rect.left) / rect.width).coerceIn(0f, 1f),
                            y = ((u.y - rect.top) / rect.height).coerceIn(0f, 1f),
                        )
                    }

                    val unzoomedDown = screenToUnzoomed(down.position)
                    val downInsideImage = rect.contains(unzoomedDown)
                    val startZoomed = latestZoomScale > 1.02f

                    // Touches OUTSIDE imageRect when unzoomed are NOT consumed so HorizontalPager swipes
                    // cleanly to adjacent pages, unless a 2nd finger joins for pinch-to-zoom!
                    if (!downInsideImage && !startZoomed) {
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressedCount = event.changes.count { it.pressed }
                            if (pressedCount == 0) return@awaitEachGesture
                            if (pressedCount >= 2) {
                                var activeScale = latestZoomScale
                                var activePan = maskPanOffset
                                var curEv = event
                                while (true) {
                                    if (curEv.changes.count { it.pressed } >= 2) {
                                        val zChange = curEv.calculateZoom()
                                        val pChange = curEv.calculatePan()
                                        curEv.changes.forEach { it.consume() }
                                        val nextZ = (activeScale * zChange).coerceIn(1.0f, 4.5f)
                                        activePan = if (nextZ <= 1.02f) {
                                            Offset.Zero
                                        } else {
                                            val c = curEv.calculateCentroid(useCurrent = true)
                                            val cx = latestContainerSize.width * 0.5f
                                            val cy = latestContainerSize.height * 0.5f
                                            val ratio = nextZ / activeScale.coerceAtLeast(1f)
                                            val focalShift = Offset(
                                                x = (cx - c.x) * (ratio - 1f),
                                                y = (cy - c.y) * (ratio - 1f),
                                            )
                                            clampMaskPan(activePan * ratio + focalShift + pChange, nextZ, latestContainerSize)
                                        }
                                        activeScale = if (nextZ <= 1.02f) 1.0f else nextZ
                                        maskZoomScale = activeScale
                                        maskPanOffset = activePan
                                        latestOnMaskZoomChanged(activeScale > 1.02f)
                                    } else {
                                        curEv.changes.forEach { it.consume() }
                                    }
                                    curEv = awaitPointerEvent()
                                    if (curEv.changes.none { it.pressed }) break
                                }
                                return@awaitEachGesture
                            }
                        }
                    }

                    // Inside imageRect (or already zoomed): support BOTH 2-finger pinch-zoom/pan AND
                    // 1-finger precision brush/eraser painting!
                    if (!latestPaintEnabled || ctrl == null) {
                        var zoomingOrPanning = startZoomed
                        if (zoomingOrPanning) down.consume()
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressedCount = event.changes.count { it.pressed }
                            if (pressedCount == 0) break
                            if (pressedCount >= 2) {
                                zoomingOrPanning = true
                                val zChange = event.calculateZoom()
                                val pChange = event.calculatePan()
                                event.changes.forEach { it.consume() }
                                val nextZ = (maskZoomScale * zChange).coerceIn(1.0f, 4.5f)
                                val nextPan = if (nextZ <= 1.02f) {
                                    Offset.Zero
                                } else {
                                    val c = event.calculateCentroid(useCurrent = true)
                                    val cx = latestContainerSize.width * 0.5f
                                    val cy = latestContainerSize.height * 0.5f
                                    val ratio = nextZ / maskZoomScale.coerceAtLeast(1f)
                                    val focalShift = Offset((cx - c.x) * (ratio - 1f), (cy - c.y) * (ratio - 1f))
                                    clampMaskPan(maskPanOffset * ratio + focalShift + pChange, nextZ, latestContainerSize)
                                }
                                maskZoomScale = if (nextZ <= 1.02f) 1.0f else nextZ
                                maskPanOffset = nextPan
                                latestOnMaskZoomChanged(maskZoomScale > 1.02f)
                            } else if (zoomingOrPanning && maskZoomScale > 1.02f) {
                                val pan = event.calculatePan()
                                event.changes.forEach { it.consume() }
                                maskPanOffset = clampMaskPan(maskPanOffset + pan, maskZoomScale, latestContainerSize)
                            }
                        }
                        return@awaitEachGesture
                    }

                    down.consume()
                    var didStartStroke = false
                    var paintedSegments = 0
                    var prevNorm = screenToNorm(down.position)
                    var pinchMode = false

                    fun ensureStrokeStarted() {
                        if (didStartStroke) return
                        didStartStroke = true
                        latestOnPaintingChanged(true)
                        ctrl.pushUndoSnapshot()
                        val radiusMaskPx = (latestViewBrushRadiusPx / (rect.width * latestZoomScale.coerceAtLeast(1f))) * ctrl.width
                        cursorPositionPx = down.position
                        ctrl.paintSegment(
                            x0Norm = prevNorm.x,
                            y0Norm = prevNorm.y,
                            x1Norm = prevNorm.x,
                            y1Norm = prevNorm.y,
                            radiusMaskPx = radiusMaskPx,
                            erase = latestIsEraser,
                        )
                    }

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressedCount = event.changes.count { it.pressed }
                            if (pressedCount == 0) {
                                event.changes.forEach { it.consume() }
                                if (!pinchMode && !didStartStroke && downInsideImage) {
                                    ensureStrokeStarted()
                                }
                                break
                            }

                            if (pressedCount >= 2 || pinchMode) {
                                if (!pinchMode) {
                                    pinchMode = true
                                    cursorPositionPx = null
                                    if (didStartStroke && paintedSegments <= 2) {
                                        ctrl.undo()
                                        didStartStroke = false
                                    }
                                    latestOnPaintingChanged(false)
                                }
                                event.changes.forEach { it.consume() }
                                if (pressedCount >= 2) {
                                    val zChange = event.calculateZoom()
                                    val pChange = event.calculatePan()
                                    val nextZ = (maskZoomScale * zChange).coerceIn(1.0f, 4.5f)
                                    val nextPan = if (nextZ <= 1.02f) {
                                        Offset.Zero
                                    } else {
                                        val c = event.calculateCentroid(useCurrent = true)
                                        val cx = latestContainerSize.width * 0.5f
                                        val cy = latestContainerSize.height * 0.5f
                                        val ratio = nextZ / maskZoomScale.coerceAtLeast(1f)
                                        val focalShift = Offset(
                                            x = (cx - c.x) * (ratio - 1f),
                                            y = (cy - c.y) * (ratio - 1f),
                                        )
                                        clampMaskPan(maskPanOffset * ratio + focalShift + pChange, nextZ, latestContainerSize)
                                    }
                                    maskZoomScale = if (nextZ <= 1.02f) 1.0f else nextZ
                                    maskPanOffset = nextPan
                                    latestOnMaskZoomChanged(maskZoomScale > 1.02f)
                                }
                                continue
                            }

                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break
                            change.consume()
                            // The page's mask was reloaded (pipeline/recrop/draft) mid-stroke: end
                            // this stroke instead of painting into a released controller.
                            if (ctrl.isReleased) break

                            val curPos = change.position
                            if (!didStartStroke) {
                                if ((curPos - down.position).getDistance() < paintStartSlopPx) {
                                    cursorPositionPx = curPos
                                    continue
                                }
                                ensureStrokeStarted()
                            }
                            cursorPositionPx = curPos
                            val curNorm = screenToNorm(curPos)
                            val strokeMaskRadius = (latestViewBrushRadiusPx / (rect.width * latestZoomScale.coerceAtLeast(1f))) * ctrl.width
                            ctrl.paintSegment(
                                x0Norm = prevNorm.x,
                                y0Norm = prevNorm.y,
                                x1Norm = curNorm.x,
                                y1Norm = curNorm.y,
                                radiusMaskPx = strokeMaskRadius,
                                erase = latestIsEraser,
                            )
                            prevNorm = curNorm
                            paintedSegments++
                        }
                    } finally {
                        cursorPositionPx = null
                        latestOnPaintingChanged(false)
                        if (didStartStroke && !ctrl.isReleased) {
                            latestOnStrokeFinished(ctrl)
                        }
                    }
                }
            }
            .testTag(if (isActiveCard) "refine_active_canvas" else "refine_page_card_${page.pageId}"),
    ) {
        val zoomLayerModifier = Modifier.graphicsLayer {
            transformOrigin = TransformOrigin(0f, 0f)
            scaleX = maskZoomScale
            scaleY = maskZoomScale
            translationX = zoomTx
            translationY = zoomTy
        }

        // Layer 1: Cropped Pre-Filter (or Inpainted) Page Preview with swipeable padding & pinch-zoom
        if (previewBitmap != null) {
            Image(
                bitmap = previewBitmap.asImageBitmap(),
                contentDescription = "Cropped page $pageNumber",
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier = Modifier
                    .fillMaxSize()
                    .then(zoomLayerModifier)
                    .padding(vertical = if (showMaskOverlay) 36.dp else 0.dp),
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(YapsColors.StudioElevated),
            )
        }

        // Layer 2A: Zoom-locked Coral-Red Mutable Mask Overlay
        if (showMaskOverlay && imageRect.width > 1f && imageRect.height > 1f) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .then(zoomLayerModifier),
            ) {
                @Suppress("UNUSED_VARIABLE")
                val rev = maskRevision

                if (maskController != null && !maskController.overlayBitmap.isRecycled) {
                    drawImage(
                        image = maskController.overlayBitmap.asImageBitmap(),
                        dstOffset = IntOffset(imageRect.left.roundToInt(), imageRect.top.roundToInt()),
                        dstSize = IntSize(
                            imageRect.width.roundToInt().coerceAtLeast(1),
                            imageRect.height.roundToInt().coerceAtLeast(1),
                        ),
                    )
                }
            }

            // Layer 2B: Unscaled Live Dashed White Brush Cursor Preview in screen coordinates
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cursorCenter = cursorPositionPx ?: if (showCenteredBrushPreview) {
                    Offset(
                        x = containerSize.width * 0.5f,
                        y = containerSize.height * 0.5f,
                    )
                } else {
                    null
                }
                if (cursorCenter != null) {
                    val dash = PathEffect.dashPathEffect(
                        floatArrayOf(3.dp.toPx(), 2.dp.toPx()),
                        0f,
                    )
                    drawCircle(
                        color = if (isEraser) Color.White.copy(alpha = 0.16f) else Color(0x44F43F5E),
                        radius = viewBrushRadiusPx,
                        center = cursorCenter,
                    )
                    drawCircle(
                        color = Color.Black.copy(alpha = 0.45f),
                        radius = viewBrushRadiusPx,
                        center = cursorCenter,
                        style = Stroke(width = 2.5.dp.toPx(), pathEffect = dash),
                    )
                    drawCircle(
                        color = Color.White,
                        radius = viewBrushRadiusPx,
                        center = cursorCenter,
                        style = Stroke(width = 1.5.dp.toPx(), pathEffect = dash),
                    )
                }
            }
        }

        // Layer 2C: Top-Right Zoom Badge during mask pinch-zoom (tap to reset cleanly to 1.0x)
        AnimatedVisibility(
            visible = showMaskOverlay && maskZoomScale > 1.05f,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.88f))
                    .border(1.dp, YapsColors.StudioBorder, RoundedCornerShape(4.dp))
                    .clickable {
                        maskZoomScale = 1.0f
                        maskPanOffset = Offset.Zero
                        onMaskZoomChanged(false)
                    }
                    .padding(horizontal = 8.dp, vertical = 3.dp)
                    .testTag("refine_mask_zoom_badge"),
            ) {
                Text(
                    text = String.format(java.util.Locale.US, "%.1f× · Reset", maskZoomScale),
                    style = LocalYapsMono.current.monoSm,
                    color = YapsColors.OnStudio,
                )
            }
        }

        // Layer 3: Localized Non-Blocking Status Chip OR "Page K · Finger detected" Pill
        if (pageStatus?.inProgress == true) {
            val label = when (pageStatus.stage) {
                PageWorkStage.FINGER_INPAINT -> "Inpainting..."
                PageWorkStage.FINGER_DETECT -> "Detecting..."
                PageWorkStage.CONTENT_DETECT -> "Finding content..."
                else -> "Processing..."
            }
            PerPageStatusChip(
                label = label,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .testTag("refine_page_status_${page.pageId}"),
            )
        } else if (showMaskOverlay && (page.mask(maskLayer).autoDetectedRegions > 0 || (inBatchReviewMode && maskController?.hasAnyMaskPixels == true))) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(CircleShape)
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.85f))
                    .border(1.dp, YapsColors.Danger.copy(alpha = 0.40f), CircleShape)
                    .padding(horizontal = 8.dp, vertical = 3.dp)
                    .testTag("refine_detected_pill_${page.pageId}"),
            ) {
                Text(
                    text = if (maskLayer == MaskLayer.CONTENT) "Page $pageNumber · Content found" else "Page $pageNumber · Finger detected",
                    style = LocalYapsMono.current.monoSm,
                    color = YapsColors.Danger,
                )
            }
        } else if (!showMaskOverlay && MaskLayer.entries.any { page.mask(it).enabled && page.mask(it).inpaintStatus == AsyncStageStatus.READY }) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .clip(CircleShape)
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.85f))
                    .border(1.dp, YapsColors.Success.copy(alpha = 0.45f), CircleShape)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                val fingersDone = page.refine.enabled && page.refine.inpaintStatus == AsyncStageStatus.READY
                val contentDone = page.content.enabled && page.content.inpaintStatus == AsyncStageStatus.READY
                Text(
                    text = when {
                        fingersDone && contentDone -> "Fingers removed · Content isolated"
                        contentDone -> "Content isolated"
                        else -> "Fingers removed"
                    },
                    style = LocalYapsMono.current.monoSm,
                    color = YapsColors.Success,
                )
            }
        }

        // Layer 4: Text-Overlap Warning Chip
        if (showMaskOverlay && page.mask(maskLayer).overlapsTextWarning) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(8.dp)
                    .clip(CircleShape)
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.90f))
                    .border(1.dp, YapsColors.Warning.copy(alpha = 0.55f), CircleShape)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("refine_text_overlap_warning_${page.pageId}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = YapsColors.Warning,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = "Mask overlaps text — review carefully",
                    style = MaterialTheme.typography.labelSmall,
                    color = YapsColors.Warning,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SinglePageMaskSubToolbar(
    isEraser: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    brushSizePx: Float,
    selectedMethod: FingerRemovalMethod,
    onSelectBrush: () -> Unit,
    onSelectEraser: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    onBrushSizeChange: (Float) -> Unit,
    onBrushSizeChangeFinished: () -> Unit,
    onSelectMethod: (FingerRemovalMethod) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("refine_single_subtoolbar"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Row 1: Brush +, Eraser -, Undo, Redo + Cancel / Confirm circles
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MaskModePill(
                    label = "Brush +",
                    icon = Icons.Rounded.Brush,
                    selected = !isEraser,
                    testTag = "refine_brush_btn",
                    onClick = onSelectBrush,
                )
                MaskModePill(
                    label = "Eraser -",
                    icon = InkEraserIcon,
                    selected = isEraser,
                    testTag = "refine_eraser_btn",
                    onClick = onSelectEraser,
                )
                SmallSquareIconButton(
                    icon = Icons.AutoMirrored.Rounded.Undo,
                    contentDescription = "Undo",
                    enabled = canUndo,
                    testTag = "refine_undo_btn",
                    onClick = onUndo,
                )
                SmallSquareIconButton(
                    icon = Icons.AutoMirrored.Rounded.Redo,
                    contentDescription = "Redo",
                    enabled = canRedo,
                    testTag = "refine_redo_btn",
                    onClick = onRedo,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Cancel circle
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(YapsColors.StudioElevated)
                        .border(1.dp, YapsColors.StudioBorder, CircleShape)
                        .clickable(role = Role.Button, onClick = onCancel)
                        .testTag("refine_cancel_btn"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Cancel mask",
                        tint = YapsColors.StudioMuted,
                        modifier = Modifier.size(16.dp),
                    )
                }

                // Confirm green circle (YapsColors.Success / OnSuccess)
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(YapsColors.Success)
                        .clickable(role = Role.Button, onClick = onConfirm)
                        .testTag("refine_confirm_btn"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Confirm mask",
                        tint = YapsColors.OnSuccess,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
        }

        // Row 2: Brush Size Slider (6..48px, endpoint dots 10dp / 16dp, monoSm label)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(YapsColors.OnStudio),
            )
            Slider(
                value = brushSizePx,
                onValueChange = onBrushSizeChange,
                onValueChangeFinished = onBrushSizeChangeFinished,
                valueRange = 6f..48f,
                colors = SliderDefaults.colors(
                    thumbColor = YapsColors.Primary,
                    activeTrackColor = YapsColors.Primary,
                    inactiveTrackColor = YapsColors.StudioElevated,
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(28.dp)
                    .testTag("refine_brush_slider"),
            )
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(YapsColors.OnStudio),
            )
            Text(
                text = "${brushSizePx.roundToInt()}px",
                style = LocalYapsMono.current.monoSm,
                color = YapsColors.StudioMuted,
                modifier = Modifier.testTag("refine_brush_size_label"),
            )
        }

        // Row 3: 3-Column Compute Method Pills (clean 2-line layout so "Ruled/Texture" NEVER truncates!)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FingerRemovalMethod.entries.forEach { method ->
                val isSelected = method == selectedMethod
                val bg = if (isSelected) YapsColors.PrimaryContainer else YapsColors.StudioElevated
                val border = if (isSelected) YapsColors.Primary else YapsColors.StudioBorder
                val textColor = if (isSelected) YapsColors.OnPrimaryContainer else YapsColors.StudioMuted

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(6.dp))
                        .background(bg)
                        .border(1.dp, border, RoundedCornerShape(6.dp))
                        .clickable(role = Role.RadioButton) { onSelectMethod(method) }
                        .padding(horizontal = 4.dp, vertical = 6.dp)
                        .testTag("refine_method_${method.name.lowercase()}"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = method.displayName,
                        style = MaterialTheme.typography.labelSmall,
                        color = textColor,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        text = clockEmojiBadge(method.computeClocks),
                        fontSize = 10.sp,
                        lineHeight = 11.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(YapsColors.StudioBorder),
    )
}

@Composable
private fun BatchQuickMaskBar(
    activeTool: BatchPaintTool,
    canUndo: Boolean,
    canRedo: Boolean,
    brushSizePx: Float,
    selectedMethod: FingerRemovalMethod,
    onSelectBrush: () -> Unit,
    onSelectEraser: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onBrushSizeChange: (Float) -> Unit,
    onBrushSizeChangeFinished: () -> Unit,
    onCycleMethod: () -> Unit,
) {
    val compactMethodLabel = when (selectedMethod) {
        FingerRemovalMethod.FAST_PAPER_FILL -> "Paper ${clockEmojiBadge(1)}"
        FingerRemovalMethod.RULED_TEXTURE_FILL -> "Texture ${clockEmojiBadge(2)}"
        FingerRemovalMethod.SMART_HYBRID_FILL -> "Smart AI ${clockEmojiBadge(3)}"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("refine_batch_quick_bar"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Row 1: Brush +, Eraser -, Undo, Redo, Method cycle pill
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                MaskModePill(
                    label = "Brush +",
                    icon = Icons.Rounded.Brush,
                    selected = activeTool == BatchPaintTool.BRUSH,
                    testTag = "refine_batch_brush_btn",
                    onClick = onSelectBrush,
                )
                MaskModePill(
                    label = "Eraser -",
                    icon = InkEraserIcon,
                    selected = activeTool == BatchPaintTool.ERASER,
                    testTag = "refine_batch_eraser_btn",
                    onClick = onSelectEraser,
                )
                SmallSquareIconButton(
                    icon = Icons.AutoMirrored.Rounded.Undo,
                    contentDescription = "Undo",
                    enabled = canUndo,
                    testTag = "refine_batch_undo_btn",
                    onClick = onUndo,
                )
                SmallSquareIconButton(
                    icon = Icons.AutoMirrored.Rounded.Redo,
                    contentDescription = "Redo",
                    enabled = canRedo,
                    testTag = "refine_batch_redo_btn",
                    onClick = onRedo,
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(YapsColors.StudioElevated)
                    .border(1.dp, YapsColors.StudioBorder, RoundedCornerShape(6.dp))
                    .clickable(role = Role.Button, onClick = onCycleMethod)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .testTag("refine_batch_method_btn"),
            ) {
                Text(
                    text = compactMethodLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = YapsColors.OnStudio,
                    maxLines = 1,
                )
            }
        }

        // Row 2: Brush/Eraser Size Slider + pixel readout
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(YapsColors.OnStudio),
            )
            Slider(
                value = brushSizePx,
                onValueChange = onBrushSizeChange,
                onValueChangeFinished = onBrushSizeChangeFinished,
                valueRange = 6f..48f,
                colors = SliderDefaults.colors(
                    thumbColor = YapsColors.Primary,
                    activeTrackColor = YapsColors.Primary,
                    inactiveTrackColor = YapsColors.StudioElevated,
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(26.dp)
                    .testTag("refine_batch_brush_slider"),
            )
            Box(
                modifier = Modifier
                    .size(15.dp)
                    .clip(CircleShape)
                    .background(YapsColors.OnStudio),
            )
            Text(
                text = "${brushSizePx.roundToInt()}px",
                style = LocalYapsMono.current.monoSm,
                color = YapsColors.StudioMuted,
                modifier = Modifier.testTag("refine_batch_brush_size_label"),
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(YapsColors.StudioBorder),
    )
}

@Composable
private fun MaskModePill(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val bg = if (selected) YapsColors.Primary else YapsColors.StudioElevated
    val fg = if (selected) YapsColors.OnPrimary else YapsColors.StudioMuted
    val borderColor = if (selected) Color.Transparent else YapsColors.StudioBorder

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun SmallSquareIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(YapsColors.StudioElevated)
            .border(1.dp, YapsColors.StudioBorder, RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) YapsColors.OnStudio else YapsColors.StudioMuted.copy(alpha = 0.4f),
            modifier = Modifier.size(16.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RefineBottomToolDock(
    fingerRemoveActive: Boolean,
    onFingerRemoveTap: () -> Unit,
    onFingerRemoveLongPress: () -> Unit,
    isolateActive: Boolean,
    onIsolateTap: () -> Unit,
    onIsolateLongPress: () -> Unit,
    onDeglareTap: () -> Unit,
    onCreasesTap: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 1. Finger Remove (Tap = single page, Long-Press = Batch Finger Review across all pages!)
        Column(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(6.dp))
                .background(if (fingerRemoveActive) YapsColors.StudioElevated else Color.Transparent)
                .combinedClickable(
                    onClick = onFingerRemoveTap,
                    onLongClick = onFingerRemoveLongPress,
                )
                .padding(vertical = 6.dp)
                .testTag("refine_tool_finger_remove"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = FingerprintOffIcon,
                contentDescription = "Finger Remove",
                tint = if (fingerRemoveActive) YapsColors.Danger else YapsColors.OnStudio,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = "Finger Remove",
                style = MaterialTheme.typography.labelSmall,
                color = if (fingerRemoveActive) YapsColors.Danger else YapsColors.OnStudio,
                maxLines = 1,
            )
        }

        // 2. Isolate Content (Tap = single page, Long-Press = batch review): keeps what the page
        // says, grown from the centre, and marks everything around it for removal.
        Column(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(6.dp))
                .background(if (isolateActive) YapsColors.StudioElevated else Color.Transparent)
                .combinedClickable(
                    onClick = onIsolateTap,
                    onLongClick = onIsolateLongPress,
                )
                .padding(vertical = 6.dp)
                .testTag("refine_tool_isolate_content"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.FilterCenterFocus,
                contentDescription = "Isolate Content",
                tint = if (isolateActive) YapsColors.Danger else YapsColors.OnStudio,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = "Isolate Content",
                style = MaterialTheme.typography.labelSmall,
                color = if (isolateActive) YapsColors.Danger else YapsColors.OnStudio,
                maxLines = 1,
            )
        }

        // 3. De-glare (Future slot)
        Column(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(6.dp))
                .clickable(role = Role.Button, onClick = onDeglareTap)
                .padding(vertical = 6.dp)
                .testTag("refine_tool_deglare"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.WbSunny,
                contentDescription = "De-glare",
                tint = YapsColors.StudioMuted,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = "De-glare",
                style = MaterialTheme.typography.labelSmall,
                color = YapsColors.StudioMuted,
                maxLines = 1,
            )
        }

        // 4. Creases (Future slot)
        Column(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(6.dp))
                .clickable(role = Role.Button, onClick = onCreasesTap)
                .padding(vertical = 6.dp)
                .testTag("refine_tool_creases"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoFixNormal,
                contentDescription = "Creases",
                tint = YapsColors.StudioMuted,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = "Creases",
                style = MaterialTheme.typography.labelSmall,
                color = YapsColors.StudioMuted,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SwitchToMultiEditDialog(
    currentPageNumber: Int,
    hasCurrentPageEdits: Boolean,
    onStaySingle: () -> Unit,
    onSwitchToMultiEdit: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("refine_switch_to_batch_dialog"),
        shape = RoundedCornerShape(8.dp),
        color = YapsColors.StudioElevated,
        border = BorderStroke(1.dp, YapsColors.StudioBorder),
        shadowElevation = 8.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Switch to Multi-Page Edit?",
                    style = MaterialTheme.typography.titleMedium,
                    color = YapsColors.OnStudio,
                )
                Text(
                    text = if (hasCurrentPageEdits) {
                        "Single edit only saves Page $currentPageNumber. Switch to Multi-Edit to edit multiple pages (your Page $currentPageNumber edits will be kept)."
                    } else {
                        "Single edit only modifies Page $currentPageNumber. Switch to Multi-Edit to review and edit masks across all pages?"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = YapsColors.StudioMuted,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onStaySingle,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("refine_switch_to_batch_cancel"),
                ) {
                    Text(
                        text = "Stay on Page $currentPageNumber",
                        style = MaterialTheme.typography.labelMedium,
                        color = YapsColors.StudioMuted,
                    )
                }

                Spacer(modifier = Modifier.width(6.dp))

                Button(
                    onClick = onSwitchToMultiEdit,
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("refine_switch_to_batch_confirm"),
                ) {
                    Text(
                        text = "Switch to Multi-Edit",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun BatchFingerConfirmDialog(
    layer: MaskLayer,
    pageCount: Int,
    manualMaskCount: Int,
    onCancel: () -> Unit,
    onConfirmPreserveManual: () -> Unit,
    onConfirmOverwriteAll: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("refine_batch_confirm_dialog"),
        shape = RoundedCornerShape(8.dp),
        color = YapsColors.StudioElevated,
        border = BorderStroke(1.dp, YapsColors.StudioBorder),
        shadowElevation = 8.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (layer == MaskLayer.CONTENT) {
                        "Isolate & review content across $pageCount pages?"
                    } else {
                        "Detect & review fingers across $pageCount pages?"
                    },
                    style = MaterialTheme.typography.titleMedium,
                    color = YapsColors.OnStudio,
                )
                Text(
                    text = if (manualMaskCount > 0) {
                        "$manualMaskCount ${if (manualMaskCount == 1) "page has" else "pages have"} manually edited masks. Keep them or overwrite all?"
                    } else {
                        "Inspect and tweak masks before applying"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = YapsColors.StudioMuted,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onCancel,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("refine_batch_confirm_cancel"),
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelMedium,
                        color = YapsColors.StudioMuted,
                    )
                }

                if (manualMaskCount > 0) {
                    Spacer(modifier = Modifier.width(4.dp))
                    TextButton(
                        onClick = onConfirmOverwriteAll,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("refine_batch_confirm_overwrite"),
                    ) {
                        Text(
                            text = "Overwrite All",
                            style = MaterialTheme.typography.labelMedium,
                            color = YapsColors.Warning,
                        )
                    }
                }

                Spacer(modifier = Modifier.width(4.dp))
                Button(
                    onClick = onConfirmPreserveManual,
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("refine_batch_confirm_ok"),
                ) {
                    Text(
                        text = if (manualMaskCount > 0) "Keep Manual" else "Detect All",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

private fun computeRefineFitRect(
    containerW: Float,
    containerH: Float,
    imageW: Float,
    imageH: Float,
): Rect {
    if (containerW <= 0f || containerH <= 0f || imageW <= 0f || imageH <= 0f) {
        return Rect.Zero
    }
    val containerAspect = containerW / containerH
    val imageAspect = imageW / imageH
    return if (imageAspect > containerAspect) {
        val w = containerW
        val h = containerW / imageAspect
        val top = (containerH - h) * 0.5f
        Rect(0f, top, w, top + h)
    } else {
        val h = containerH
        val w = containerH * imageAspect
        val left = (containerW - w) * 0.5f
        Rect(left, 0f, left + w, h)
    }
}

/**
 * Custom crisp 24dp vector icon matching Material Symbols `ink_eraser`.
 */
private val InkEraserIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "InkEraser",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            // Angled eraser body
            moveTo(15.2f, 4.3f)
            lineTo(20.2f, 9.3f)
            lineTo(10.6f, 18.9f)
            lineTo(5.6f, 18.9f)
            lineTo(3.5f, 16.8f)
            lineTo(15.2f, 4.3f)
            close()
            // Mid divider line
            moveTo(10.5f, 9.3f)
            lineTo(15.5f, 14.3f)
            // Baseline ink stroke
            moveTo(11f, 19.5f)
            lineTo(20.5f, 19.5f)
        }
    }.build()
}

/**
 * Custom crisp 24dp vector icon matching Material Symbols `fingerprint_off`.
 */
private val FingerprintOffIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "FingerprintOff",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.85f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        ) {
            // Diagonal slash
            moveTo(3.2f, 3.2f)
            lineTo(20.8f, 20.8f)
            // Outer fingerprint upper-right ridge
            moveTo(9.2f, 4.3f)
            curveTo(10.1f, 4.0f, 11.0f, 3.8f, 12.0f, 3.8f)
            curveTo(16.5f, 3.8f, 19.8f, 7.2f, 19.8f, 11.8f)
            curveTo(19.8f, 13.0f, 19.6f, 14.1f, 19.2f, 15.1f)
            // Inner upper-right ridge
            moveTo(12.2f, 7.2f)
            curveTo(14.8f, 7.3f, 16.6f, 9.3f, 16.6f, 11.9f)
            // Lower-left ridges
            moveTo(5.2f, 9.5f)
            curveTo(4.8f, 10.7f, 4.6f, 12.2f, 4.8f, 14.0f)
            curveTo(5.1f, 16.5f, 6.2f, 18.6f, 7.8f, 20.0f)
            moveTo(8.3f, 12.6f)
            curveTo(8.3f, 15.2f, 9.3f, 17.5f, 11.1f, 19.4f)
            moveTo(11.8f, 15.8f)
            curveTo(12.3f, 17.2f, 13.1f, 18.4f, 14.2f, 19.4f)
        }
    }.build()
}
