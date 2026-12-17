/*
 * YAPS — OneEuroCornerSmoother Unit Tests (Apache-2.0)
 */
package io.github.mathumaker.yaps.core.cv

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import org.junit.Test
import kotlin.math.abs

class OneEuroCornerSmootherTest {

    private fun rectQuad(l: Float, t: Float, r: Float, b: Float) = NormalizedQuad(
        topLeft = NormalizedPoint(l, t),
        topRight = NormalizedPoint(r, t),
        bottomRight = NormalizedPoint(r, b),
        bottomLeft = NormalizedPoint(l, b),
    )

    @Test
    fun stationaryJitterIsStronglyAttenuated() {
        val smoother = OneEuroCornerSmoother(minCutoffHz = 1.2f, beta = 10.0f, dCutoffHz = 1.0f)
        val base = rectQuad(0.15f, 0.15f, 0.85f, 0.85f)
        smoother.updateWithDeltaSeconds(base, 1f / 30f)

        var maxOutputJitter = 0f
        val inputAmp = 0.012f
        for (i in 0 until 40) {
            val sign = if (i % 2 == 0) 1f else -1f
            val jitter = sign * inputAmp
            val noisy = rectQuad(
                0.15f + jitter,
                0.15f - jitter,
                0.85f + jitter,
                0.85f - jitter,
            )
            val filtered = smoother.updateWithDeltaSeconds(noisy, 1f / 30f)
            if (i >= 10) {
                maxOutputJitter = maxOf(maxOutputJitter, abs(filtered.topLeft.x - 0.15f))
            }
        }
        assertThat(maxOutputJitter).isLessThan(inputAmp * 0.45f)
    }

    @Test
    fun cyclicCornerMatchingPreventsIndexFlip() {
        val smoother = OneEuroCornerSmoother()
        val initial = rectQuad(0.20f, 0.20f, 0.80f, 0.80f)
        val out0 = smoother.updateWithDeltaSeconds(initial, 1f / 30f)

        // Feed the exact same quad with cyclically shifted corner order (TR, BR, BL, TL)
        val shifted = NormalizedQuad(
            topLeft = NormalizedPoint(0.802f, 0.201f),
            topRight = NormalizedPoint(0.801f, 0.799f),
            bottomRight = NormalizedPoint(0.199f, 0.801f),
            bottomLeft = NormalizedPoint(0.201f, 0.199f),
        )
        val out1 = smoother.updateWithDeltaSeconds(shifted, 1f / 30f)

        // Every corner must remain locked to its geometric identity, NOT jump across the page!
        assertThat(out1.topLeft.distanceTo(out0.topLeft)).isLessThan(0.01f)
        assertThat(out1.topRight.distanceTo(out0.topRight)).isLessThan(0.01f)
        assertThat(out1.bottomRight.distanceTo(out0.bottomRight)).isLessThan(0.01f)
        assertThat(out1.bottomLeft.distanceTo(out0.bottomLeft)).isLessThan(0.01f)
    }

    @Test
    fun largeJumpExceeding25PercentTriggersInstantReset() {
        val smoother = OneEuroCornerSmoother(jumpResetThreshold = 0.25f)
        val leftDoc = rectQuad(0.05f, 0.10f, 0.45f, 0.50f)
        smoother.updateWithDeltaSeconds(leftDoc, 1f / 30f)

        // Shift entire document by +0.40 horizontally (exceeds 25% threshold)
        val rightDoc = rectQuad(0.45f, 0.10f, 0.85f, 0.50f)
        val snapped = smoother.updateWithDeltaSeconds(rightDoc, 1f / 30f)

        assertThat(snapped.topLeft.x).isWithin(1e-4f).of(0.45f)
        assertThat(snapped.bottomRight.x).isWithin(1e-4f).of(0.85f)
    }

    @Test
    fun nullInputResetsFilterCleanly() {
        val smoother = OneEuroCornerSmoother()
        smoother.update(rectQuad(0.1f, 0.1f, 0.5f, 0.5f), 1_000_000_000L)
        assertThat(smoother.update(null, 1_033_000_000L)).isNull()

        val next = rectQuad(0.2f, 0.2f, 0.6f, 0.6f)
        val out = smoother.update(next, 1_066_000_000L)
        assertThat(out).isEqualTo(next)
    }
}
