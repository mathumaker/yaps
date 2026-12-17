package io.github.mathumaker.yaps.ui.editor.arrange

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import io.github.mathumaker.yaps.ui.editor.ArrangeTabCallbacks
import io.github.mathumaker.yaps.ui.editor.EditorUiState
import io.github.mathumaker.yaps.ui.editor.ctrlWheelSteps
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private data class InsertionSlot(
    val insertBeforeIndex: Int,
    val lineX: Float,
    val lineTop: Float,
    val lineBottom: Float,
)

private data class CaughtDragState(
    val caughtPageIds: List<String>,
    val pointerLocal: Offset,
    val insertionSlot: InsertionSlot?,
)

private sealed interface PreGestureResult {
    data object Tap : PreGestureResult
    data class SlideSelect(val currentPos: Offset) : PreGestureResult
    data object VerticalScroll : PreGestureResult
}

/** Most pages per row in Arrange (1-3 from the buttons, more with Ctrl + mouse wheel on the PC). */
const val MAX_ARRANGE_COLUMNS = 10

@Composable
fun ArrangeTabContent(
    state: EditorUiState,
    callbacks: ArrangeTabCallbacks,
    onLongPressPage: (String) -> Unit = {},
    onDismissPageActionPopup: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val pages = state.activePages
    val mono = LocalYapsMono.current
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val gridState = rememberLazyGridState()

    val itemRects = remember { mutableStateMapOf<String, Rect>() }
    var containerRootOffset by remember { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    var caughtDrag by remember { mutableStateOf<CaughtDragState?>(null) }
    var autoScrollVelocityPx by remember { mutableFloatStateOf(0f) }

    // Keep fresh references inside long-lived pointerInput coroutine without restarting mid-gesture.
    val latestPages by rememberUpdatedState(pages)
    val latestSelectedIds by rememberUpdatedState(state.selectedArrangeIds)
    val latestCallbacks by rememberUpdatedState(callbacks)
    val latestOnLongPressPage by rememberUpdatedState(onLongPressPage)
    val latestOnDismissPageActionPopup by rememberUpdatedState(onDismissPageActionPopup)
    val latestHaptics by rememberUpdatedState(haptics)

    val gridGapPx = with(density) { 12.dp.toPx() }
    val edgeScrollZonePx = with(density) { 56.dp.toPx() }
    val maxAutoScrollPerTickPx = with(density) { 18.dp.toPx() }

    // Continuous edge auto-scrolling during Slide-Select or Drag-Reorder.
    LaunchedEffect(autoScrollVelocityPx) {
        if (abs(autoScrollVelocityPx) < 0.5f) return@LaunchedEffect
        while (true) {
            gridState.scrollBy(autoScrollVelocityPx)
            delay(16L)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(YapsColors.StudioCanvas),
    ) {
        // Grid Header with hint + [ 1 | 2 | 3 ] Column-Density Toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Tap & slide to select · Long-press to catch & move",
                style = MaterialTheme.typography.labelSmall,
                color = YapsColors.StudioMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            // [ 1 | 2 | 3 ] Segmented column-density control
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(YapsColors.StudioElevated)
                    .border(1.dp, YapsColors.StudioBorder, RoundedCornerShape(6.dp))
                    .padding(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // More per row (up to MAX_ARRANGE_COLUMNS) with Ctrl + mouse wheel on the PC.
                for (col in 1..3) {
                    val active = state.arrangeColumns == col
                    Box(
                        modifier = Modifier
                            .width(28.dp)
                            .height(24.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (active) YapsColors.Primary else Color.Transparent)
                            .clickable(role = Role.RadioButton) {
                                callbacks.onSetColumns(col)
                            }
                            .testTag("arrange_cols_$col"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = col.toString(),
                            style = mono.monoSm,
                            color = if (active) YapsColors.OnPrimary else YapsColors.StudioMuted,
                        )
                    }
                }
            }
        }

        // Main interactive grid + drag/insertion overlay + floating selection pill
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (pages.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No pages to arrange",
                        style = MaterialTheme.typography.bodyMedium,
                        color = YapsColors.StudioMuted,
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        // PC: Ctrl + wheel = more / fewer pages per row (wheel down shows more).
                        .ctrlWheelSteps(Unit) { steps -> latestCallbacks.onStepColumns(steps) }
                        .onGloballyPositioned { coords ->
                            containerRootOffset = coords.positionInRoot()
                            containerSize = coords.size
                        }
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(
                                    requireUnconsumed = false,
                                    pass = PointerEventPass.Initial,
                                )
                                val startPos = down.position
                                val startPageId = hitTestTilePageId(
                                    localPos = startPos,
                                    itemRects = itemRects,
                                    pages = latestPages,
                                ) ?: return@awaitEachGesture

                                val touchSlop = viewConfiguration.touchSlop
                                val longPressMs = viewConfiguration.longPressTimeoutMillis

                                // Wait for tap release, horizontal slide-select, vertical scroll, or long-press timeout.
                                val preResult: PreGestureResult? = withTimeoutOrNull(longPressMs) {
                                    var result: PreGestureResult? = null
                                    while (result == null) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val change = event.changes.firstOrNull { it.id == down.id }
                                        if (change == null || !change.pressed) {
                                            change?.consume()
                                            result = PreGestureResult.Tap
                                        } else {
                                            val dx = change.position.x - startPos.x
                                            val dy = change.position.y - startPos.y
                                            if (hypot(dx, dy) > touchSlop) {
                                                if (abs(dx) > abs(dy) * 1.05f) {
                                                    change.consume()
                                                    result = PreGestureResult.SlideSelect(change.position)
                                                } else {
                                                    // Vertical scroll: leave unconsumed for LazyVerticalGrid!
                                                    result = PreGestureResult.VerticalScroll
                                                }
                                            }
                                        }
                                    }
                                    result
                                }

                                when (preResult) {
                                    PreGestureResult.Tap -> {
                                        latestCallbacks.onToggleSelection(startPageId)
                                    }

                                    PreGestureResult.VerticalScroll -> {
                                        // Handled natively by LazyVerticalGrid.
                                    }

                                    is PreGestureResult.SlideSelect -> {
                                        // Tap-and-Slide Multi-Select across contiguous page indices
                                        val snapshotPages = latestPages
                                        val anchorIndex = snapshotPages.indexOfFirst { it.pageId == startPageId }
                                        if (anchorIndex < 0) return@awaitEachGesture

                                        val initialSelection = latestSelectedIds.toList()
                                        val addingMode = startPageId !in initialSelection
                                        var lastHoverIdx = -1

                                        fun applyRangeAt(pos: Offset) {
                                            val hoveredId = hitTestTilePageId(pos, itemRects, latestPages)
                                                ?: return
                                            val hoverIdx = latestPages.indexOfFirst { it.pageId == hoveredId }
                                            if (hoverIdx < 0 || hoverIdx == lastHoverIdx) return
                                            lastHoverIdx = hoverIdx
                                            val pagesNow = latestPages
                                            val rangeIds = if (hoverIdx >= anchorIndex) {
                                                (anchorIndex..hoverIdx).map { pagesNow[it].pageId }
                                            } else {
                                                (anchorIndex downTo hoverIdx).map { pagesNow[it].pageId }
                                            }
                                            val updated = if (addingMode) {
                                                (initialSelection + rangeIds).distinct()
                                            } else {
                                                val removeSet = rangeIds.toSet()
                                                initialSelection.filterNot { it in removeSet }
                                            }
                                            latestCallbacks.onSetSelection(updated)
                                            latestHaptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }

                                        applyRangeAt(startPos)
                                        applyRangeAt(preResult.currentPos)

                                        try {
                                            while (true) {
                                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                                val change = event.changes.firstOrNull { it.id == down.id }
                                                if (change == null || !change.pressed) {
                                                    change?.consume()
                                                    break
                                                }
                                                change.consume()
                                                applyRangeAt(change.position)
                                                autoScrollVelocityPx = computeEdgeScrollVelocity(
                                                    y = change.position.y,
                                                    viewportHeight = containerSize.height.toFloat(),
                                                    zonePx = edgeScrollZonePx,
                                                    maxSpeedPx = maxAutoScrollPerTickPx,
                                                )
                                            }
                                        } finally {
                                            autoScrollVelocityPx = 0f
                                        }
                                    }

                                    null -> {
                                        // Long-Press Timeout reached:
                                        // Open the in-window Page Action popup ("Re-scan") immediately;
                                        // if the user drags > touchSlop, dismiss the popup and seamlessly
                                        // transition into catching & reordering the tile/stack!
                                        latestHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        val selectedNow = latestSelectedIds
                                        val caughtIds = if (startPageId in selectedNow && selectedNow.size > 1) {
                                            selectedNow.toList()
                                        } else {
                                            listOf(startPageId)
                                        }

                                        var dragStarted = false
                                        latestOnLongPressPage(startPageId)

                                        var lastPointer = startPos
                                        var currentSlot: InsertionSlot? = null

                                        try {
                                            while (true) {
                                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                                val change = event.changes.firstOrNull { it.id == down.id }
                                                if (change == null || !change.pressed) {
                                                    change?.consume()
                                                    break
                                                }
                                                change.consume()
                                                lastPointer = change.position
                                                if (!dragStarted) {
                                                    val movedDist = hypot(
                                                        lastPointer.x - startPos.x,
                                                        lastPointer.y - startPos.y,
                                                    )
                                                    if (movedDist > touchSlop * 1.15f) {
                                                        dragStarted = true
                                                        latestOnDismissPageActionPopup()
                                                        currentSlot = computeInsertionSlot(
                                                            pointer = lastPointer,
                                                            itemRects = itemRects,
                                                            pages = latestPages,
                                                            gapPx = gridGapPx,
                                                            containerWidth = containerSize.width.toFloat(),
                                                        )
                                                        caughtDrag = CaughtDragState(
                                                            caughtPageIds = caughtIds,
                                                            pointerLocal = lastPointer,
                                                            insertionSlot = currentSlot,
                                                        )
                                                    }
                                                } else {
                                                    currentSlot = computeInsertionSlot(
                                                        pointer = lastPointer,
                                                        itemRects = itemRects,
                                                        pages = latestPages,
                                                        gapPx = gridGapPx,
                                                        containerWidth = containerSize.width.toFloat(),
                                                    )
                                                    caughtDrag = CaughtDragState(
                                                        caughtPageIds = caughtIds,
                                                        pointerLocal = lastPointer,
                                                        insertionSlot = currentSlot,
                                                    )
                                                    autoScrollVelocityPx = computeEdgeScrollVelocity(
                                                        y = lastPointer.y,
                                                        viewportHeight = containerSize.height.toFloat(),
                                                        zonePx = edgeScrollZonePx,
                                                        maxSpeedPx = maxAutoScrollPerTickPx,
                                                    )
                                                }
                                            }

                                            // Commit reordered page list on release ONLY if user actually dragged!
                                            val dropSlot = currentSlot
                                            val currentOrder = latestPages.map { it.pageId }
                                            if (dragStarted && dropSlot != null && currentOrder.isNotEmpty()) {
                                                val caughtSet = caughtIds.toSet()
                                                val remaining = currentOrder.filterNot { it in caughtSet }
                                                val adjustedInsertIdx = currentOrder
                                                    .take(dropSlot.insertBeforeIndex.coerceIn(0, currentOrder.size))
                                                    .count { it !in caughtSet }
                                                    .coerceIn(0, remaining.size)
                                                val reordered = buildList(currentOrder.size) {
                                                    addAll(remaining.subList(0, adjustedInsertIdx))
                                                    addAll(caughtIds)
                                                    addAll(remaining.subList(adjustedInsertIdx, remaining.size))
                                                }
                                                if (reordered != currentOrder) {
                                                    latestCallbacks.onReorderPages(reordered)
                                                }
                                            }
                                        } finally {
                                            autoScrollVelocityPx = 0f
                                            caughtDrag = null
                                        }
                                    }
                                }
                            }
                        },
                ) {
                    val caughtSet = remember(caughtDrag) {
                        caughtDrag?.caughtPageIds?.toSet().orEmpty()
                    }
                    val selectionOrderMap = remember(state.selectedArrangeIds) {
                        state.selectedArrangeIds.mapIndexed { idx, id -> id to (idx + 1) }.toMap()
                    }

                    LazyVerticalGrid(
                        state = gridState,
                        columns = GridCells.Fixed(state.arrangeColumns.coerceIn(1, MAX_ARRANGE_COLUMNS)),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = 8.dp,
                            bottom = 96.dp,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        itemsIndexed(
                            items = pages,
                            key = { _, page -> page.pageId },
                        ) { index, page ->
                            val selectionOrder = selectionOrderMap[page.pageId]
                            val isCaught = page.pageId in caughtSet
                            val isProcessing = state.pageStatuses[page.pageId]?.inProgress == true
                            val persistentThumb = state.resolvedThumbFiles[page.pageId]
                                ?.takeIf { it.isFile && it.length() > 0L }
                            val processedFile = state.resolvedProcessedFiles[page.pageId]
                                ?.takeIf { it.isFile && it.length() > 0L }
                            val sourceFile = state.resolvedSourceFiles[page.pageId]
                                ?.takeIf { it.isFile && it.length() > 0L }
                            val thumbFile = persistentThumb ?: processedFile ?: sourceFile
                            val isFallbackSource = persistentThumb == null && processedFile == null && sourceFile != null

                            DisposableEffect(page.pageId) {
                                onDispose { itemRects.remove(page.pageId) }
                            }

                            ArrangePageTile(
                                page = page,
                                displayNumber = index + 1,
                                thumbFile = thumbFile,
                                isFallbackSource = isFallbackSource,
                                selectionOrder = selectionOrder,
                                isCaughtInDrag = isCaught,
                                isProcessing = isProcessing,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onGloballyPositioned { coords ->
                                        val rootBounds = coords.boundsInRoot()
                                        itemRects[page.pageId] = Rect(
                                            left = rootBounds.left - containerRootOffset.x,
                                            top = rootBounds.top - containerRootOffset.y,
                                            right = rootBounds.right - containerRootOffset.x,
                                            bottom = rootBounds.bottom - containerRootOffset.y,
                                        )
                                    },
                            )
                        }
                    }

                    // Crisp 2dp Primary vertical insertion bar with 8dp end-cap dots
                    val activeDrag = caughtDrag
                    val slot = activeDrag?.insertionSlot
                    if (activeDrag != null && slot != null) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val strokePx = 2.dp.toPx()
                            val capRadiusPx = 4.dp.toPx()
                            val x = slot.lineX.coerceIn(capRadiusPx, size.width - capRadiusPx)
                            val top = slot.lineTop.coerceIn(capRadiusPx, size.height - capRadiusPx)
                            val bottom = slot.lineBottom.coerceIn(top + 4f, size.height - capRadiusPx)
                            drawLine(
                                color = YapsColors.Primary,
                                start = Offset(x, top),
                                end = Offset(x, bottom),
                                strokeWidth = strokePx,
                                cap = StrokeCap.Round,
                            )
                            drawCircle(
                                color = YapsColors.Primary,
                                radius = capRadiusPx,
                                center = Offset(x, top),
                            )
                            drawCircle(
                                color = YapsColors.Primary,
                                radius = capRadiusPx,
                                center = Offset(x, bottom),
                            )
                        }
                    }

                    // Elevated Caught Floating Card Stack ("Moving X pages") following pointer
                    if (activeDrag != null) {
                        val leadPageId = activeDrag.caughtPageIds.firstOrNull()
                        val leadPage = leadPageId?.let { id -> pages.firstOrNull { it.pageId == id } }
                        val leadFile = leadPageId?.let { id ->
                            state.resolvedThumbFiles[id]?.takeIf { it.isFile && it.length() > 0L }
                                ?: state.resolvedProcessedFiles[id]?.takeIf { it.isFile && it.length() > 0L }
                                ?: state.resolvedSourceFiles[id]?.takeIf { it.isFile && it.length() > 0L }
                        }
                        val cardW = with(density) { 80.dp.toPx() }
                        val cardH = with(density) { 96.dp.toPx() }
                        val offsetX = (activeDrag.pointerLocal.x - cardW * 0.5f).roundToInt()
                        val offsetY = (activeDrag.pointerLocal.y - cardH * 0.72f).roundToInt()

                        CaughtFloatingStackOverlay(
                            count = activeDrag.caughtPageIds.size,
                            leadPage = leadPage,
                            leadFile = leadFile,
                            modifier = Modifier.offset { IntOffset(offsetX, offsetY) },
                        )
                    }
                }
            }

            // Floating Bottom Selection Pill (ONLY visible when selectedArrangeIds is non-empty)
            androidx.compose.animation.AnimatedVisibility(
                visible = state.selectedArrangeIds.isNotEmpty(),
                enter = fadeIn() + slideInVertically { it / 2 },
                exit = fadeOut() + slideOutVertically { it / 2 },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 24.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = YapsColors.StudioElevated,
                    border = BorderStroke(1.dp, YapsColors.StudioBorder),
                    shadowElevation = 8.dp,
                    modifier = Modifier.testTag("arrange_selection_pill"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "${state.selectedArrangeIds.size} selected",
                            style = mono.monoMd,
                            color = YapsColors.OnStudio,
                        )
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(16.dp)
                                .background(YapsColors.StudioBorder),
                        )
                        Text(
                            text = "Clear",
                            style = MaterialTheme.typography.labelMedium,
                            color = YapsColors.StudioMuted,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { callbacks.onClearSelection() }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                .testTag("arrange_clear_btn"),
                        )
                        Text(
                            text = "Delete",
                            style = MaterialTheme.typography.labelMedium,
                            color = YapsColors.Danger,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { callbacks.onSoftDeleteSelected() }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                .testTag("arrange_delete_btn"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ArrangePageTile(
    page: PageEntry,
    displayNumber: Int,
    thumbFile: File?,
    isFallbackSource: Boolean,
    selectionOrder: Int?,
    isCaughtInDrag: Boolean,
    isProcessing: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalPlatformContext.current
    val mono = LocalYapsMono.current
    val isSelected = selectionOrder != null
    val tileShape = RoundedCornerShape(6.dp)
    val borderColor = if (isSelected) YapsColors.Primary else YapsColors.StudioBorder
    val borderWidth = if (isSelected) 2.dp else 1.dp
    val imageAlpha = when {
        isCaughtInDrag -> 0.22f
        isSelected -> 0.45f
        else -> 1f
    }

    Box(
        modifier = modifier
            .aspectRatio(3f / 4f)
            .clip(tileShape)
            .background(YapsColors.StudioSurface)
            .border(borderWidth, borderColor, tileShape)
            .semantics {
                contentDescription = if (isSelected) {
                    "Page $displayNumber, selected $selectionOrder"
                } else {
                    "Page $displayNumber"
                }
            }
            .testTag("arrange_tile_${page.pageId}"),
    ) {
        if (thumbFile != null && thumbFile.isFile && thumbFile.length() > 0L) {
            val extraRotation = remember(thumbFile.absolutePath, isFallbackSource, page.rotationDegrees) {
                if (!isFallbackSource) {
                    0f
                } else {
                    val exifRot = BitmapDecodeUtils.readExifRotation(thumbFile)
                    (((page.rotationDegrees - exifRot) % 360 + 360) % 360).toFloat()
                }
            }
            val cacheKey = "${thumbFile.absolutePath}_${page.computePipelineHash()}_${thumbFile.lastModified()}"
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(thumbFile)
                    .memoryCacheKey(cacheKey)
                    .size(480, 640)
                    .build(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.High,
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(imageAlpha)
                    .graphicsLayer {
                        if (extraRotation != 0f) {
                            rotationZ = extraRotation
                        }
                    },
            )
        } else {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = YapsColors.Primary,
                    trackColor = YapsColors.StudioBorder,
                )
            }
        }

        // Bottom-left page number pill
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(6.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(YapsColors.StudioCanvas.copy(alpha = 0.88f))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(
                text = displayNumber.toString(),
                style = mono.monoSm,
                color = YapsColors.OnStudio,
            )
        }

        // Top-left subtle localized processing ring if page is actively rendering
        if (isProcessing) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.90f))
                    .border(1.dp, YapsColors.StudioBorder, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.6.dp,
                    color = YapsColors.Primary,
                    trackColor = YapsColors.StudioBorder,
                )
            }
        }

        // Top-right 20dp Primary circle showing selection order ("1", "2", "3")
        if (selectionOrder != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(YapsColors.Primary),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = selectionOrder.toString(),
                    style = mono.monoSm,
                    color = YapsColors.OnPrimary,
                )
            }
        }
    }
}

@Composable
private fun CaughtFloatingStackOverlay(
    count: Int,
    leadPage: PageEntry?,
    leadFile: File?,
    modifier: Modifier = Modifier,
) {
    val context = LocalPlatformContext.current
    val cardShape = RoundedCornerShape(6.dp)

    Box(
        modifier = modifier.size(width = 88.dp, height = 112.dp),
        contentAlignment = Alignment.TopStart,
    ) {
        // Offset ghost cards for multi-page drag stack
        if (count >= 3) {
            Box(
                modifier = Modifier
                    .offset(x = 8.dp, y = 8.dp)
                    .size(width = 80.dp, height = 96.dp)
                    .shadow(6.dp, cardShape)
                    .clip(cardShape)
                    .background(YapsColors.StudioElevated)
                    .border(1.dp, YapsColors.Primary.copy(alpha = 0.50f), cardShape),
            )
        }
        if (count >= 2) {
            Box(
                modifier = Modifier
                    .offset(x = 4.dp, y = 4.dp)
                    .size(width = 80.dp, height = 96.dp)
                    .shadow(8.dp, cardShape)
                    .clip(cardShape)
                    .background(YapsColors.StudioElevated)
                    .border(1.dp, YapsColors.Primary.copy(alpha = 0.72f), cardShape),
            )
        }

        // Front elevated card (80x96dp)
        Box(
            modifier = Modifier
                .size(width = 80.dp, height = 96.dp)
                .shadow(12.dp, cardShape)
                .clip(cardShape)
                .background(YapsColors.StudioSurface)
                .border(2.dp, YapsColors.Primary, cardShape),
        ) {
            if (leadFile != null && leadFile.isFile && leadFile.length() > 0L) {
                val leadHash = leadPage?.computePipelineHash().orEmpty()
                val cacheKey = "${leadFile.absolutePath}_${leadHash}_${leadFile.lastModified()}"
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(leadFile)
                        .memoryCacheKey(cacheKey)
                        .size(200, 240)
                        .build(),
                    contentDescription = "Moving $count pages",
                    contentScale = ContentScale.Crop,
                    filterQuality = FilterQuality.High,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Bottom pill badge ("Moving X pages")
        Surface(
            shape = CircleShape,
            color = YapsColors.Primary,
            shadowElevation = 6.dp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .wrapContentWidth(unbounded = true)
                .offset(y = (-4).dp),
        ) {
            Text(
                text = "Moving $count ${if (count == 1) "page" else "pages"}",
                style = MaterialTheme.typography.labelSmall,
                color = YapsColors.OnPrimary,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            )
        }
    }
}

private fun hitTestTilePageId(
    localPos: Offset,
    itemRects: Map<String, Rect>,
    pages: List<PageEntry>,
): String? {
    for (page in pages) {
        val rect = itemRects[page.pageId] ?: continue
        if (rect.contains(localPos)) return page.pageId
    }
    return null
}

private fun computeInsertionSlot(
    pointer: Offset,
    itemRects: Map<String, Rect>,
    pages: List<PageEntry>,
    gapPx: Float,
    containerWidth: Float,
): InsertionSlot? {
    if (pages.isEmpty()) return null
    var bestIndex = -1
    var bestRect: Rect? = null
    var bestDistSq = Float.MAX_VALUE

    for (i in pages.indices) {
        val rect = itemRects[pages[i].pageId] ?: continue
        if (rect.contains(pointer)) {
            bestIndex = i
            bestRect = rect
            break
        }
        val clampedX = pointer.x.coerceIn(rect.left, rect.right)
        val clampedY = pointer.y.coerceIn(rect.top, rect.bottom)
        val dx = pointer.x - clampedX
        val dy = pointer.y - clampedY
        val dSq = dx * dx + dy * dy
        if (dSq < bestDistSq) {
            bestDistSq = dSq
            bestIndex = i
            bestRect = rect
        }
    }

    val rect = bestRect ?: return null
    val insertBefore = pointer.x < rect.center.x
    val targetIdx = if (insertBefore) bestIndex else bestIndex + 1
    val halfGap = gapPx * 0.5f
    val lineX = if (insertBefore) {
        max(6f, rect.left - halfGap)
    } else {
        min(containerWidth - 6f, rect.right + halfGap)
    }
    return InsertionSlot(
        insertBeforeIndex = targetIdx,
        lineX = lineX,
        lineTop = rect.top,
        lineBottom = rect.bottom,
    )
}

private fun computeEdgeScrollVelocity(
    y: Float,
    viewportHeight: Float,
    zonePx: Float,
    maxSpeedPx: Float,
): Float {
    if (viewportHeight <= 0f || zonePx <= 0f) return 0f
    return when {
        y < zonePx -> {
            val factor = ((zonePx - y) / zonePx).coerceIn(0f, 1f)
            -maxSpeedPx * factor
        }
        y > viewportHeight - zonePx -> {
            val factor = ((y - (viewportHeight - zonePx)) / zonePx).coerceIn(0f, 1f)
            maxSpeedPx * factor
        }
        else -> 0f
    }
}
