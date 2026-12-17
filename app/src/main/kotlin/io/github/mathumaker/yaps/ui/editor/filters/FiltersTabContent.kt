package io.github.mathumaker.yaps.ui.editor.filters

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.crossfade
import io.github.mathumaker.yaps.core.designsystem.components.PerPageStatusChip
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.PageWorkStage
import io.github.mathumaker.yaps.core.model.clockEmojiBadge
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import io.github.mathumaker.yaps.ui.editor.EditorUiState
import io.github.mathumaker.yaps.ui.editor.FiltersTabCallbacks
import io.github.mathumaker.yaps.ui.editor.ZoomInspectState
import io.github.mathumaker.yaps.ui.editor.SyncPagerWithPageIndex
import io.github.mathumaker.yaps.ui.editor.ZoomableImageOverlay
import io.github.mathumaker.yaps.ui.editor.pinchToOpenZoom
import io.github.mathumaker.yaps.ui.editor.wheelToOpenZoom
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.File
import kotlin.math.absoluteValue
import kotlin.math.roundToInt

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FiltersTabContent(
    state: EditorUiState,
    callbacks: FiltersTabCallbacks,
    modifier: Modifier = Modifier,
    onLongPressPage: (String) -> Unit = {},
) {
    val pages = state.activePages
    if (pages.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(YapsColors.StudioCanvas),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "No pages available to filter",
                style = MaterialTheme.typography.bodyMedium,
                color = YapsColors.StudioMuted,
            )
        }
        return
    }

    val safeCurrentIndex = state.currentPageIndex.coerceIn(0, pages.lastIndex)
    val pagerState = rememberPagerState(
        initialPage = safeCurrentIndex,
        pageCount = { pages.size },
    )

    // Pager <-> editor page index (tab switches, PC arrow keys, swipes). Jumps, never animates:
    // a slide would show neighbouring pages' unfiltered states.
    SyncPagerWithPageIndex(pagerState, safeCurrentIndex, pages.size, animate = false) { settled ->
        callbacks.onPageSelected(settled)
    }

    val currentPage = pages.getOrNull(pagerState.currentPage) ?: pages[safeCurrentIndex]
    val activeFilterConfig = currentPage.filter
    val isDeshadowOn = activeFilterConfig.deshadowEnabled ||
        activeFilterConfig.filterId == DocumentFilterId.DEEP_DESHADOW
    var intensitySliderValue by remember(currentPage.pageId, activeFilterConfig.filterId) {
        mutableFloatStateOf(activeFilterConfig.intensity)
    }
    LaunchedEffect(activeFilterConfig.intensity) {
        if ((intensitySliderValue - activeFilterConfig.intensity).absoluteValue > 0.015f) {
            intensitySliderValue = activeFilterConfig.intensity
        }
    }

    val liveFilterConfig = activeFilterConfig.copy(intensity = intensitySliderValue)
    var zoomInspectActive by remember { mutableStateOf(false) }
    val zoomState = remember { ZoomInspectState() }
    var activeCardZoomFallbackBitmap by remember(currentPage.pageId) { mutableStateOf<Bitmap?>(null) }
    var pendingApplyAllFilter by remember { mutableStateOf<DocumentFilterId?>(null) }
    var showDeshadowAllDialog by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val mono = LocalYapsMono.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(YapsColors.StudioCanvas),
    ) {
        // Center Image Carousel with smooth uniform scaling (zero aspect ratio jumps, zero Deshadow pop!)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            HorizontalPager(
                state = pagerState,
                contentPadding = PaddingValues(horizontal = 42.dp),
                pageSpacing = 12.dp,
                beyondViewportPageCount = 1,
                key = { idx -> pages[idx].pageId },
                modifier = Modifier.fillMaxSize(),
            ) { pageIndex ->
                val page = pages[pageIndex]
                val isCurrentCard = pageIndex == pagerState.currentPage
                val pageOffset = ((pagerState.currentPage - pageIndex) + pagerState.currentPageOffsetFraction)
                    .absoluteValue
                    .coerceIn(0f, 1f)
                val status = state.pageStatuses[page.pageId]
                val isProcessing = status?.inProgress == true
                val cardFilterConfig = if (isCurrentCard) liveFilterConfig else page.filter
                val cardTargetHash = remember(page, cardFilterConfig) {
                    page.copy(filter = cardFilterConfig).computePipelineHash()
                }
                val processedFile = state.resolvedProcessedFiles[page.pageId]
                    ?.takeIf {
                        it.isFile && it.length() > 0L && page.processed.pipelineHash == cardTargetHash
                    }

                // Every visible + adjacent card pulls its exact-hash filtered preview from RAM/temp cache
                // (pre-warmed while browsing!) so Deshadow & filters NEVER pop in/out during swipes
                // and uncropped raw source photos NEVER flash inside the Filters tab!
                val instantCached = remember(page.pageId, cardTargetHash) {
                    callbacks.peekCachedFilteredPreview(page, cardFilterConfig)
                }?.takeIf { !it.isRecycled }
                val cardPreviewState by produceState<Triple<String, String, Bitmap>?>(
                    initialValue = instantCached?.let { Triple(page.pageId, cardTargetHash, it) },
                    key1 = page.pageId,
                    key2 = cardTargetHash,
                ) {
                    if (instantCached != null) {
                        value = Triple(page.pageId, cardTargetHash, instantCached)
                        return@produceState
                    }
                    if (value?.first != page.pageId) {
                        value = null
                    }
                    val rendered = callbacks.loadFilteredPreviewForFilters(page, cardFilterConfig)
                    if (rendered != null && !rendered.isRecycled) {
                        value = Triple(page.pageId, cardTargetHash, rendered)
                    }
                }
                val cardLiveBitmap = instantCached
                    ?: cardPreviewState?.takeIf { it.first == page.pageId && !it.third.isRecycled }?.third
                val isPreviewMatchingHash = instantCached != null ||
                    (cardPreviewState?.first == page.pageId && cardPreviewState?.second == cardTargetHash)
                LaunchedEffect(isCurrentCard, cardLiveBitmap) {
                    if (isCurrentCard && cardLiveBitmap != null && !cardLiveBitmap.isRecycled) {
                        activeCardZoomFallbackBitmap = cardLiveBitmap
                    }
                }

                FilterCarouselPageCard(
                    page = page,
                    liveBitmap = cardLiveBitmap,
                    displayFile = processedFile,
                    isFallbackSource = false,
                    isProcessing = isProcessing || !isPreviewMatchingHash || (cardLiveBitmap == null && processedFile == null),
                    stage = status?.stage,
                    pageOffset = pageOffset,
                    onTapToZoom = {
                        if (isCurrentCard) {
                            zoomState.reset()
                            zoomInspectActive = true
                        }
                    },
                    onLongPress = {
                        if (isCurrentCard) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onLongPressPage(page.pageId)
                        }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .then(if (isCurrentCard) Modifier.testTag("filters_active_card") else Modifier)
                        .pinchToOpenZoom(
                            enabled = isCurrentCard,
                            state = zoomState,
                            onPinchStart = { zoomInspectActive = true },
                            onPinchEndedUnzoomed = { zoomInspectActive = false },
                        )
                        .wheelToOpenZoom(enabled = isCurrentCard, state = zoomState) {
                            zoomInspectActive = true
                            true
                        },
                )
            }
        }

        // Bottom Filter Dock (Always-Dark StudioSurface)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(YapsColors.StudioSurface),
        ) {
            HorizontalDivider(thickness = 1.dp, color = YapsColors.StudioBorder)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Row 1: Intensity slider + independent Deshadow toggle + Apply to All + Delete page
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "Intensity",
                            style = MaterialTheme.typography.labelSmall,
                            color = YapsColors.StudioMuted,
                            maxLines = 1,
                        )
                        Slider(
                            value = intensitySliderValue,
                            onValueChange = { next ->
                                intensitySliderValue = next
                                callbacks.onUpdateFilterAdjustments(
                                    pageId = currentPage.pageId,
                                    intensity = next,
                                    contrast = activeFilterConfig.contrast,
                                    brightness = activeFilterConfig.brightness,
                                )
                            },
                            valueRange = 0f..1f,
                            colors = SliderDefaults.colors(
                                thumbColor = YapsColors.Primary,
                                activeTrackColor = YapsColors.Primary,
                                inactiveTrackColor = YapsColors.StudioElevated,
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(28.dp)
                                .testTag("filters_intensity_slider"),
                        )
                        Text(
                            text = "${(intensitySliderValue * 100f).roundToInt()}%",
                            style = mono.monoSm,
                            color = YapsColors.OnStudio,
                            maxLines = 1,
                        )
                    }

                    // Independent composable Deshadow toggle (tap = toggle page, long-press = apply to all!)
                    Surface(
                        shape = CircleShape,
                        color = if (isDeshadowOn) YapsColors.PrimaryContainer else YapsColors.StudioElevated,
                        border = BorderStroke(
                            1.dp,
                            if (isDeshadowOn) YapsColors.Primary else YapsColors.StudioBorder,
                        ),
                        modifier = Modifier
                            .clip(CircleShape)
                            .combinedClickable(
                                onClick = { callbacks.onToggleDeshadow(currentPage.pageId) },
                                onLongClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    showDeshadowAllDialog = true
                                },
                            )
                            .testTag("filters_deshadow_toggle"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WbSunny,
                                contentDescription = "Toggle Deshadow",
                                tint = if (isDeshadowOn) YapsColors.OnPrimaryContainer else YapsColors.StudioMuted,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = "Deshadow",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isDeshadowOn) YapsColors.OnPrimaryContainer else YapsColors.OnStudio,
                                maxLines = 1,
                            )
                        }
                    }

                    Surface(
                        onClick = {
                            callbacks.onApplyFilterToAll(
                                activeFilterConfig.copy(intensity = intensitySliderValue),
                            )
                        },
                        shape = CircleShape,
                        color = YapsColors.StudioElevated,
                        border = BorderStroke(1.dp, YapsColors.StudioBorder),
                        modifier = Modifier.testTag("filters_apply_all_btn"),
                    ) {
                        Text(
                            text = "All",
                            style = MaterialTheme.typography.labelSmall,
                            color = YapsColors.OnStudio,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                        )
                    }

                    Surface(
                        onClick = { callbacks.onSoftDeletePage(currentPage.pageId) },
                        shape = CircleShape,
                        color = YapsColors.StudioElevated,
                        border = BorderStroke(1.dp, YapsColors.Danger.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .size(30.dp)
                            .testTag("filters_delete_btn"),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Outlined.Delete,
                                contentDescription = "Delete page",
                                tint = YapsColors.Danger,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }

                // Row 2: Horizontal scrollable minimalist emoji filter cards (primary filters; Deshadow is independent!)
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(
                        items = DocumentFilterId.primaryFilters,
                        key = { it.name },
                    ) { filterId ->
                        val isSelected = activeFilterConfig.filterId == filterId ||
                            (activeFilterConfig.filterId == DocumentFilterId.DEEP_DESHADOW &&
                                filterId == DocumentFilterId.MAGIC_COLOR)
                        FilterThumbnailCard(
                            filterId = filterId,
                            isSelected = isSelected,
                            onClick = {
                                callbacks.onSelectFilter(currentPage.pageId, filterId)
                            },
                            onLongClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                pendingApplyAllFilter = filterId
                            },
                        )
                    }
                }
            }
        }
    }

    // Tap-to-zoom full-screen inspection overlay: prefer full-native-res processed file whenever fresh
    // so 5.0x text inspection is razor-sharp instead of zooming the 1800px preview bitmap!
    if (zoomInspectActive) {
        val currentTargetHash = currentPage.copy(filter = liveFilterConfig).computePipelineHash()
        val freshProcessedFile = state.resolvedProcessedFiles[currentPage.pageId]
            ?.takeIf { it.isFile && it.length() > 0L && currentPage.processed.pipelineHash == currentTargetHash }
        val exactZoomFallback = callbacks.peekCachedFilteredPreview(currentPage, liveFilterConfig)
            ?.takeIf { !it.isRecycled }
            ?: activeCardZoomFallbackBitmap?.takeIf { !it.isRecycled }
        ZoomableImageOverlay(
            bitmap = if (freshProcessedFile != null) null else exactZoomFallback,
            imageFile = freshProcessedFile,
            cacheKey = "filter_zoom_${currentPage.pageId}_${currentTargetHash}_${freshProcessedFile?.lastModified() ?: 0L}",
            contentDescription = "Zoomed filtered page ${pagerState.currentPage + 1}",
            onDismiss = { zoomInspectActive = false },
            zoomState = zoomState,
        )
    }

    if (showDeshadowAllDialog) {
        // Wave 10: long-press means "turn it ON everywhere" unless every page already has it on.
        // (Previously the dialog copied the CURRENT page state, so long-pressing an OFF button
        // offered "Disable All".)
        val allPagesOn = pages.all { it.filter.deshadowEnabled || it.filter.filterId == DocumentFilterId.DEEP_DESHADOW }
        val targetEnabled = !allPagesOn
        AlertDialog(
            onDismissRequest = { showDeshadowAllDialog = false },
            containerColor = YapsColors.StudioElevated,
            titleContentColor = YapsColors.OnStudio,
            textContentColor = YapsColors.StudioMuted,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.testTag("filters_deshadow_all_dialog"),
            title = {
                Text(
                    text = "Apply Deshadow ${if (targetEnabled) "ON" else "OFF"} to all ${pages.size} ${if (pages.size == 1) "page" else "pages"}?",
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Text(
                    text = "Each page keeps its own selected filter while setting shadow removal ${if (targetEnabled) "ON" else "OFF"}.",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeshadowAllDialog = false
                        callbacks.onApplyDeshadowToAll(targetEnabled)
                    },
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                    ),
                    modifier = Modifier.testTag("filters_deshadow_all_confirm"),
                ) {
                    Text(
                        text = if (targetEnabled) "Enable All" else "Disable All",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeshadowAllDialog = false },
                    modifier = Modifier.testTag("filters_deshadow_all_cancel"),
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelMedium,
                        color = YapsColors.StudioMuted,
                    )
                }
            },
        )
    }

    val confirmFilter = pendingApplyAllFilter
    if (confirmFilter != null) {
        AlertDialog(
            onDismissRequest = { pendingApplyAllFilter = null },
            containerColor = YapsColors.StudioElevated,
            titleContentColor = YapsColors.OnStudio,
            textContentColor = YapsColors.StudioMuted,
            shape = RoundedCornerShape(8.dp),
            title = {
                Text(
                    text = "Apply ${confirmFilter.displayName} to all ${pages.size} pages?",
                    style = MaterialTheme.typography.titleMedium,
                )
            },
            text = {
                Text(
                    text = "All active pages will be rendered in the background without interrupting editing.",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingApplyAllFilter = null
                        callbacks.onApplyFilterToAll(
                            activeFilterConfig.copy(
                                filterId = confirmFilter,
                                intensity = intensitySliderValue,
                            ),
                        )
                    },
                    shape = RoundedCornerShape(6.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = YapsColors.Primary,
                        contentColor = YapsColors.OnPrimary,
                    ),
                ) {
                    Text(
                        text = "Apply All",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingApplyAllFilter = null },
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.labelMedium,
                        color = YapsColors.StudioMuted,
                    )
                }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FilterCarouselPageCard(
    page: PageEntry,
    liveBitmap: Bitmap?,
    displayFile: File?,
    isFallbackSource: Boolean,
    isProcessing: Boolean,
    stage: PageWorkStage?,
    pageOffset: Float,
    onTapToZoom: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalPlatformContext.current
    val scale = lerp(1f, 0.90f, pageOffset)
    val cardAlpha = if (isProcessing) {
        lerp(1f, 0.80f, pageOffset)
    } else {
        lerp(1f, 0.38f, pageOffset)
    }
    val cardShape = RoundedCornerShape(6.dp)

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = cardAlpha
            },
        contentAlignment = Alignment.Center,
    ) {
        // Consistent full card bounds (no hardcoded 0.725 aspect ratio clipping or jump during swipe!)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(cardShape)
                .background(YapsColors.StudioSurface)
                .border(1.dp, YapsColors.StudioBorder, cardShape)
                .combinedClickable(onClick = onTapToZoom, onLongClick = onLongPress),
            contentAlignment = Alignment.Center,
        ) {
            if (liveBitmap != null && !liveBitmap.isRecycled) {
                Image(
                    bitmap = liveBitmap.asImageBitmap(),
                    contentDescription = "Page ${page.order + 1} live filtered preview",
                    contentScale = ContentScale.Fit,
                    filterQuality = FilterQuality.High,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(YapsColors.StudioSurface),
                )
            } else if (displayFile != null && displayFile.isFile && displayFile.length() > 0L) {
                val extraRotation = remember(displayFile.absolutePath, isFallbackSource, page.rotationDegrees) {
                    if (!isFallbackSource) {
                        0f
                    } else {
                        val exifRot = BitmapDecodeUtils.readExifRotation(displayFile)
                        (((page.rotationDegrees - exifRot) % 360 + 360) % 360).toFloat()
                    }
                }
                val requestKey = "${displayFile.absolutePath}_${page.computePipelineHash()}_${displayFile.lastModified()}"
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(displayFile)
                        .memoryCacheKey(requestKey)
                        .crossfade(80)
                        .build(),
                    contentDescription = "Page ${page.order + 1} preview",
                    contentScale = ContentScale.Fit,
                    filterQuality = FilterQuality.High,
                    modifier = Modifier
                        .fillMaxSize()
                        .background(YapsColors.StudioSurface)
                        .graphicsLayer {
                            if (extraRotation != 0f) {
                                rotationZ = extraRotation
                            }
                            if (isProcessing) {
                                alpha = 0.78f
                            }
                        },
                )
            } else {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = YapsColors.Primary,
                    trackColor = YapsColors.StudioBorder,
                )
            }

            if (isProcessing) {
                if (pageOffset < 0.35f) {
                    PerPageStatusChip(
                        label = stageDisplayLabel(stage),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp),
                    )
                } else {
                    // Compact corner progress ring on peeking adjacent pages
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(YapsColors.StudioCanvas.copy(alpha = 0.90f))
                            .border(1.dp, YapsColors.StudioBorder, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.8.dp,
                            color = YapsColors.Primary,
                            trackColor = YapsColors.StudioBorder,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FilterThumbnailCard(
    filterId: DocumentFilterId,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val thumbShape = RoundedCornerShape(8.dp)
    val borderColor = if (isSelected) YapsColors.Primary else YapsColors.StudioBorder
    val borderWidth = if (isSelected) 2.dp else 1.dp
    val cardBg = if (isSelected) {
        YapsColors.PrimaryContainer.copy(alpha = 0.16f)
    } else {
        YapsColors.StudioElevated
    }

    Column(
        modifier = Modifier
            .width(82.dp)
            .clip(RoundedCornerShape(8.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .testTag("filter_card_${filterId.name}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .width(82.dp)
                .height(72.dp)
                .clip(thumbShape)
                .background(cardBg)
                .border(borderWidth, borderColor, thumbShape),
        ) {
            Text(
                text = emojiForFilter(filterId),
                fontSize = 26.sp,
                lineHeight = 28.sp,
                modifier = Modifier.align(Alignment.Center),
            )

            // Top-right compute-tier clock-emoji badge on StudioCanvas 80% backdrop
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.80f))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Text(
                    text = clockEmojiBadge(filterId.computeClocks),
                    fontSize = 9.sp,
                    lineHeight = 10.sp,
                )
            }
        }

        Text(
            text = filterId.displayName,
            style = MaterialTheme.typography.labelSmall,
            color = if (isSelected) YapsColors.OnStudio else YapsColors.StudioMuted,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun emojiForFilter(filterId: DocumentFilterId): String = when (filterId) {
    DocumentFilterId.ORIGINAL -> "📷"
    DocumentFilterId.AUTO_CLEAN -> "✨"
    DocumentFilterId.MAGIC_COLOR -> "🎨"
    DocumentFilterId.SOFT_GRAYSCALE -> "🌗"
    DocumentFilterId.SMOOTH_BW -> "📄"
    DocumentFilterId.ARCHIVAL_1BIT_BW -> "🖨️"
    DocumentFilterId.WHITEBOARD -> "⬜"
    DocumentFilterId.BLACKBOARD -> "⬛"
    DocumentFilterId.DEEP_DESHADOW -> "☀️"
}

private fun stageDisplayLabel(stage: PageWorkStage?): String = when (stage) {
    PageWorkStage.BOXING -> "Detecting…"
    PageWorkStage.TEXT_UNSKEW -> "Aligning…"
    PageWorkStage.FINGER_DETECT -> "Scanning…"
    PageWorkStage.CONTENT_DETECT -> "Finding content…"
    PageWorkStage.FINGER_INPAINT -> "Refining…"
    PageWorkStage.FILTER_RENDER -> "Rendering…"
    PageWorkStage.EXPORT_ENCODE -> "Encoding…"
    null -> "Working…"
}
