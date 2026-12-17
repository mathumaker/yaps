package io.github.mathumaker.yaps.ui.editor

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.exp

/**
 * Mouse-wheel zoom for the page canvases (the PC editor, or a mouse on Android). Calls [onZoom] with
 * the zoom ratio for this wheel step and the cursor position, and consumes the event so the page
 * pager does not also scroll. Return false from [onZoom] to leave the event alone (e.g. inactive page).
 */
internal fun Modifier.mouseWheelZoom(key: Any?, onZoom: (ratio: Float, focal: Offset) -> Boolean): Modifier =
    pointerInput(key) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type != PointerEventType.Scroll) continue
                val change = event.changes.firstOrNull() ?: continue
                if (change.isConsumed) continue
                val dy = change.scrollDelta.y
                if (dy == 0f) continue
                // One wheel notch (dy = 1) zooms by ~22%; touchpads send fractional steps.
                if (onZoom(exp(-dy * WHEEL_ZOOM_PER_NOTCH), change.position)) {
                    event.changes.forEach { it.consume() }
                }
            }
        }
    }

/**
 * Ctrl + mouse wheel: [onStep] gets the number of notches turned (positive = wheel down / away
 * from the page, like zooming out). Touchpad fractions add up. Plain wheel events are left for
 * the list to scroll.
 */
internal fun Modifier.ctrlWheelSteps(key: Any?, onStep: (Int) -> Unit): Modifier =
    pointerInput(key) {
        var acc = 0f
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Scroll || !event.keyboardModifiers.isCtrlPressed) continue
                val change = event.changes.firstOrNull() ?: continue
                event.changes.forEach { it.consume() }
                acc += change.scrollDelta.y
                // Whole notches in one call: the caller's state may not have caught up between steps.
                val steps = acc.toInt()
                if (steps != 0) {
                    acc -= steps
                    onStep(steps)
                }
            }
        }
    }

internal const val WHEEL_ZOOM_PER_NOTCH = 0.2f
