package io.github.mathumaker.yaps.ui.editor

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.size.Size as CoilSize
import io.github.mathumaker.yaps.core.designsystem.theme.LocalYapsMono
import io.github.mathumaker.yaps.core.designsystem.theme.YapsColors
import java.io.File
import java.util.Locale
import kotlin.math.exp

/**
 * Full-screen pinch-to-zoom inspection overlay for Refine and Filters carousels.
 * Supports pinch zoom (1.0x..5.0x), pan, double-tap zoom toggle, and automatically
 * exits back to the carousel when zooming all the way back out or pressing Back.
 */
/**
 * Zoom transform shared between a carousel card and [ZoomableImageOverlay]. Wave 10: a pinch that
 * STARTS on the page card opens the overlay and keeps driving this state for the rest of that same
 * gesture (the overlay cannot receive pointers that went down before it existed), so users can
 * zoom straight from the page without tapping first.
 */
@Stable
class ZoomInspectState {
    var scale by mutableFloatStateOf(1.0f)
    var offset by mutableStateOf(Offset.Zero)
    var containerSize by mutableStateOf(IntSize.Zero)
    var hadZoomedIn by mutableStateOf(false)

    fun reset() {
        scale = 1.0f
        offset = Offset.Zero
        hadZoomedIn = false
    }

    fun clampOffset(raw: Offset, s: Float): Offset {
        if (s <= 1.0f || containerSize.width <= 0 || containerSize.height <= 0) return Offset.Zero
        val maxX = containerSize.width * (s - 1f) * 0.5f
        val maxY = containerSize.height * (s - 1f) * 0.5f
        return Offset(
            x = raw.x.coerceIn(-maxX, maxX),
            y = raw.y.coerceIn(-maxY, maxY),
        )
    }

    /** Applies one pinch/pan step coming from the card that started the gesture. */
    fun applyPinch(zoomChange: Float, pan: Offset) {
        val next = (scale * zoomChange).coerceIn(1.0f, 5.0f)
        if (next > 1.15f) hadZoomedIn = true
        scale = next
        offset = clampOffset(offset + pan, next)
    }

    /** One mouse-wheel zoom step that keeps the point under the cursor ([focal], container coordinates) still. */
    fun applyWheel(ratio: Float, focal: Offset) {
        val cur = scale
        val next = (cur * ratio).coerceIn(1.0f, 5.0f)
        if (next > 1.15f) hadZoomedIn = true
        val center = Offset(containerSize.width / 2f, containerSize.height / 2f)
        val fromCenter = focal - center - offset
        scale = next
        offset = clampOffset(focal - center - fromCenter * (next / cur), next)
    }
}

/**
 * Mouse wheel on a carousel card (the PC editor): wheel up opens the zoom overlay already zoomed
 * one step toward the cursor; the overlay takes the following wheel steps. Wheel events on the
 * card are always consumed so the wheel never flips pages. [onOpen] returns false when there is
 * nothing to zoom yet (no preview).
 */
fun Modifier.wheelToOpenZoom(
    enabled: Boolean,
    state: ZoomInspectState,
    onOpen: () -> Boolean,
): Modifier = if (!enabled) this else this.pointerInput(state) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (event.type != PointerEventType.Scroll) continue
            val change = event.changes.firstOrNull() ?: continue
            if (change.isConsumed) continue
            event.changes.forEach { it.consume() }
            val dy = change.scrollDelta.y
            if (dy >= 0f) continue
            state.reset()
            if (!onOpen()) continue
            val overlay = state.containerSize
            val focal = if (overlay.width > 0 && size.width > 0 && size.height > 0) {
                Offset(change.position.x / size.width * overlay.width, change.position.y / size.height * overlay.height)
            } else {
                Offset(overlay.width / 2f, overlay.height / 2f)
            }
            state.applyWheel(exp(-dy * WHEEL_ZOOM_PER_NOTCH), focal)
        }
    }
}

/**
 * Card-side detector for [ZoomInspectState]: one-finger touches pass through untouched (pager
 * swipes, taps, long-press), but as soon as a second finger joins and the spread grows, the pinch
 * is consumed, [onPinchStart] opens the overlay and the remaining motion drives [state]. If the
 * pinch ends back at ~1.0x, [onPinchEndedUnzoomed] closes the overlay again.
 */
fun Modifier.pinchToOpenZoom(
    enabled: Boolean,
    state: ZoomInspectState,
    onPinchStart: () -> Unit,
    onPinchEndedUnzoomed: () -> Unit,
): Modifier = if (!enabled) this else this.pointerInput(state) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        var pinching = false
        while (true) {
            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
            val pressed = event.changes.count { it.pressed }
            if (pressed == 0) break
            if (pressed >= 2) {
                val zoomChange = event.calculateZoom()
                if (!pinching) {
                    if (zoomChange <= 1.0f) continue
                    pinching = true
                    state.reset()
                    onPinchStart()
                }
                event.changes.forEach { it.consume() }
                state.applyPinch(zoomChange, event.calculatePan())
            } else if (pinching) {
                event.changes.forEach { it.consume() }
                state.applyPinch(1f, event.calculatePan())
            }
        }
        if (pinching && state.scale <= 1.02f) onPinchEndedUnzoomed()
    }
}

@Composable
fun ZoomableImageOverlay(
    bitmap: Bitmap?,
    imageFile: File?,
    cacheKey: String,
    contentDescription: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    zoomState: ZoomInspectState = remember { ZoomInspectState() },
) {
    BackHandler(onBack = onDismiss)

    val context = LocalPlatformContext.current
    var scale by zoomState::scale
    var offset by zoomState::offset
    var hadZoomedIn by zoomState::hadZoomedIn

    fun clampOffset(raw: Offset, s: Float): Offset = zoomState.clampOffset(raw, s)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(YapsColors.StudioCanvas)
            .onSizeChanged { zoomState.containerSize = it }
            // PC: wheel zooms toward the cursor; wheeling back out to 1x closes, like a pinch out.
            .mouseWheelZoom(zoomState) { ratio, focal ->
                zoomState.applyWheel(ratio, focal)
                if (zoomState.scale <= 1.01f) onDismiss()
                true
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1.25f) {
                            scale = 1.0f
                            offset = Offset.Zero
                            onDismiss()
                        } else {
                            scale = 2.5f
                            hadZoomedIn = true
                            offset = Offset.Zero
                        }
                    },
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    var pinchOutCount = 0
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.count { it.pressed }
                        if (pressed == 0) break

                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()

                        if (pressed >= 2 || scale > 1.02f) {
                            event.changes.forEach { it.consume() }
                            val rawNext = scale * zoomChange
                            if (rawNext > 1.15f) {
                                hadZoomedIn = true
                            }
                            if (zoomChange < 0.97f && scale <= 1.02f) {
                                pinchOutCount++
                                if (pinchOutCount >= 2 || hadZoomedIn) {
                                    onDismiss()
                                    return@awaitEachGesture
                                }
                            } else {
                                pinchOutCount = 0
                            }

                            val nextScale = rawNext.coerceIn(1.0f, 5.0f)
                            scale = nextScale
                            offset = clampOffset(offset + panChange, nextScale)
                        }
                    }
                    if (hadZoomedIn && scale <= 1.01f) {
                        onDismiss()
                    }
                }
            }
            .testTag("editor_zoom_overlay"),
        contentAlignment = Alignment.Center,
    ) {
        val imageModifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            }

        if (bitmap != null && !bitmap.isRecycled) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier = imageModifier,
            )
        } else if (imageFile != null) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(imageFile)
                    .size(CoilSize.ORIGINAL)
                    .memoryCacheKey("${cacheKey}_orig")
                    .build(),
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.High,
                modifier = imageModifier,
            )
        }

        // Top HUD: scale indicator & close button
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(YapsColors.StudioCanvas.copy(alpha = 0.85f))
                    .border(1.dp, YapsColors.StudioBorder, RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    text = String.format(Locale.US, "%.1f×", scale),
                    style = LocalYapsMono.current.monoSm,
                    color = YapsColors.OnStudio,
                )
            }
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(YapsColors.StudioElevated.copy(alpha = 0.92f))
                    .border(1.dp, YapsColors.StudioBorder, CircleShape)
                    .clickable(onClick = onDismiss)
                    .testTag("editor_zoom_close_btn"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Exit zoom view",
                    tint = YapsColors.OnStudio,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // Subtle bottom hint when at 1.0x
        if (scale <= 1.05f) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 20.dp)
                    .clip(CircleShape)
                    .background(YapsColors.StudioElevated.copy(alpha = 0.88f))
                    .border(1.dp, YapsColors.StudioBorder, CircleShape)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(
                    text = "Pinch or double-tap to zoom · Pinch out to return",
                    style = MaterialTheme.typography.labelSmall,
                    color = YapsColors.StudioMuted,
                )
            }
        }
    }
}
