/*
 * YAPS — MagneticEdgeSnapper Unit Tests (Apache-2.0)
 *
 * Verifies:
 *   - 11dp capture vs 22dp release asymmetric hysteresis
 *   - 0.12x elastic breakaway pull while locked
 *   - 90ms re-lock cooldown after release
 *   - >750 dp/s fast-drag speed damping
 *   - Adjacent-rail homogeneous line intersection on a perspective trapezoid
 *   - Corner-drag snap-OFF contract
 *   - Strict convexity guard
 */
package io.github.mathumaker.yaps.core.cv

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import org.junit.Test
import kotlin.math.abs

class MagneticEdgeSnapperTest {

    // Viewport: 400dp x 500dp => 1dp vertical = 0.002 norm; 11dp = 0.022 norm; 22dp = 0.044 norm
    private val vpW = 400f
    private val vpH = 500f

    private fun horizontalSegment(id: Int, y: Float, x1: Float = 0.1f, x2: Float = 0.9f) =
        SnapLineSegment(
            id = id,
            x1 = x1, y1 = y, x2 = x2, y2 = y,
            nx = 0f, ny = 1f,
            strength = 0.95f,
            source = SnapSegmentSource.EDLINES,
        )

    @Test
    fun captureAndReleaseHysteresisWithElasticPullAndCooldown() {
        val targetY = 0.20f
        val seg = horizontalSegment(id = 42, y = targetY)
        val snapper = MagneticEdgeSnapper(field = SnapTargetField(listOf(seg)))

        var quad = NormalizedQuad(
            topLeft = NormalizedPoint(0.15f, 0.30f),
            topRight = NormalizedPoint(0.85f, 0.30f),
            bottomRight = NormalizedPoint(0.85f, 0.85f),
            bottomLeft = NormalizedPoint(0.15f, 0.85f),
        )
        snapper.beginEdgeDrag(edgeIndex = 0, currentQuad = quad, timestampMs = 0L)

        // 1. At 15dp away from segment (0.20 + 15/500 = 0.23): outside 11dp capture -> stays FREE
        val step1 = snapper.dragEdge(quad, 0, NormalizedPoint(0.50f, 0.230f), vpW, vpH, 100L)
        quad = step1.quad
        assertThat(step1.state).isEqualTo(SnapLockState.FREE)
        assertThat(step1.shouldTriggerHaptic).isFalse()
        assertThat(quad.topLeft.y).isWithin(1e-4f).of(0.230f)

        // 2. Move inside 11dp capture (at 6dp away: 0.20 + 6/500 = 0.212) -> LOCKS & fires haptic!
        val step2 = snapper.dragEdge(quad, 0, NormalizedPoint(0.50f, 0.212f), vpW, vpH, 200L)
        quad = step2.quad
        assertThat(step2.state).isEqualTo(SnapLockState.LOCKED)
        assertThat(step2.lockedSegmentId).isEqualTo(42)
        assertThat(step2.shouldTriggerHaptic).isTrue()
        // Elastic 0.12x pull: 0.20 + 0.12 * 0.012 = 0.20144
        assertThat(quad.topLeft.y).isWithin(1e-4f).of(0.20144f)

        // 3. Pull back to 16dp away (0.20 + 16/500 = 0.232): > 11dp capture, < 22dp release -> STAYS LOCKED!
        val step3 = snapper.dragEdge(quad, 0, NormalizedPoint(0.50f, 0.232f), vpW, vpH, 300L)
        quad = step3.quad
        assertThat(step3.state).isEqualTo(SnapLockState.LOCKED)
        assertThat(step3.shouldTriggerHaptic).isFalse()
        // Elastic tension = 0.12 * 0.032 = 0.00384 => 0.20384
        assertThat(quad.topLeft.y).isWithin(1e-4f).of(0.20384f)

        // 4. Pull past 22dp release (at 24dp away: 0.20 + 24/500 = 0.248) -> RELEASES to FREE!
        val step4 = snapper.dragEdge(quad, 0, NormalizedPoint(0.50f, 0.248f), vpW, vpH, 400L)
        quad = step4.quad
        assertThat(step4.state).isEqualTo(SnapLockState.FREE)
        assertThat(step4.lockedSegmentId).isNull()
        assertThat(quad.topLeft.y).isWithin(1e-4f).of(0.248f)

        // 5. Immediately jump back to 4dp away (0.208) at +40ms (within 90ms cooldown!) -> MUST NOT re-lock!
        val step5 = snapper.dragEdge(quad, 0, NormalizedPoint(0.50f, 0.208f), vpW, vpH, 440L)
        quad = step5.quad
        assertThat(step5.state).isEqualTo(SnapLockState.FREE)

        // 6. After 90ms cooldown expires (+100ms = 500ms), slowly touch 4dp away -> re-locks cleanly!
        val step6 = snapper.dragEdge(quad, 0, NormalizedPoint(0.50f, 0.206f), vpW, vpH, 500L)
        assertThat(step6.state).isEqualTo(SnapLockState.LOCKED)
        assertThat(step6.lockedSegmentId).isEqualTo(42)
    }

    @Test
    fun adjacentRailHomogeneousIntersectionPreservesTrapezoidSideRails() {
        // Symmetric perspective trapezoid:
        // Left rail:  (0.25, 0.20) -> (0.10, 0.80)  => x = 0.25 - 0.25 * (y - 0.20)
        // Right rail: (0.75, 0.20) -> (0.90, 0.80)  => x = 0.75 + 0.25 * (y - 0.20)
        val trapezoid = NormalizedQuad(
            topLeft = NormalizedPoint(0.25f, 0.20f),
            topRight = NormalizedPoint(0.75f, 0.20f),
            bottomRight = NormalizedPoint(0.90f, 0.80f),
            bottomLeft = NormalizedPoint(0.10f, 0.80f),
        )
        val snapTarget = horizontalSegment(id = 7, y = 0.36f)
        val snapper = MagneticEdgeSnapper(field = SnapTargetField(listOf(snapTarget)))

        snapper.beginEdgeDrag(edgeIndex = 0, currentQuad = trapezoid, timestampMs = 0L)
        // Drag top edge directly onto y = 0.36 (exact snap -> zero elastic offset)
        val res = snapper.dragEdge(trapezoid, 0, NormalizedPoint(0.50f, 0.36f), vpW, vpH, 100L)

        assertThat(res.state).isEqualTo(SnapLockState.LOCKED)
        // Expected intersections on the exact trapezoid side rails at y = 0.36:
        // Left x  = 0.25 - 0.25 * (0.36 - 0.20) = 0.21
        // Right x = 0.75 + 0.25 * (0.36 - 0.20) = 0.79
        assertThat(res.quad.topLeft.y).isWithin(1e-4f).of(0.36f)
        assertThat(res.quad.topRight.y).isWithin(1e-4f).of(0.36f)
        assertThat(res.quad.topLeft.x).isWithin(1e-4f).of(0.21f)
        assertThat(res.quad.topRight.x).isWithin(1e-4f).of(0.79f)
        // Bottom corners stay untouched!
        assertThat(res.quad.bottomLeft).isEqualTo(trapezoid.bottomLeft)
        assertThat(res.quad.bottomRight).isEqualTo(trapezoid.bottomRight)
    }

    @Test
    fun cornerDragExplicitlyDisablesMagneticSnapping() {
        val seg = horizontalSegment(id = 9, y = 0.20f)
        val snapper = MagneticEdgeSnapper(field = SnapTargetField(listOf(seg)))
        val quad = NormalizedQuad(
            topLeft = NormalizedPoint(0.20f, 0.25f),
            topRight = NormalizedPoint(0.80f, 0.25f),
            bottomRight = NormalizedPoint(0.80f, 0.80f),
            bottomLeft = NormalizedPoint(0.20f, 0.80f),
        )

        snapper.beginCornerDrag(cornerIndex = 0, currentQuad = quad)
        assertThat(snapper.snapEnabled).isFalse()

        // Move TL corner to 3dp away from strong snap line y = 0.20 (at y = 0.206)
        val update = snapper.dragCorner(quad, 0, NormalizedPoint(0.22f, 0.206f), vpW, vpH)
        assertThat(update.snapEnabled).isFalse()
        assertThat(update.accepted).isTrue()
        // Exact un-snapped finger coordinates preserved!
        assertThat(update.quad.topLeft.x).isWithin(1e-5f).of(0.22f)
        assertThat(update.quad.topLeft.y).isWithin(1e-5f).of(0.206f)
        // Other 3 corners untouched
        assertThat(update.quad.topRight).isEqualTo(quad.topRight)
    }

    @Test
    fun fastSwipeSpeedDampingHalvesCaptureRadius() {
        val seg = horizontalSegment(id = 11, y = 0.50f)
        val snapper = MagneticEdgeSnapper(field = SnapTargetField(listOf(seg)))
        val quad = NormalizedQuad(
            topLeft = NormalizedPoint(0.15f, 0.20f),
            topRight = NormalizedPoint(0.85f, 0.20f),
            bottomRight = NormalizedPoint(0.85f, 0.85f),
            bottomLeft = NormalizedPoint(0.15f, 0.85f),
        )
        snapper.beginEdgeDrag(edgeIndex = 0, currentQuad = quad, timestampMs = 0L)
        // First touch at y = 0.20 (t = 0)
        snapper.dragEdge(quad, 0, NormalizedPoint(0.50f, 0.20f), vpW, vpH, 10L)
        // Fast swipe: move 142dp in 100ms (= 1420 dp/s > 750 dp/s!) landing 8dp from y=0.50 (at 0.484)
        // 8dp is inside normal 11dp capture, but OUTSIDE damped 5.5dp capture!
        val fastUpdate = snapper.dragEdge(quad, 0, NormalizedPoint(0.50f, 0.484f), vpW, vpH, 110L)
        assertThat(fastUpdate.state).isEqualTo(SnapLockState.FREE)
    }

    @Test
    fun convexityGuardRejectsSelfIntersectingCornerDrag() {
        val snapper = MagneticEdgeSnapper()
        val quad = NormalizedQuad(
            topLeft = NormalizedPoint(0.20f, 0.20f),
            topRight = NormalizedPoint(0.80f, 0.20f),
            bottomRight = NormalizedPoint(0.80f, 0.80f),
            bottomLeft = NormalizedPoint(0.20f, 0.80f),
        )
        snapper.beginCornerDrag(0, quad)
        // Drag TL corner past the diagonal into bottom-right quadrant (non-convex)
        val rejected = snapper.dragCorner(quad, 0, NormalizedPoint(0.85f, 0.85f), vpW, vpH)
        assertThat(rejected.accepted).isFalse()
        assertThat(rejected.quad).isEqualTo(quad)
        assertThat(abs(rejected.quad.area() - quad.area())).isLessThan(1e-6f)
    }
}
