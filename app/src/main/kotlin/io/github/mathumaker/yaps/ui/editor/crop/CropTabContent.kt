package io.github.mathumaker.yaps.ui.editor.crop

import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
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
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CropFree
import androidx.compose.material.icons.rounded.Rotate90DegreesCw
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import io.github.mathumaker.yaps.core.cv.MagneticEdgeSnapper
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.cv.SnapLineSegment
import io.github.mathumaker.yaps.core.cv.SnapLockState
import io.github.mathumaker.yaps.core.cv.SnapSegmentSource
import io.github.mathumaker.yaps.core.cv.SnapTargetField
import io.github.mathumaker.yaps.core.designsystem.components.PerPageStatusChip
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.CropCandidate
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.DewarpEngineMode
import io.github.mathumaker.yaps.core.model.DewarpMeshData
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.NormalizedUvRect
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.PageWorkStage
import io.github.mathumaker.yaps.core.model.PageWorkStatus
import io.github.mathumaker.yaps.core.model.clockEmojiBadge
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import io.github.mathumaker.yaps.ui.editor.CropTabCallbacks
import io.github.mathumaker.yaps.ui.editor.EditorUiState
import io.github.mathumaker.yaps.ui.editor.SyncPagerWithPageIndex
import io.github.mathumaker.yaps.ui.editor.mouseWheelZoom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.absoluteValue
import kotlin.math.atan2
import kotlin.math.hypot

private sealed interface CropDragTarget {
    data object None : CropDragTarget
    data class Corner(val cornerIndex: Int) : CropDragTarget
    data class Edge(val edgeIndex: Int) : CropDragTarget
}

private val QuadSpringSpec = SpringSpec<Float>(
    dampingRatio = 0.88f,
    stiffness = 1200f,
)

@Composable
fun CropTabContent(
    state: EditorUiState,
    callbacks: CropTabCallbacks,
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
                text = "No pages to crop",
                style = MaterialTheme.typography.bodyMedium,
                color = YapsColors.StudioMuted,
            )
        }
        return
    }

    val initialPage = state.currentPageIndex.coerceIn(0, pages.lastIndex)
    val pagerState = rememberPagerState(initialPage = initialPage) { pages.size }

    var isDraggingHandle by remember { mutableStateOf(false) }
    var isUserZoomed by remember { mutableStateOf(false) }
    var isCornerPrecisionActive by remember { mutableStateOf(false) }
    var isCurveMode by remember { mutableStateOf(false) }
    var pendingBatchDewarpMode by remember { mutableStateOf<DewarpEngineMode?>(null) }

    // Pager <-> editor page index (tab switches, PC arrow keys, swipes).
    SyncPagerWithPageIndex(pagerState, state.currentPageIndex, pages.size, animate = true) { settled ->
        callbacks.onPageSelected(settled)
    }

    val activePageIndex = pagerState.currentPage.coerceIn(0, pages.lastIndex)
    val activePage = pages[activePageIndex]

    LaunchedEffect(activePage.pageId) {
        isCurveMode = false
    }

    // Request magnetic snap field lazily for the active page
    LaunchedEffect(activePage.pageId, activePage.crop.candidates.size) {
        if (state.snapFields[activePage.pageId] == null) {
            callbacks.onRequestSnapField(activePage.pageId)
        }
    }

    val activeDewarpMesh = activePage.crop.dewarpMesh?.takeIf { it.isValid() }
    val activeDewarpMode = activeDewarpMesh?.mode ?: DewarpEngineMode.NONE
    val isFullFrameActive = activeDewarpMesh == null &&
        activePage.crop.resolvedActiveQuad()
            .maxCornerDistanceTo(NormalizedQuad.FULL_FRAME) < 0.01f

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(YapsColors.StudioCanvas),
    ) {
        // Main center stage + floating overlays
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 10.dp, bottom = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Top Pill Slot: Candidate Box Selector + Curve/Reset Chips OR Corner Precision pill
                Box(
                    modifier = Modifier.height(38.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isCornerPrecisionActive) {
                        CornerPrecisionStatusPill()
                    } else {
                        CandidateSelectorPill(
                            page = activePage,
                            isCurveMode = isCurveMode,
                            onToggleCurveMode = { isCurveMode = !isCurveMode },
                            onResetMesh = {
                                isCurveMode = false
                                callbacks.onClearDewarpMesh(activePage.pageId)
                            },
                            onSelectCandidate = { candId ->
                                isCurveMode = false
                                callbacks.onSelectCandidate(activePage.pageId, candId)
                            },
                            onTriggerDewarp = {
                                isCurveMode = false
                                callbacks.onTriggerDewarp(activePage.pageId, DewarpEngineMode.CLASSICAL_SPLINE)
                            },
                        )
                    }
                }

                // Shared Image Carousel with smooth scale/alpha (no aspect jump!)
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("crop_pager"),
                    contentPadding = PaddingValues(horizontal = 36.dp),
                    pageSpacing = 12.dp,
                    userScrollEnabled = !isDraggingHandle && !isUserZoomed,
                    beyondViewportPageCount = 1,
                    key = { idx -> pages.getOrNull(idx)?.pageId ?: idx },
                ) { pageIdx ->
                    val page = pages.getOrNull(pageIdx) ?: return@HorizontalPager
                    val isActiveCard = pageIdx == pagerState.currentPage
                    val pageOffset = ((pagerState.currentPage - pageIdx) + pagerState.currentPageOffsetFraction)
                        .absoluteValue
                        .coerceIn(0f, 1f)
                    val pageStatus = state.pageStatuses[page.pageId]
                    val sourceFile = state.resolvedSourceFiles[page.pageId]
                    val snapField = state.snapFields[page.pageId] ?: SnapTargetField.EMPTY

                    val cardScale = lerp(1f, 0.92f, pageOffset)
                    val cardAlpha = if (pageStatus?.inProgress == true) {
                        lerp(1f, 0.78f, pageOffset)
                    } else {
                        lerp(1f, 0.42f, pageOffset)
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
                        CropPageInteractiveCard(
                            page = page,
                            sourceFile = sourceFile,
                            isActiveCard = isActiveCard,
                            pageStatus = pageStatus,
                            snapField = snapField,
                            showAllCandidateBoxes = state.showAllCandidateBoxes,
                            showPerspectiveGrid = state.showPerspectiveGrid,
                            cropCornerAutoZoom = state.cropCornerAutoZoom,
                            edgeSnapHapticsEnabled = state.edgeSnapHapticsEnabled,
                            isCurveMode = isActiveCard && isCurveMode,
                            onDragStateChanged = { dragging, cornerMode ->
                                if (isActiveCard) {
                                    isDraggingHandle = dragging
                                    isCornerPrecisionActive = cornerMode
                                }
                            },
                            onUserZoomChanged = { zoomed ->
                                if (isActiveCard) {
                                    isUserZoomed = zoomed
                                }
                            },
                            onCommitManualQuad = { quad ->
                                callbacks.onCommitManualQuad(page.pageId, quad)
                            },
                            onCommitDewarpMesh = { mesh ->
                                callbacks.onCommitDewarpMesh(page.pageId, mesh)
                            },
                            onLongPressPage = {
                                onLongPressPage(page.pageId)
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }

            // Floating "Dewarp all N pages?" / "Dewarp+ all N pages?" Confirmation Dialog
            val batchMode = pendingBatchDewarpMode
            androidx.compose.animation.AnimatedVisibility(
                visible = batchMode != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                if (batchMode != null) {
                    DewarpAllConfirmationCard(
                        engineMode = batchMode,
                        pageCount = pages.size,
                        onCancel = { pendingBatchDewarpMode = null },
                        onConfirm = {
                            pendingBatchDewarpMode = null
                            isCurveMode = false
                            callbacks.onTriggerDewarpAll(batchMode)
                        },
                    )
                }
            }
        }

        // Bottom 5-Button Contextual Tool Bar (Dewarp | Boxes | Rotate | Full | Delete)
        // Note: Dewarp+ (Neural UVDoc) engine files remain intact in the repository, hidden from UI for now.
        CropBottomToolBar(
            dewarpActive = activeDewarpMode == DewarpEngineMode.CLASSICAL_SPLINE ||
                pendingBatchDewarpMode == DewarpEngineMode.CLASSICAL_SPLINE,
            showAllBoxes = state.showAllCandidateBoxes,
            fullFrameHighlighted = isFullFrameActive,
            onDewarpTap = {
                isCurveMode = false
                callbacks.onTriggerDewarp(activePage.pageId, DewarpEngineMode.CLASSICAL_SPLINE)
            },
            onDewarpLongPress = { pendingBatchDewarpMode = DewarpEngineMode.CLASSICAL_SPLINE },
            onToggleBoxes = callbacks::onToggleShowAllBoxes,
            onRotate = { callbacks.onRotatePage(activePage.pageId) },
            onFullFrame = {
                isCurveMode = false
                callbacks.onResetFullFrame(activePage.pageId)
            },
            onDelete = { callbacks.onSoftDeletePage(activePage.pageId) },
        )
    }
}

@Composable
private fun CornerPrecisionStatusPill() {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(YapsColors.StudioSurface)
            .border(1.dp, YapsColors.StudioBorder, CircleShape)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("crop_corner_precision_pill"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(YapsColors.CandidateCyan),
        )
        Text(
            text = "Corner Precision · Edge Snap Off",
            style = MaterialTheme.typography.labelSmall,
            color = YapsColors.StudioMuted,
        )
    }
}

@Composable
private fun CandidateSelectorPill(
    page: PageEntry,
    isCurveMode: Boolean,
    onToggleCurveMode: () -> Unit,
    onResetMesh: () -> Unit,
    onSelectCandidate: (String) -> Unit,
    onTriggerDewarp: () -> Unit,
) {
    val candidates = page.crop.candidates
    val hasMesh = page.crop.dewarpMesh?.isValid() == true
    val unskewReady = page.crop.textUnskew.reliable && page.crop.textUnskew.quad != null
    val isUnskewActive = !hasMesh && !page.crop.manualEdited &&
        page.crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID &&
        unskewReady

    Row(
        modifier = Modifier
            .padding(horizontal = 12.dp)
            .clip(CircleShape)
            .background(YapsColors.StudioSurface)
            .border(1.dp, YapsColors.StudioBorder, CircleShape)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .testTag("crop_candidate_pill"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        candidates.forEachIndexed { idx, candidate ->
            val isSelected = !hasMesh && !page.crop.manualEdited &&
                (page.crop.activeCandidateId == candidate.id ||
                    (page.crop.activeCandidateId == null && idx == 0))
            val color = YapsColors.colorForCandidate(candidate.colorToken)

            CandidateDotButton(
                isSelected = isSelected,
                contentDesc = "${candidate.label.ifBlank { candidate.colorToken.name }} candidate box",
                testTag = "crop_candidate_${candidate.colorToken.name.lowercase()}",
                onClick = { onSelectCandidate(candidate.id) },
            ) { dotModifier ->
                Box(
                    modifier = dotModifier.background(
                        color = if (isSelected) color else color.copy(alpha = 0.80f),
                        shape = CircleShape,
                    ),
                )
            }
        }

        // Iridescent Dewarp Dot
        CandidateDotButton(
            isSelected = isUnskewActive || hasMesh,
            contentDesc = if (hasMesh) "Curved dewarp mesh active" else "Run Dewarp alignment",
            testTag = "crop_candidate_iridescent",
            onClick = {
                if (unskewReady && !hasMesh) {
                    onSelectCandidate(CropData.TEXT_UNSKEW_CANDIDATE_ID)
                } else {
                    onTriggerDewarp()
                }
            },
        ) { _ ->
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .alpha(if (unskewReady || isUnskewActive || hasMesh) 1f else 0.55f)
                    .background(YapsColors.IridescentBrush, CircleShape)
                    .border(
                        width = if (isUnskewActive || hasMesh) 0.dp else 1.dp,
                        color = if (isUnskewActive || hasMesh) Color.Transparent else YapsColors.StudioBorder,
                        shape = CircleShape,
                    ),
            )
        }

        // Manual Curve Bend Mode toggle chip
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(if (isCurveMode) YapsColors.PrimaryContainer else YapsColors.StudioElevated)
                .border(
                    width = 1.dp,
                    color = if (isCurveMode) YapsColors.Primary else YapsColors.StudioBorder,
                    shape = CircleShape,
                )
                .clickable(role = Role.Switch, onClick = onToggleCurveMode)
                .padding(horizontal = 9.dp, vertical = 4.dp)
                .testTag("crop_curve_toggle_chip"),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Curve",
                style = MaterialTheme.typography.labelSmall,
                color = if (isCurveMode) YapsColors.OnPrimaryContainer else YapsColors.OnStudio,
                maxLines = 1,
                softWrap = false,
            )
        }

        // Reset mesh back to flat quad chip when curved mesh is active
        if (hasMesh) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(YapsColors.StudioElevated)
                    .border(1.dp, YapsColors.StudioBorder, CircleShape)
                    .clickable(role = Role.Button, onClick = onResetMesh)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .testTag("crop_mesh_reset_chip"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Reset",
                    style = MaterialTheme.typography.labelSmall,
                    color = YapsColors.CandidateAmber,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun CandidateDotButton(
    isSelected: Boolean,
    contentDesc: String,
    testTag: String,
    onClick: () -> Unit,
    dotContent: @Composable (Modifier) -> Unit,
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics {
                selected = isSelected
                contentDescription = contentDesc
            }
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        if (isSelected) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .border(2.dp, YapsColors.OnStudio, CircleShape)
                    .padding(4.dp),
                contentAlignment = Alignment.Center,
            ) {
                dotContent(Modifier.size(20.dp).clip(CircleShape))
            }
        } else {
            dotContent(Modifier.size(18.dp).clip(CircleShape))
        }
    }
}

@Composable
private fun CropPageInteractiveCard(
    page: PageEntry,
    sourceFile: File?,
    isActiveCard: Boolean,
    pageStatus: PageWorkStatus?,
    snapField: SnapTargetField,
    showAllCandidateBoxes: Boolean,
    showPerspectiveGrid: Boolean,
    cropCornerAutoZoom: Boolean,
    edgeSnapHapticsEnabled: Boolean,
    isCurveMode: Boolean,
    onDragStateChanged: (dragging: Boolean, cornerMode: Boolean) -> Unit,
    onUserZoomChanged: (zoomed: Boolean) -> Unit,
    onCommitManualQuad: (NormalizedQuad) -> Unit,
    onCommitDewarpMesh: (DewarpMeshData) -> Unit,
    onLongPressPage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current

    val normRotation = ((page.rotationDegrees % 360) + 360) % 360

    // Load original photo in raw pixel space rotated cleanly by page.rotationDegrees
    val displayBitmap by produceState<Bitmap?>(
        initialValue = null,
        key1 = page.pageId,
        key2 = sourceFile?.absolutePath,
        key3 = normRotation,
    ) {
        val loaded = if (sourceFile != null && sourceFile.isFile) {
            withContext(Dispatchers.IO) {
                val raw = BitmapDecodeUtils.decodeSubsampled(
                    file = sourceFile,
                    maxDim = 1800,
                    applyExifOrientation = false,
                ) ?: return@withContext null
                if (normRotation == 0) {
                    raw
                } else {
                    val m = Matrix().apply { postRotate(normRotation.toFloat()) }
                    val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                    if (rotated !== raw) raw.recycle()
                    rotated
                }
            }
        } else {
            null
        }
        value = loaded
    }

    val externalRawQuad = page.crop.resolvedActiveQuad()
    val externalMesh = page.crop.dewarpMesh?.takeIf { it.isValid() }
    var workingRawQuad by remember(page.pageId) { mutableStateOf(externalRawQuad) }
    var pendingCommittedQuad by remember(page.pageId) { mutableStateOf<NormalizedQuad?>(null) }
    var workingMesh by remember(page.pageId) { mutableStateOf(externalMesh) }
    var pendingCommittedMesh by remember(page.pageId) { mutableStateOf<DewarpMeshData?>(null) }
    var dragTarget by remember(page.pageId) { mutableStateOf<CropDragTarget>(CropDragTarget.None) }
    var snapLockState by remember(page.pageId) { mutableStateOf(SnapLockState.FREE) }
    var lockedEdgeIndex by remember(page.pageId) { mutableIntStateOf(-1) }
    var lastCornerAnchorDisplay by remember(page.pageId) {
        mutableStateOf(NormalizedPoint(0.5f, 0.5f))
    }
    var cornerDragBaseScale by remember(page.pageId) { mutableFloatStateOf(1.0f) }
    var cornerDragBasePan by remember(page.pageId) { mutableStateOf(Offset.Zero) }
    var userZoomScale by remember(page.pageId) { mutableFloatStateOf(1.0f) }
    var userPanOffset by remember(page.pageId) { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    val snapper = remember(page.pageId) { MagneticEdgeSnapper(snapField) }
    LaunchedEffect(snapField) {
        if (dragTarget == CropDragTarget.None) {
            snapper.updateField(snapField)
        }
    }

    // Sync external quad & curved mesh updates WITHOUT snapping back during async commit window!
    LaunchedEffect(externalRawQuad, externalMesh) {
        if (dragTarget == CropDragTarget.None) {
            if (externalMesh != null) {
                workingMesh = externalMesh
                pendingCommittedMesh = null
                workingRawQuad = externalMesh.activeQuad()
                pendingCommittedQuad = null
            } else {
                pendingCommittedMesh = null
                workingMesh = null
                val pending = pendingCommittedQuad
                if (pending == null || externalRawQuad.maxCornerDistanceTo(pending) < 0.002f) {
                    workingRawQuad = externalRawQuad
                    pendingCommittedQuad = null
                }
            }
        }
    }

    // Release active drag & reset pinch-zoom cleanly if card loses focus
    LaunchedEffect(isActiveCard) {
        if (!isActiveCard) {
            if (dragTarget != CropDragTarget.None) {
                dragTarget = CropDragTarget.None
                lastCornerAnchorDisplay = NormalizedPoint(0.5f, 0.5f)
                cornerDragBaseScale = 1.0f
                cornerDragBasePan = Offset.Zero
                snapLockState = SnapLockState.FREE
                lockedEdgeIndex = -1
                snapper.resetDrag()
                onDragStateChanged(false, false)
            }
            if (userZoomScale > 1.01f) {
                userZoomScale = 1.0f
                userPanOffset = Offset.Zero
                cornerDragBaseScale = 1.0f
                cornerDragBasePan = Offset.Zero
                onUserZoomChanged(false)
            }
        }
    }

    val isCornerDragging = dragTarget is CropDragTarget.Corner
    val isCornerPinning = isCornerDragging && cropCornerAutoZoom
    val cornerCenterProgress by animateFloatAsState(
        targetValue = if (isCornerPinning) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 520f),
        label = "cornerCenterProgress",
    )

    // Convert raw quad -> display space (used when workingMesh == null)
    val targetDisplayQuad = remember(workingRawQuad, normRotation) {
        rawQuadToDisplay(workingRawQuad, normRotation)
    }

    // Spring-animate rendered quad for smooth flat candidate switches & magnetic snap
    val tlX by animateFloatAsState(targetDisplayQuad.topLeft.x, QuadSpringSpec, label = "tlX")
    val tlY by animateFloatAsState(targetDisplayQuad.topLeft.y, QuadSpringSpec, label = "tlY")
    val trX by animateFloatAsState(targetDisplayQuad.topRight.x, QuadSpringSpec, label = "trX")
    val trY by animateFloatAsState(targetDisplayQuad.topRight.y, QuadSpringSpec, label = "trY")
    val brX by animateFloatAsState(targetDisplayQuad.bottomRight.x, QuadSpringSpec, label = "brX")
    val brY by animateFloatAsState(targetDisplayQuad.bottomRight.y, QuadSpringSpec, label = "brY")
    val blX by animateFloatAsState(targetDisplayQuad.bottomLeft.x, QuadSpringSpec, label = "blX")
    val blY by animateFloatAsState(targetDisplayQuad.bottomLeft.y, QuadSpringSpec, label = "blY")

    val renderedDisplayQuad = if (isCornerDragging) {
        targetDisplayQuad
    } else {
        NormalizedQuad(
            topLeft = NormalizedPoint(tlX, tlY),
            topRight = NormalizedPoint(trX, trY),
            bottomRight = NormalizedPoint(brX, brY),
            bottomLeft = NormalizedPoint(blX, blY),
        )
    }

    // Exact fitted image rect inside this viewport card
    val imageRect = remember(containerSize, displayBitmap, page.sourceWidth, page.sourceHeight, normRotation) {
        val imgW = displayBitmap?.width
            ?: if (normRotation == 90 || normRotation == 270) page.sourceHeight else page.sourceWidth
        val imgH = displayBitmap?.height
            ?: if (normRotation == 90 || normRotation == 270) page.sourceWidth else page.sourceHeight
        computeFitRect(
            containerW = containerSize.width.toFloat(),
            containerH = containerSize.height.toFloat(),
            imageW = imgW.coerceAtLeast(1).toFloat(),
            imageH = imgH.coerceAtLeast(1).toFloat(),
        )
    }

    // Unified camera transform: smooth centered-crosshair corner zoom with zero frame-0 teleport
    // even when already pinch-zoomed, plus continuous tracking of the adjusted corner underneath '+'.
    val zoomScale: Float
    val zoomTx: Float
    val zoomTy: Float
    if ((isCornerPinning || cornerCenterProgress > 0.001f) &&
        containerSize.width > 0 && containerSize.height > 0 && imageRect.width > 1f
    ) {
        val cx = containerSize.width * 0.5f
        val cy = containerSize.height * 0.5f
        val baseScale = cornerDragBaseScale
        val baseTx = if (baseScale > 1.05f) cx * (1f - baseScale) + cornerDragBasePan.x else 0f
        val baseTy = if (baseScale > 1.05f) cy * (1f - baseScale) + cornerDragBasePan.y else 0f
        zoomScale = lerp(baseScale, maxOf(baseScale, 3.0f), cornerCenterProgress)
        val anchorPx = Offset(
            x = imageRect.left + lastCornerAnchorDisplay.x * imageRect.width,
            y = imageRect.top + lastCornerAnchorDisplay.y * imageRect.height,
        )
        val anchorScreen0 = Offset(
            x = anchorPx.x * baseScale + baseTx,
            y = anchorPx.y * baseScale + baseTy,
        )
        val targetScreen = Offset(
            x = lerp(anchorScreen0.x, cx, cornerCenterProgress),
            y = lerp(anchorScreen0.y, cy, cornerCenterProgress),
        )
        zoomTx = targetScreen.x - anchorPx.x * zoomScale
        zoomTy = targetScreen.y - anchorPx.y * zoomScale
    } else if (userZoomScale > 1.05f && containerSize.width > 0 && containerSize.height > 0) {
        zoomScale = userZoomScale
        val cx = containerSize.width * 0.5f
        val cy = containerSize.height * 0.5f
        zoomTx = cx * (1f - userZoomScale) + userPanOffset.x
        zoomTy = cy * (1f - userZoomScale) + userPanOffset.y
    } else {
        zoomScale = 1.0f
        zoomTx = 0f
        zoomTy = 0f
    }

    val activeMesh = workingMesh?.takeIf { it.isValid() }
    val activeColor = remember(page.crop, activeMesh?.mode) {
        if (activeMesh != null) {
            when (activeMesh.mode) {
                DewarpEngineMode.CLASSICAL_SPLINE,
                DewarpEngineMode.NEURAL_UVDOC,
                -> YapsColors.IridescentCyan
                DewarpEngineMode.NONE -> YapsColors.CandidateCyan
            }
        } else {
            val sel = page.crop.candidates.firstOrNull { it.id == page.crop.activeCandidateId }
            if (page.crop.manualEdited || page.crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID || sel == null) {
                YapsColors.CandidateCyan
            } else {
                YapsColors.colorForCandidate(sel.colorToken)
            }
        }
    }

    val secondaryCandidates: List<Pair<CropCandidate, NormalizedQuad>> = remember(
        page.crop.candidates,
        page.crop.activeCandidateId,
        page.crop.manualEdited,
        activeMesh != null,
        normRotation,
    ) {
        // All candidates (including the active/best one) are drawn dotted so every suggested box
        // stays visible as a snap target even after the solid crop outline is dragged away from it.
        page.crop.candidates
            .map { cand -> cand to rawQuadToDisplay(cand.quad, normRotation) }
    }

    // Extra magnetic snap edges (text-free page edges, spine, frames) not already covered by a
    // candidate box edge, drawn as thin dotted guides so the user can see what an edge drag snaps to.
    val snapGuideSegments: List<Pair<NormalizedPoint, NormalizedPoint>> = remember(
        snapField,
        page.crop.candidates,
        normRotation,
    ) {
        val candEdges = page.crop.candidates.flatMap { cand ->
            val p = cand.quad.asList()
            (0 until 4).map { p[it] to p[(it + 1) % 4] }
        }
        fun coveredByCandidate(seg: SnapLineSegment): Boolean = candEdges.any { (a, b) ->
            val len = a.distanceTo(b)
            if (len < 1e-4f) return@any false
            val nx = -(b.y - a.y) / len
            val ny = (b.x - a.x) / len
            val d1 = kotlin.math.abs((seg.x1 - a.x) * nx + (seg.y1 - a.y) * ny)
            val d2 = kotlin.math.abs((seg.x2 - a.x) * nx + (seg.y2 - a.y) * ny)
            d1 < 0.012f && d2 < 0.012f
        }
        snapField.segments
            .filter { it.source == SnapSegmentSource.EDLINES && it.length >= 0.06f && !coveredByCandidate(it) }
            .map {
                rawPointToDisplay(NormalizedPoint(it.x1, it.y1), normRotation) to
                    rawPointToDisplay(NormalizedPoint(it.x2, it.y2), normRotation)
            }
    }

    // Latest refs for stable pointerInput (never cancels drag mid-gesture on state updates)
    val latestIsActive by rememberUpdatedState(isActiveCard)
    val latestRawQuad by rememberUpdatedState(workingRawQuad)
    val latestMesh by rememberUpdatedState(activeMesh)
    val latestRotation by rememberUpdatedState(normRotation)
    val latestImageRect by rememberUpdatedState(imageRect)
    val latestCropCornerAutoZoom by rememberUpdatedState(cropCornerAutoZoom)
    val latestHapticsEnabled by rememberUpdatedState(edgeSnapHapticsEnabled)
    val latestCurveMode by rememberUpdatedState(isCurveMode)
    val latestZoomScale by rememberUpdatedState(zoomScale)
    val latestZoomTx by rememberUpdatedState(zoomTx)
    val latestZoomTy by rememberUpdatedState(zoomTy)
    val latestUserZoomScale by rememberUpdatedState(userZoomScale)
    val latestUserPanOffset by rememberUpdatedState(userPanOffset)
    val latestContainerSize by rememberUpdatedState(containerSize)
    val latestOnDragChanged by rememberUpdatedState(onDragStateChanged)
    val latestOnUserZoomChanged by rememberUpdatedState(onUserZoomChanged)
    val latestOnCommit by rememberUpdatedState(onCommitManualQuad)
    val latestOnCommitMesh by rememberUpdatedState(onCommitDewarpMesh)
    val latestOnLongPressPage by rememberUpdatedState(onLongPressPage)
    val latestHaptics by rememberUpdatedState(haptics)

    val cornerHitRadiusPx = with(density) { 28.dp.toPx() }
    val edgeHitRadiusPx = with(density) { 26.dp.toPx() }
    val densityScale = density.density.coerceAtLeast(1f)

    fun clampUserPan(raw: Offset, s: Float, cSize: IntSize): Offset {
        if (s <= 1.01f || cSize.width <= 0 || cSize.height <= 0) return Offset.Zero
        val maxX = cSize.width * (s - 1f) * 0.55f
        val maxY = cSize.height * (s - 1f) * 0.55f
        return Offset(raw.x.coerceIn(-maxX, maxX), raw.y.coerceIn(-maxY, maxY))
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(YapsColors.StudioSurface)
            .border(1.dp, YapsColors.StudioBorder, RoundedCornerShape(6.dp))
            .onSizeChanged { containerSize = it }
            // Mouse wheel = the phone's pinch (same focal math), zooming toward the cursor.
            .mouseWheelZoom(page.pageId) { ratio, c ->
                if (!latestIsActive) return@mouseWheelZoom false
                val cur = latestUserZoomScale
                val nextZ = (cur * ratio).coerceIn(1.0f, 4.0f)
                val size = latestContainerSize
                userPanOffset = if (nextZ <= 1.02f) {
                    Offset.Zero
                } else {
                    val focalShift = Offset(
                        x = (size.width * 0.5f - c.x) * (nextZ / cur - 1f),
                        y = (size.height * 0.5f - c.y) * (nextZ / cur - 1f),
                    )
                    clampUserPan(latestUserPanOffset * (nextZ / cur) + focalShift, nextZ, size)
                }
                userZoomScale = if (nextZ <= 1.02f) 1.0f else nextZ
                latestOnUserZoomChanged(userZoomScale > 1.02f)
                true
            }
            .pointerInput(page.pageId) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!latestIsActive) return@awaitEachGesture
                    val rect = latestImageRect
                    if (rect.width <= 1f || rect.height <= 1f) return@awaitEachGesture

                    val rot = latestRotation
                    val startRawQuad = latestRawQuad
                    var currentMesh = latestMesh
                    val curZ = latestZoomScale
                    val curTx = latestZoomTx
                    val curTy = latestZoomTy

                    fun dispNormToScreen(p: NormalizedPoint): Offset = Offset(
                        x = (rect.left + p.x * rect.width) * curZ + curTx,
                        y = (rect.top + p.y * rect.height) * curZ + curTy,
                    )

                    val startDisplayQuad = if (currentMesh != null) {
                        NormalizedQuad(
                            topLeft = rawPointToDisplay(currentMesh.evaluateCropped(0f, 0f), rot),
                            topRight = rawPointToDisplay(currentMesh.evaluateCropped(1f, 0f), rot),
                            bottomRight = rawPointToDisplay(currentMesh.evaluateCropped(1f, 1f), rot),
                            bottomLeft = rawPointToDisplay(currentMesh.evaluateCropped(0f, 1f), rot),
                        )
                    } else {
                        rawQuadToDisplay(startRawQuad, rot)
                    }
                    val dispPts = startDisplayQuad.asList().map(::dispNormToScreen)

                    // Hit-test corners first, then curved/flat edge handles!
                    val target = if (currentMesh != null) {
                        val meshForHit = currentMesh
                        val edgePolylinesPx = List(4) { e ->
                            List(9) { seg ->
                                val s = seg / 8f
                                val rawPt = when (e) {
                                    0 -> meshForHit.evaluateCropped(s, 0f)
                                    1 -> meshForHit.evaluateCropped(1f, s)
                                    2 -> meshForHit.evaluateCropped(1f - s, 1f)
                                    else -> meshForHit.evaluateCropped(0f, 1f - s)
                                }
                                dispNormToScreen(rawPointToDisplay(rawPt, rot))
                            }
                        }
                        val edgeMidsPx = listOf(
                            dispNormToScreen(rawPointToDisplay(meshForHit.evaluateCropped(0.5f, 0f), rot)),
                            dispNormToScreen(rawPointToDisplay(meshForHit.evaluateCropped(1f, 0.5f), rot)),
                            dispNormToScreen(rawPointToDisplay(meshForHit.evaluateCropped(0.5f, 1f), rot)),
                            dispNormToScreen(rawPointToDisplay(meshForHit.evaluateCropped(0f, 0.5f), rot)),
                        )
                        hitTestCurvedCropHandles(
                            touch = down.position,
                            cornersPx = dispPts,
                            edgeMidsPx = edgeMidsPx,
                            edgePolylinesPx = edgePolylinesPx,
                            cornerRadiusPx = cornerHitRadiusPx,
                            edgeRadiusPx = edgeHitRadiusPx,
                        )
                    } else {
                        hitTestCropHandles(
                            touch = down.position,
                            cornersPx = dispPts,
                            cornerRadiusPx = cornerHitRadiusPx,
                            edgeRadiusPx = edgeHitRadiusPx,
                        )
                    }

                    if (target == CropDragTarget.None) {
                        var zoomingOrPanning = latestUserZoomScale > 1.02f
                        if (zoomingOrPanning) down.consume()
                        val startPos = down.position
                        val downInImage = !zoomingOrPanning && rect.contains(startPos)
                        val touchSlop = viewConfiguration.touchSlop
                        var pendingEvent: PointerEvent? = null

                        if (downInImage) {
                            val preLongPress = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                var outcome = 0 // 1 = released, 2 = moved/swipe, 3 = pinch
                                while (outcome == 0) {
                                    val ev = awaitPointerEvent()
                                    val pressed = ev.changes.count { it.pressed }
                                    if (pressed == 0) {
                                        outcome = 1
                                    } else if (pressed >= 2) {
                                        pendingEvent = ev
                                        outcome = 3
                                    } else {
                                        val ch = ev.changes.firstOrNull { it.id == down.id }
                                        if (ch == null || !ch.pressed) {
                                            outcome = 1
                                        } else if ((ch.position - startPos).getDistance() > touchSlop) {
                                            outcome = 2
                                        }
                                    }
                                }
                                outcome
                            }
                            if (preLongPress == null) {
                                latestHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                latestOnLongPressPage()
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    ev.changes.forEach { it.consume() }
                                    if (ev.changes.none { it.pressed }) break
                                }
                                return@awaitEachGesture
                            } else if (preLongPress == 1) {
                                return@awaitEachGesture
                            }
                        }

                        var nextEvent = pendingEvent
                        while (true) {
                            val event = nextEvent ?: awaitPointerEvent()
                            nextEvent = null
                            val pressedCount = event.changes.count { it.pressed }
                            if (pressedCount == 0) break

                            if (pressedCount >= 2) {
                                zoomingOrPanning = true
                                val zChange = event.calculateZoom()
                                val pChange = event.calculatePan()
                                event.changes.forEach { it.consume() }
                                val nextZ = (userZoomScale * zChange).coerceIn(1.0f, 4.0f)
                                val nextPan = if (nextZ <= 1.02f) {
                                    Offset.Zero
                                } else {
                                    val c = event.calculateCentroid(useCurrent = true)
                                    val centerX = latestContainerSize.width * 0.5f
                                    val centerY = latestContainerSize.height * 0.5f
                                    val focalShift = Offset(
                                        x = (centerX - c.x) * (nextZ / userZoomScale - 1f),
                                        y = (centerY - c.y) * (nextZ / userZoomScale - 1f),
                                    )
                                    clampUserPan(userPanOffset * (nextZ / userZoomScale) + focalShift + pChange, nextZ, latestContainerSize)
                                }
                                userZoomScale = if (nextZ <= 1.02f) 1.0f else nextZ
                                userPanOffset = nextPan
                                latestOnUserZoomChanged(userZoomScale > 1.02f)
                            } else if (zoomingOrPanning && userZoomScale > 1.02f) {
                                val pan = event.calculatePan()
                                event.changes.forEach { it.consume() }
                                userPanOffset = clampUserPan(userPanOffset + pan, userZoomScale, latestContainerSize)
                            }
                        }
                        return@awaitEachGesture
                    }

                    down.consume()
                    dragTarget = target
                    var currentRaw = startRawQuad
                    var lastPos = down.position

                    val imgWdp = (rect.width * curZ) / densityScale
                    val imgHdp = (rect.height * curZ) / densityScale
                    val rawVpWdp = if (rot == 90 || rot == 270) imgHdp else imgWdp
                    val rawVpHdp = if (rot == 90 || rot == 270) imgWdp else imgHdp

                    when (target) {
                        is CropDragTarget.Corner -> {
                            // Snapshot base camera at drag start so centering onto '+' has zero frame-0 jump!
                            cornerDragBaseScale = latestUserZoomScale
                            cornerDragBasePan = latestUserPanOffset
                            lastCornerAnchorDisplay = startDisplayQuad.asList()[target.cornerIndex]
                            if (currentMesh == null) {
                                snapper.beginCornerDrag(target.cornerIndex, currentRaw)
                            }
                            snapLockState = SnapLockState.FREE
                            lockedEdgeIndex = -1
                            latestOnDragChanged(true, latestCropCornerAutoZoom)
                            SnapHapticsHelper.triggerCornerGrabTick(view, latestHapticsEnabled)
                        }

                        is CropDragTarget.Edge -> {
                            if (latestCurveMode && currentMesh == null) {
                                currentMesh = DewarpMeshData.fromQuad(startRawQuad, rot)
                                workingMesh = currentMesh
                            } else if (currentMesh == null) {
                                snapper.beginEdgeDrag(
                                    edgeIndex = target.edgeIndex,
                                    currentQuad = currentRaw,
                                    timestampMs = down.uptimeMillis,
                                )
                            }
                            snapLockState = SnapLockState.FREE
                            lockedEdgeIndex = -1
                            latestOnDragChanged(true, false)
                        }

                        CropDragTarget.None -> Unit
                    }

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                                ?: event.changes.firstOrNull()
                                ?: break

                            if (!change.pressed) {
                                change.consume()
                                break
                            }

                            val deltaPx = change.position - lastPos
                            lastPos = change.position
                            change.consume()

                            if (deltaPx == Offset.Zero) continue

                            val meshNow = currentMesh
                            if (meshNow != null) {
                                val z = latestZoomScale.coerceAtLeast(1f)
                                when (target) {
                                    is CropDragTarget.Corner -> {
                                        val (tu, tv) = when (target.cornerIndex) {
                                            0 -> 0f to 0f
                                            1 -> 1f to 0f
                                            2 -> 1f to 1f
                                            else -> 0f to 1f
                                        }
                                        val curRawCorner = meshNow.evaluateCropped(tu, tv)
                                        val curDispCorner = rawPointToDisplay(curRawCorner, rot)
                                        val nextDisp = NormalizedPoint(
                                            x = (curDispCorner.x + deltaPx.x / (z * rect.width)).coerceIn(0f, 1f),
                                            y = (curDispCorner.y + deltaPx.y / (z * rect.height)).coerceIn(0f, 1f),
                                        )
                                        val nextRaw = displayPointToRaw(nextDisp, rot)
                                        val updatedMesh = meshNow.withCornerDelta(
                                            cornerIndex = target.cornerIndex,
                                            dx = nextRaw.x - curRawCorner.x,
                                            dy = nextRaw.y - curRawCorner.y,
                                        )
                                        currentMesh = updatedMesh
                                        workingMesh = updatedMesh
                                        lastCornerAnchorDisplay = rawPointToDisplay(
                                            updatedMesh.evaluateCropped(tu, tv),
                                            rot,
                                        )
                                    }

                                    is CropDragTarget.Edge -> {
                                        if (latestCurveMode) {
                                            val (tu, tv) = when (target.edgeIndex) {
                                                0 -> 0.5f to 0f
                                                1 -> 1f to 0.5f
                                                2 -> 0.5f to 1f
                                                else -> 0f to 0.5f
                                            }
                                            val curMidRaw = meshNow.evaluateCropped(tu, tv)
                                            val curMidDisp = rawPointToDisplay(curMidRaw, rot)
                                            val nextMidDisp = NormalizedPoint(
                                                x = (curMidDisp.x + deltaPx.x / (z * rect.width)).coerceIn(0f, 1f),
                                                y = (curMidDisp.y + deltaPx.y / (z * rect.height)).coerceIn(0f, 1f),
                                            )
                                            val nextMidRaw = displayPointToRaw(nextMidDisp, rot)
                                            val dxRaw = nextMidRaw.x - curMidRaw.x
                                            val dyRaw = nextMidRaw.y - curMidRaw.y
                                            fun clampBend(p: NormalizedPoint) = NormalizedPoint(
                                                x = p.x.coerceIn(-0.25f, 0.25f),
                                                y = p.y.coerceIn(-0.25f, 0.25f),
                                            )
                                            val updatedMesh = when (target.edgeIndex) {
                                                0 -> meshNow.copy(
                                                    topBend = clampBend(
                                                        NormalizedPoint(meshNow.topBend.x + dxRaw, meshNow.topBend.y + dyRaw),
                                                    ),
                                                )
                                                1 -> meshNow.copy(
                                                    rightBend = clampBend(
                                                        NormalizedPoint(meshNow.rightBend.x + dxRaw, meshNow.rightBend.y + dyRaw),
                                                    ),
                                                )
                                                2 -> meshNow.copy(
                                                    bottomBend = clampBend(
                                                        NormalizedPoint(meshNow.bottomBend.x + dxRaw, meshNow.bottomBend.y + dyRaw),
                                                    ),
                                                )
                                                else -> meshNow.copy(
                                                    leftBend = clampBend(
                                                        NormalizedPoint(meshNow.leftBend.x + dxRaw, meshNow.leftBend.y + dyRaw),
                                                    ),
                                                )
                                            }
                                            currentMesh = updatedMesh
                                            workingMesh = updatedMesh
                                        } else {
                                            // Slide cropUv edge smoothly ALONG the predicted curved surface!
                                            val r = meshNow.cropUv.clamped()
                                            val nextUv = when (target.edgeIndex) {
                                                0, 2 -> {
                                                    val dTop = rawPointToDisplay(meshNow.evaluateCropped(0.5f, 0f), rot)
                                                    val dBot = rawPointToDisplay(meshNow.evaluateCropped(0.5f, 1f), rot)
                                                    val vx = (dBot.x - dTop.x) * rect.width * z
                                                    val vy = (dBot.y - dTop.y) * rect.height * z
                                                    val lenSq = (vx * vx + vy * vy).coerceAtLeast(16f)
                                                    val proj = (deltaPx.x * vx + deltaPx.y * vy) / lenSq
                                                    val dv = proj * (r.v1 - r.v0)
                                                    if (target.edgeIndex == 0) {
                                                        r.copy(
                                                            v0 = (r.v0 + dv).coerceIn(
                                                                NormalizedUvRect.MIN_UV,
                                                                r.v1 - NormalizedUvRect.MIN_SPAN,
                                                            ),
                                                        )
                                                    } else {
                                                        r.copy(
                                                            v1 = (r.v1 + dv).coerceIn(
                                                                r.v0 + NormalizedUvRect.MIN_SPAN,
                                                                NormalizedUvRect.MAX_UV,
                                                            ),
                                                        )
                                                    }
                                                }
                                                else -> {
                                                    val dLeft = rawPointToDisplay(meshNow.evaluateCropped(0f, 0.5f), rot)
                                                    val dRight = rawPointToDisplay(meshNow.evaluateCropped(1f, 0.5f), rot)
                                                    val ux = (dRight.x - dLeft.x) * rect.width * z
                                                    val uy = (dRight.y - dLeft.y) * rect.height * z
                                                    val lenSq = (ux * ux + uy * uy).coerceAtLeast(16f)
                                                    val proj = (deltaPx.x * ux + deltaPx.y * uy) / lenSq
                                                    val du = proj * (r.u1 - r.u0)
                                                    if (target.edgeIndex == 3) {
                                                        r.copy(
                                                            u0 = (r.u0 + du).coerceIn(
                                                                NormalizedUvRect.MIN_UV,
                                                                r.u1 - NormalizedUvRect.MIN_SPAN,
                                                            ),
                                                        )
                                                    } else {
                                                        r.copy(
                                                            u1 = (r.u1 + du).coerceIn(
                                                                r.u0 + NormalizedUvRect.MIN_SPAN,
                                                                NormalizedUvRect.MAX_UV,
                                                            ),
                                                        )
                                                    }
                                                }
                                            }.clamped()
                                            val updatedMesh = meshNow.copy(cropUv = nextUv)
                                            currentMesh = updatedMesh
                                            workingMesh = updatedMesh
                                        }
                                    }

                                    CropDragTarget.None -> Unit
                                }
                            } else {
                                when (target) {
                                    is CropDragTarget.Corner -> {
                                        val z = latestZoomScale.coerceAtLeast(1f)
                                        val curDisp = rawQuadToDisplay(currentRaw, rot).asList()[target.cornerIndex]
                                        val nextDisp = NormalizedPoint(
                                            x = (curDisp.x + deltaPx.x / (z * rect.width)).coerceIn(0f, 1f),
                                            y = (curDisp.y + deltaPx.y / (z * rect.height)).coerceIn(0f, 1f),
                                        )
                                        val nextRawPt = displayPointToRaw(nextDisp, rot)
                                        val update = snapper.dragCorner(
                                            currentQuad = currentRaw,
                                            cornerIndex = target.cornerIndex,
                                            targetNorm = nextRawPt,
                                            viewportWidthDp = rawVpWdp,
                                            viewportHeightDp = rawVpHdp,
                                        )
                                        if (update.accepted) {
                                            currentRaw = update.quad
                                            workingRawQuad = currentRaw
                                            lastCornerAnchorDisplay = rawQuadToDisplay(currentRaw, rot)
                                                .asList()[target.cornerIndex]
                                        }
                                    }

                                    is CropDragTarget.Edge -> {
                                        val activeZ = latestZoomScale.coerceAtLeast(1f)
                                        val unzoomedX = (change.position.x - latestZoomTx) / activeZ
                                        val unzoomedY = (change.position.y - latestZoomTy) / activeZ
                                        val fingerDisp = NormalizedPoint(
                                            x = ((unzoomedX - rect.left) / rect.width).coerceIn(0f, 1f),
                                            y = ((unzoomedY - rect.top) / rect.height).coerceIn(0f, 1f),
                                        )
                                        val fingerRaw = displayPointToRaw(fingerDisp, rot)
                                        val update = snapper.dragEdge(
                                            currentQuad = currentRaw,
                                            edgeIndex = target.edgeIndex,
                                            rawFingerNorm = fingerRaw,
                                            viewportWidthDp = rawVpWdp,
                                            viewportHeightDp = rawVpHdp,
                                            timestampMs = change.uptimeMillis,
                                        )
                                        currentRaw = update.quad
                                        workingRawQuad = currentRaw
                                        snapLockState = update.state
                                        lockedEdgeIndex = if (update.state == SnapLockState.LOCKED) {
                                            target.edgeIndex
                                        } else {
                                            -1
                                        }
                                        if (update.shouldTriggerHaptic) {
                                            SnapHapticsHelper.triggerSnapTick(
                                                view = view,
                                                context = context,
                                                enabled = latestHapticsEnabled,
                                            )
                                        }
                                    }

                                    CropDragTarget.None -> Unit
                                }
                            }
                        }
                    } finally {
                        val finalMesh = currentMesh
                        if (target is CropDragTarget.Corner &&
                            latestUserZoomScale > 1.05f &&
                            latestContainerSize.width > 0 &&
                            latestContainerSize.height > 0
                        ) {
                            val cx = latestContainerSize.width * 0.5f
                            val cy = latestContainerSize.height * 0.5f
                            val anchorPx = Offset(
                                x = rect.left + lastCornerAnchorDisplay.x * rect.width,
                                y = rect.top + lastCornerAnchorDisplay.y * rect.height,
                            )
                            val settledPan = clampUserPan(
                                raw = Offset(
                                    x = (cx - anchorPx.x) * latestUserZoomScale,
                                    y = (cy - anchorPx.y) * latestUserZoomScale,
                                ),
                                s = latestUserZoomScale,
                                cSize = latestContainerSize,
                            )
                            userPanOffset = settledPan
                            cornerDragBasePan = settledPan
                        }
                        dragTarget = CropDragTarget.None
                        snapLockState = SnapLockState.FREE
                        lockedEdgeIndex = -1
                        snapper.resetDrag()
                        latestOnDragChanged(false, false)
                        if (finalMesh != null && finalMesh.isValid()) {
                            pendingCommittedMesh = finalMesh
                            workingMesh = finalMesh
                            workingRawQuad = finalMesh.activeQuad()
                            latestOnCommitMesh(finalMesh)
                        } else {
                            pendingCommittedQuad = currentRaw
                            workingRawQuad = currentRaw
                            latestOnCommit(currentRaw)
                        }
                    }
                }
            }
            .testTag(if (isActiveCard) "crop_active_canvas" else "crop_page_card_${page.pageId}"),
    ) {
        // Layer 1: Untouched Raw Photo with FilterQuality.High
        if (displayBitmap != null) {
            Image(
                bitmap = displayBitmap!!.asImageBitmap(),
                contentDescription = "Page photo for cropping",
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = zoomScale
                        scaleY = zoomScale
                        translationX = zoomTx
                        translationY = zoomTy
                    },
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(YapsColors.StudioElevated),
            )
        }

        // Layer 2: Crisp Unscaled Vector Overlay (Curved 6x8 Mesh OR Flat Perspective Quad)
        if (isActiveCard && imageRect.width > 1f && imageRect.height > 1f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                fun toScreen(p: NormalizedPoint): Offset {
                    val baseX = imageRect.left + p.x * imageRect.width
                    val baseY = imageRect.top + p.y * imageRect.height
                    return Offset(
                        x = baseX * zoomScale + zoomTx,
                        y = baseY * zoomScale + zoomTy,
                    )
                }

                // 1. Secondary dashed candidate boxes (hidden during 3.0x corner precision zoom)
                if (showAllCandidateBoxes && zoomScale < 1.15f) {
                    val dashEffect = PathEffect.dashPathEffect(
                        floatArrayOf(5.dp.toPx(), 4.dp.toPx()),
                        0f,
                    )
                    // 1a. Thin dotted snap-edge guides (dark halo + white dots for contrast on paper & desk)
                    val guideDash = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 3.dp.toPx()), 0f)
                    for ((a, b) in snapGuideSegments) {
                        val s = toScreen(a)
                        val e = toScreen(b)
                        drawLine(
                            color = Color.Black.copy(alpha = 0.35f),
                            start = s,
                            end = e,
                            strokeWidth = 2.2.dp.toPx(),
                            pathEffect = guideDash,
                        )
                        drawLine(
                            color = Color.White.copy(alpha = 0.80f),
                            start = s,
                            end = e,
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = guideDash,
                        )
                    }
                    for ((cand, candDispQuad) in secondaryCandidates) {
                        val pts = candDispQuad.asList().map(::toScreen)
                        val p = Path().apply {
                            moveTo(pts[0].x, pts[0].y)
                            lineTo(pts[1].x, pts[1].y)
                            lineTo(pts[2].x, pts[2].y)
                            lineTo(pts[3].x, pts[3].y)
                            close()
                        }
                        drawPath(
                            path = p,
                            color = YapsColors.colorForCandidate(cand.colorToken).copy(alpha = 0.70f),
                            style = Stroke(
                                width = 1.25.dp.toPx(),
                                pathEffect = dashEffect,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                }

                if (activeMesh != null) {
                    fun meshScreen(tu: Float, tv: Float): Offset {
                        val rawPt = activeMesh.evaluateCropped(tu, tv)
                        return toScreen(rawPointToDisplay(rawPt, normRotation))
                    }

                    // 2a. Curved 6x8 alignment grid (6 cols, 8 rows, thicker horizontal baseline curves!)
                    if (showPerspectiveGrid) {
                        val hGridColor = activeColor.copy(alpha = if (isCornerDragging) 0.44f else 0.62f)
                        val vGridColor = activeColor.copy(alpha = if (isCornerDragging) 0.25f else 0.36f)
                        val hGridStroke = 1.35.dp.toPx()
                        val vGridStroke = 0.75.dp.toPx()
                        val segs = 16

                        for (c in 1 until 6) {
                            val u = c / 6f
                            val vPath = Path()
                            for (s in 0..segs) {
                                val pt = meshScreen(u, s.toFloat() / segs)
                                if (s == 0) vPath.moveTo(pt.x, pt.y) else vPath.lineTo(pt.x, pt.y)
                            }
                            drawPath(
                                path = vPath,
                                color = vGridColor,
                                style = Stroke(width = vGridStroke, cap = StrokeCap.Round),
                            )
                        }
                        for (r in 1 until 8) {
                            val v = r / 8f
                            val hPath = Path()
                            for (s in 0..segs) {
                                val pt = meshScreen(s.toFloat() / segs, v)
                                if (s == 0) hPath.moveTo(pt.x, pt.y) else hPath.lineTo(pt.x, pt.y)
                            }
                            drawPath(
                                path = hPath,
                                color = hGridColor,
                                style = Stroke(width = hGridStroke, cap = StrokeCap.Round),
                            )
                        }
                    }

                    // 3a. Curved Outer Boundary Path (16 segments per edge)
                    val boundarySegs = 16
                    val curvedPath = Path()
                    val firstCorner = meshScreen(0f, 0f)
                    curvedPath.moveTo(firstCorner.x, firstCorner.y)
                    for (i in 1..boundarySegs) {
                        val p = meshScreen(i.toFloat() / boundarySegs, 0f)
                        curvedPath.lineTo(p.x, p.y)
                    }
                    for (i in 1..boundarySegs) {
                        val p = meshScreen(1f, i.toFloat() / boundarySegs)
                        curvedPath.lineTo(p.x, p.y)
                    }
                    for (i in 1..boundarySegs) {
                        val p = meshScreen(1f - i.toFloat() / boundarySegs, 1f)
                        curvedPath.lineTo(p.x, p.y)
                    }
                    for (i in 1..boundarySegs) {
                        val p = meshScreen(0f, 1f - i.toFloat() / boundarySegs)
                        curvedPath.lineTo(p.x, p.y)
                    }
                    curvedPath.close()

                    if (!isCornerPinning) {
                        drawPath(
                            path = curvedPath,
                            color = activeColor.copy(alpha = 0.06f),
                        )
                    }
                    drawPath(
                        path = curvedPath,
                        color = activeColor,
                        style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round),
                    )

                    val activePts = listOf(
                        meshScreen(0f, 0f),
                        meshScreen(1f, 0f),
                        meshScreen(1f, 1f),
                        meshScreen(0f, 1f),
                    )

                    if (isCornerPinning) {
                        val cIdx = (dragTarget as CropDragTarget.Corner).cornerIndex
                        drawCornerPrecisionReticle(center = activePts[cIdx], accentColor = activeColor)
                    } else {
                        val pillW = if (isCurveMode) 28.dp.toPx() else 24.dp.toPx()
                        val pillH = if (isCurveMode) 8.dp.toPx() else 6.dp.toPx()
                        val pillCorner = CornerRadius(pillH * 0.5f, pillH * 0.5f)
                        val pillStroke = 1.6.dp.toPx()

                        for (e in 0 until 4) {
                            val (mid, tanA, tanB) = when (e) {
                                0 -> Triple(meshScreen(0.5f, 0f), meshScreen(0.45f, 0f), meshScreen(0.55f, 0f))
                                1 -> Triple(meshScreen(1f, 0.5f), meshScreen(1f, 0.45f), meshScreen(1f, 0.55f))
                                2 -> Triple(meshScreen(0.5f, 1f), meshScreen(0.55f, 1f), meshScreen(0.45f, 1f))
                                else -> Triple(meshScreen(0f, 0.5f), meshScreen(0f, 0.55f), meshScreen(0f, 0.45f))
                            }
                            val angleDeg = (atan2((tanB.y - tanA.y).toDouble(), (tanB.x - tanA.x).toDouble()) * (180.0 / PI)).toFloat()
                            rotate(degrees = angleDeg, pivot = mid) {
                                val topLeft = Offset(mid.x - pillW * 0.5f, mid.y - pillH * 0.5f)
                                drawRoundRect(
                                    color = if (isCurveMode) YapsColors.PrimaryContainer else Color.White,
                                    topLeft = topLeft,
                                    size = Size(pillW, pillH),
                                    cornerRadius = pillCorner,
                                )
                                drawRoundRect(
                                    color = if (isCurveMode) YapsColors.Primary else activeColor,
                                    topLeft = topLeft,
                                    size = Size(pillW, pillH),
                                    cornerRadius = pillCorner,
                                    style = Stroke(width = pillStroke),
                                )
                            }
                        }

                        val cornerR = 6.dp.toPx()
                        val cornerStroke = 2.dp.toPx()
                        for (pt in activePts) {
                            drawCircle(color = activeColor, radius = cornerR, center = pt)
                            drawCircle(
                                color = Color.White,
                                radius = cornerR,
                                center = pt,
                                style = Stroke(width = cornerStroke),
                            )
                        }
                    }
                } else {
                    // 2b. Perspective-Projected 6x8 Alignment Grid for flat quadrilateral
                    if (showPerspectiveGrid) {
                        val grid = PerspectiveWarpEngine.computeProjectedGridLines(
                            quad = renderedDisplayQuad,
                            cols = 6,
                            rows = 8,
                        )
                        val hGridColor = activeColor.copy(alpha = if (isCornerPinning) 0.42f else 0.58f)
                        val vGridColor = activeColor.copy(alpha = if (isCornerPinning) 0.24f else 0.34f)
                        val hGridStroke = 1.25.dp.toPx()
                        val vGridStroke = 0.75.dp.toPx()
                        for (seg in grid.verticalLines) {
                            drawLine(
                                color = vGridColor,
                                start = toScreen(seg.start),
                                end = toScreen(seg.end),
                                strokeWidth = vGridStroke,
                            )
                        }
                        for (seg in grid.horizontalLines) {
                            drawLine(
                                color = hGridColor,
                                start = toScreen(seg.start),
                                end = toScreen(seg.end),
                                strokeWidth = hGridStroke,
                            )
                        }
                    }

                    val activePts = renderedDisplayQuad.asList().map(::toScreen)

                    // 3b. Active Quadrilateral Fill + Border
                    val activePath = Path().apply {
                        moveTo(activePts[0].x, activePts[0].y)
                        lineTo(activePts[1].x, activePts[1].y)
                        lineTo(activePts[2].x, activePts[2].y)
                        lineTo(activePts[3].x, activePts[3].y)
                        close()
                    }
                    if (!isCornerPinning) {
                        drawPath(
                            path = activePath,
                            color = activeColor.copy(alpha = 0.06f),
                        )
                    }
                    drawPath(
                        path = activePath,
                        color = activeColor,
                        style = Stroke(
                            width = 2.dp.toPx(),
                            join = StrokeJoin.Round,
                        ),
                    )

                    // 4. Magnetic Edge Snap Glow Pulse + 14dp Perpendicular White Endpoint Ticks
                    if (snapLockState == SnapLockState.LOCKED && lockedEdgeIndex in 0..3) {
                        val pA = activePts[lockedEdgeIndex]
                        val pB = activePts[(lockedEdgeIndex + 1) % 4]
                        drawMagneticSnapPulse(pA = pA, pB = pB)
                    }

                    // 5. Corner Precision '+' Reticle OR Standard Handles
                    if (isCornerPinning) {
                        val cIdx = (dragTarget as CropDragTarget.Corner).cornerIndex
                        drawCornerPrecisionReticle(center = activePts[cIdx], accentColor = activeColor)
                    } else {
                        val pillW = if (isCurveMode) 28.dp.toPx() else 24.dp.toPx()
                        val pillH = if (isCurveMode) 8.dp.toPx() else 6.dp.toPx()
                        val pillCorner = CornerRadius(pillH * 0.5f, pillH * 0.5f)
                        val pillStroke = 1.5.dp.toPx()

                        for (e in 0 until 4) {
                            if (snapLockState == SnapLockState.LOCKED && lockedEdgeIndex == e) continue
                            val a = activePts[e]
                            val b = activePts[(e + 1) % 4]
                            val mid = Offset((a.x + b.x) * 0.5f, (a.y + b.y) * 0.5f)
                            val angleDeg = (atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble()) * (180.0 / PI)).toFloat()
                            rotate(degrees = angleDeg, pivot = mid) {
                                val topLeft = Offset(mid.x - pillW * 0.5f, mid.y - pillH * 0.5f)
                                drawRoundRect(
                                    color = if (isCurveMode) YapsColors.PrimaryContainer else Color.White,
                                    topLeft = topLeft,
                                    size = Size(pillW, pillH),
                                    cornerRadius = pillCorner,
                                )
                                drawRoundRect(
                                    color = if (isCurveMode) YapsColors.Primary else activeColor,
                                    topLeft = topLeft,
                                    size = Size(pillW, pillH),
                                    cornerRadius = pillCorner,
                                    style = Stroke(width = pillStroke),
                                )
                            }
                        }

                        val cornerR = if (snapLockState == SnapLockState.LOCKED) 5.dp.toPx() else 6.dp.toPx()
                        val cornerStroke = 2.dp.toPx()
                        for (pt in activePts) {
                            drawCircle(
                                color = activeColor,
                                radius = cornerR,
                                center = pt,
                            )
                            drawCircle(
                                color = Color.White,
                                radius = cornerR,
                                center = pt,
                                style = Stroke(width = cornerStroke),
                            )
                        }
                    }
                }
            }
        }

        // Layer 3: Localized Non-Blocking Per-Page Status Chip (NEVER full-screen blocking!)
        if (pageStatus?.inProgress == true) {
            PerPageStatusChip(
                label = statusLabelForStage(pageStatus.stage),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
                    .testTag("crop_page_status_${page.pageId}"),
            )
        }

        // Layer 4: Top-Right Scale Tag during Corner Auto-Zoom or User Pinch-to-Zoom (tap to reset!)
        AnimatedVisibility(
            visible = isCornerDragging || zoomScale > 1.05f,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.85f))
                    .border(1.dp, YapsColors.StudioBorder, RoundedCornerShape(4.dp))
                    .clickable(enabled = !isCornerDragging && userZoomScale > 1.02f) {
                        userZoomScale = 1.0f
                        userPanOffset = Offset.Zero
                        cornerDragBaseScale = 1.0f
                        cornerDragBasePan = Offset.Zero
                        onUserZoomChanged(false)
                    }
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .testTag("crop_zoom_badge"),
            ) {
                Text(
                    text = if (!isCornerDragging && userZoomScale > 1.02f) {
                        String.format(java.util.Locale.US, "%.1f× · Reset", zoomScale)
                    } else {
                        String.format(java.util.Locale.US, "%.1f×", zoomScale)
                    },
                    style = LocalYapsMono.current.monoSm,
                    color = YapsColors.OnStudio,
                )
            }
        }
    }
}

private fun DrawScope.drawMagneticSnapPulse(
    pA: Offset,
    pB: Offset,
) {
    // 9dp outer cyan glow at 35% alpha
    drawLine(
        color = YapsColors.CandidateCyan.copy(alpha = 0.35f),
        start = pA,
        end = pB,
        strokeWidth = 9.dp.toPx(),
        cap = StrokeCap.Round,
    )
    // 3dp bright cyan core
    drawLine(
        color = YapsColors.CandidateCyan,
        start = pA,
        end = pB,
        strokeWidth = 3.dp.toPx(),
        cap = StrokeCap.Round,
    )
    // 14dp crisp white perpendicular endpoint tick marks at both ends of snapped edge
    val dx = pB.x - pA.x
    val dy = pB.y - pA.y
    val len = hypot(dx, dy).coerceAtLeast(1f)
    val nx = -dy / len
    val ny = dx / len
    val halfTick = 7.dp.toPx()
    val tickStroke = 1.75.dp.toPx()

    drawLine(
        color = Color.White,
        start = Offset(pA.x - nx * halfTick, pA.y - ny * halfTick),
        end = Offset(pA.x + nx * halfTick, pA.y + ny * halfTick),
        strokeWidth = tickStroke,
    )
    drawLine(
        color = Color.White,
        start = Offset(pB.x - nx * halfTick, pB.y - ny * halfTick),
        end = Offset(pB.x + nx * halfTick, pB.y + ny * halfTick),
        strokeWidth = tickStroke,
    )
}

/**
 * Unobstructed Dual-Contrast '+' Crosshair Reticle with 10dp hollow center gap
 * (arms 5dp..20dp from center, 2.5dp dark under-stroke + 1.25dp crisp white over-stroke)
 * and a subtle translucent halo centered directly on the actual corner handle.
 */
private fun DrawScope.drawCornerPrecisionReticle(
    center: Offset,
    accentColor: Color,
) {
    val gap = 5.dp.toPx()      // 10dp total hollow center gap
    val outer = 20.dp.toPx()   // arms span 5dp..20dp from center
    val darkStroke = 2.5.dp.toPx()
    val whiteStroke = 1.25.dp.toPx()
    val darkColor = YapsColors.StudioCanvas.copy(alpha = 0.78f)

    // Subtle halo directly around the actual corner so touch target == visual corner
    drawCircle(
        color = accentColor.copy(alpha = 0.14f),
        radius = 16.dp.toPx(),
        center = center,
    )
    drawCircle(
        color = accentColor.copy(alpha = 0.55f),
        radius = 16.dp.toPx(),
        center = center,
        style = Stroke(width = 1.dp.toPx()),
    )

    fun drawArms(color: Color, strokeWidth: Float) {
        drawLine(color, Offset(center.x, center.y - outer), Offset(center.x, center.y - gap), strokeWidth, StrokeCap.Square)
        drawLine(color, Offset(center.x, center.y + gap), Offset(center.x, center.y + outer), strokeWidth, StrokeCap.Square)
        drawLine(color, Offset(center.x - outer, center.y), Offset(center.x - gap, center.y), strokeWidth, StrokeCap.Square)
        drawLine(color, Offset(center.x + gap, center.y), Offset(center.x + outer, center.y), strokeWidth, StrokeCap.Square)
    }

    drawArms(darkColor, darkStroke)
    drawArms(Color.White, whiteStroke)
}

@Composable
private fun DewarpAllConfirmationCard(
    engineMode: DewarpEngineMode,
    pageCount: Int,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    val titleText = "Dewarp all $pageCount ${if (pageCount == 1) "page" else "pages"}?"
    val subtitleText = "Skips flat or non-text pages"
    val confirmLabel = "Dewarp All"

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("crop_unskew_all_dialog"),
        shape = RoundedCornerShape(8.dp),
        color = YapsColors.StudioElevated,
        border = BorderStroke(1.dp, YapsColors.StudioBorder),
        shadowElevation = 8.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleMedium,
                    color = YapsColors.OnStudio,
                )
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = YapsColors.StudioMuted,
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
                    modifier = Modifier.testTag("crop_unskew_all_cancel"),
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelMedium,
                        color = YapsColors.StudioMuted,
                    )
                }

                Button(
                    onClick = onConfirm,
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("crop_unskew_all_confirm"),
                ) {
                    Text(
                        text = confirmLabel,
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CropBottomToolBar(
    dewarpActive: Boolean,
    showAllBoxes: Boolean,
    fullFrameHighlighted: Boolean,
    onDewarpTap: () -> Unit,
    onDewarpLongPress: () -> Unit,
    onToggleBoxes: () -> Unit,
    onRotate: () -> Unit,
    onFullFrame: () -> Unit,
    onDelete: () -> Unit,
) {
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

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 1. Dewarp (Classical Curved-Baseline Spline, 1 clock — tap = page, long-press = all)
            DewarpToolButton(
                label = "Dewarp",
                clocks = 1,
                icon = Icons.Rounded.AutoAwesome,
                accentColor = YapsColors.IridescentCyan,
                highlighted = dewarpActive,
                testTag = "crop_tool_unskew",
                onTap = onDewarpTap,
                onLongPress = onDewarpLongPress,
                modifier = Modifier.weight(1f),
            )

            // 2. Boxes
            CropToolButton(
                label = "Boxes",
                icon = Icons.Outlined.SelectAll,
                tint = if (showAllBoxes) YapsColors.CandidateCyan else YapsColors.OnStudio,
                highlighted = showAllBoxes,
                testTag = "crop_tool_boxes",
                onClick = onToggleBoxes,
                modifier = Modifier.weight(1f),
            )

            // 4. Rotate
            CropToolButton(
                label = "Rotate",
                icon = Icons.Rounded.Rotate90DegreesCw,
                tint = YapsColors.OnStudio,
                highlighted = false,
                testTag = "crop_tool_rotate",
                onClick = onRotate,
                modifier = Modifier.weight(1f),
            )

            // 5. Full (Toggle: expands to full frame or restores previous crop + curved mesh)
            CropToolButton(
                label = "Full",
                icon = Icons.Rounded.CropFree,
                tint = if (fullFrameHighlighted) YapsColors.CandidateCyan else YapsColors.OnStudio,
                highlighted = fullFrameHighlighted,
                testTag = "crop_tool_full",
                onClick = onFullFrame,
                modifier = Modifier.weight(1f),
            )

            // 6. Delete
            CropToolButton(
                label = "Delete",
                icon = Icons.Outlined.DeleteOutline,
                tint = YapsColors.Danger,
                highlighted = false,
                testTag = "crop_tool_delete",
                onClick = onDelete,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DewarpToolButton(
    label: String,
    clocks: Int,
    icon: ImageVector,
    accentColor: Color,
    highlighted: Boolean,
    testTag: String,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val contentColor = if (highlighted) accentColor else YapsColors.OnStudio
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (highlighted) YapsColors.StudioElevated else Color.Transparent)
            .combinedClickable(
                onClick = onTap,
                onLongClick = onLongPress,
            )
            .padding(vertical = 6.dp, horizontal = 2.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = clockEmojiBadge(clocks),
            fontSize = 8.sp,
            lineHeight = 9.sp,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 1.dp, end = 2.dp),
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = contentColor,
                modifier = Modifier.size(19.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                color = contentColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

@Composable
private fun CropToolButton(
    label: String,
    icon: ImageVector,
    tint: Color,
    highlighted: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (highlighted) YapsColors.StudioElevated else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 2.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(19.dp),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
            color = tint,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
        )
    }
}

private fun hitTestCurvedCropHandles(
    touch: Offset,
    cornersPx: List<Offset>,
    edgeMidsPx: List<Offset>,
    edgePolylinesPx: List<List<Offset>>,
    cornerRadiusPx: Float,
    edgeRadiusPx: Float,
): CropDragTarget {
    var bestCorner = -1
    var bestCornerDist = cornerRadiusPx
    for (i in 0 until 4) {
        val d = hypot(touch.x - cornersPx[i].x, touch.y - cornersPx[i].y)
        if (d <= bestCornerDist) {
            bestCornerDist = d
            bestCorner = i
        }
    }
    if (bestCorner >= 0) return CropDragTarget.Corner(bestCorner)

    var bestEdge = -1
    var bestEdgeDist = edgeRadiusPx
    for (e in 0 until 4) {
        val mid = edgeMidsPx[e]
        var dist = hypot(touch.x - mid.x, touch.y - mid.y)
        val poly = edgePolylinesPx[e]
        for (i in 1 until poly.size - 2) {
            val dSeg = pointToSegmentDistance(touch, poly[i], poly[i + 1], minT = 0f, maxT = 1f)
            if (dSeg < dist) dist = dSeg
        }
        if (dist <= bestEdgeDist) {
            bestEdgeDist = dist
            bestEdge = e
        }
    }
    if (bestEdge >= 0) return CropDragTarget.Edge(bestEdge)

    return CropDragTarget.None
}

private fun hitTestCropHandles(
    touch: Offset,
    cornersPx: List<Offset>,
    cornerRadiusPx: Float,
    edgeRadiusPx: Float,
): CropDragTarget {
    // 1. Corners get strict top priority
    var bestCorner = -1
    var bestCornerDist = cornerRadiusPx
    for (i in 0 until 4) {
        val d = hypot(touch.x - cornersPx[i].x, touch.y - cornersPx[i].y)
        if (d <= bestCornerDist) {
            bestCornerDist = d
            bestCorner = i
        }
    }
    if (bestCorner >= 0) return CropDragTarget.Corner(bestCorner)

    // 2. Edge midpoint pills + interior 70% segment bands
    var bestEdge = -1
    var bestEdgeDist = edgeRadiusPx
    for (e in 0 until 4) {
        val a = cornersPx[e]
        val b = cornersPx[(e + 1) % 4]
        val mid = Offset((a.x + b.x) * 0.5f, (a.y + b.y) * 0.5f)
        val midDist = hypot(touch.x - mid.x, touch.y - mid.y)
        val segDist = pointToSegmentDistance(touch, a, b, minT = 0.15f, maxT = 0.85f)
        val dist = minOf(midDist, segDist)
        if (dist <= bestEdgeDist) {
            bestEdgeDist = dist
            bestEdge = e
        }
    }
    if (bestEdge >= 0) return CropDragTarget.Edge(bestEdge)

    return CropDragTarget.None
}

private fun pointToSegmentDistance(
    p: Offset,
    a: Offset,
    b: Offset,
    minT: Float,
    maxT: Float,
): Float {
    val abX = b.x - a.x
    val abY = b.y - a.y
    val lenSq = abX * abX + abY * abY
    if (lenSq < 1e-4f) return Float.MAX_VALUE
    val t = ((p.x - a.x) * abX + (p.y - a.y) * abY) / lenSq
    if (t !in minT..maxT) return Float.MAX_VALUE
    val projX = a.x + t * abX
    val projY = a.y + t * abY
    return hypot(p.x - projX, p.y - projY)
}

private fun computeFitRect(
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

private fun rawPointToDisplay(p: NormalizedPoint, rotationCw: Int): NormalizedPoint = when (rotationCw) {
    90 -> NormalizedPoint(1f - p.y, p.x)
    180 -> NormalizedPoint(1f - p.x, 1f - p.y)
    270 -> NormalizedPoint(p.y, 1f - p.x)
    else -> p
}

private fun displayPointToRaw(p: NormalizedPoint, rotationCw: Int): NormalizedPoint = when (rotationCw) {
    90 -> NormalizedPoint(p.y, 1f - p.x)
    180 -> NormalizedPoint(1f - p.x, 1f - p.y)
    270 -> NormalizedPoint(1f - p.y, p.x)
    else -> p
}

private fun rawQuadToDisplay(quad: NormalizedQuad, rotationCw: Int): NormalizedQuad = NormalizedQuad(
    topLeft = rawPointToDisplay(quad.topLeft, rotationCw),
    topRight = rawPointToDisplay(quad.topRight, rotationCw),
    bottomRight = rawPointToDisplay(quad.bottomRight, rotationCw),
    bottomLeft = rawPointToDisplay(quad.bottomLeft, rotationCw),
)

private fun statusLabelForStage(stage: PageWorkStage?): String = when (stage) {
    PageWorkStage.BOXING -> "Detecting..."
    PageWorkStage.TEXT_UNSKEW -> "Unskewing..."
    PageWorkStage.FINGER_DETECT -> "Detecting..."
    PageWorkStage.CONTENT_DETECT -> "Finding content..."
    PageWorkStage.FINGER_INPAINT -> "Inpainting..."
    PageWorkStage.FILTER_RENDER -> "Rendering..."
    PageWorkStage.EXPORT_ENCODE -> "Encoding..."
    null -> "Working..."
}
