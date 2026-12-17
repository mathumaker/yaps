package io.github.mathumaker.yaps.core.cv

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import org.junit.Test

/** Wave 10: exact inverse-mapped finger-mask reprojection across (extreme) re-crops. */
class MaskReprojectionTest {

    private val full = NormalizedQuad(
        NormalizedPoint(0.10f, 0.10f), NormalizedPoint(0.90f, 0.10f),
        NormalizedPoint(0.90f, 0.90f), NormalizedPoint(0.10f, 0.90f),
    )

    private fun blob(w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int): ByteArray {
        val b = ByteArray(w * h)
        for (y in y0 until y1) for (x in x0 until x1) b[y * w + x] = 0xFF.toByte()
        return b
    }

    private fun on(b: ByteArray, i: Int) = (b[i].toInt() and 0xFF) >= 128

    @Test
    fun identity_isExact() {
        val m = blob(400, 500, 340, 200, 400, 300)
        val (out, n) = PerspectiveWarpEngine.reprojectAlphaBytes(m, 400, 500, full, 0, full, 0, 400, 500)
        assertThat(n).isEqualTo(60 * 100)
        assertThat(out.contentEquals(m)).isTrue()
    }

    @Test
    fun rotationOnly_rotatesBlob() {
        val m = blob(400, 500, 0, 0, 40, 50) // top-left corner of the page
        val (out, n) = PerspectiveWarpEngine.reprojectAlphaBytes(m, 400, 500, full, 0, full, 90, 500, 400)
        assertThat(n).isGreaterThan(1500)
        // 90 deg CW: the old top-left corner becomes the new top-right corner
        assertThat(on(out, 0 * 500 + 495)).isTrue()
        assertThat(on(out, 0 * 500 + 2)).isFalse()
    }

    @Test
    fun expandedCrop_shiftsBlobInward() {
        val m = blob(400, 500, 340, 200, 400, 300)
        val expanded = NormalizedQuad(
            NormalizedPoint(0.10f, 0.10f), NormalizedPoint(0.98f, 0.10f),
            NormalizedPoint(0.98f, 0.90f), NormalizedPoint(0.10f, 0.90f),
        )
        val (out, n) = PerspectiveWarpEngine.reprojectAlphaBytes(m, 400, 500, full, 0, expanded, 0, 400, 500)
        assertThat(n).isGreaterThan(1000)
        assertThat(on(out, 250 * 400 + 335)).isTrue()
        assertThat(on(out, 250 * 400 + 380)).isFalse()
    }

    @Test
    fun extremeRotatedKeystoneCrop_roundTripsWithoutSmear() {
        val m = blob(400, 500, 170, 220, 230, 280)
        val extreme = NormalizedQuad(
            NormalizedPoint(0.50f, 0.36f), NormalizedPoint(0.66f, 0.52f),
            NormalizedPoint(0.50f, 0.64f), NormalizedPoint(0.40f, 0.50f),
        )
        val (fwd, fwdN) = PerspectiveWarpEngine.reprojectAlphaBytes(m, 400, 500, full, 0, extreme, 90, 300, 300)
        assertThat(fwdN).isGreaterThan(1000)
        val (back, _) = PerspectiveWarpEngine.reprojectAlphaBytes(fwd, 300, 300, extreme, 90, full, 0, 400, 500)
        var outside = 0
        var inter = 0
        for (i in m.indices) {
            if (on(back, i) && !on(m, i)) outside++
            if (on(back, i) && on(m, i)) inter++
        }
        assertThat(inter).isGreaterThan(2000)
        assertThat(outside.toDouble() / inter).isLessThan(0.08)
    }

    @Test
    fun disjointCrop_yieldsNothing() {
        val m = blob(400, 500, 170, 220, 230, 280)
        val disjoint = NormalizedQuad(
            NormalizedPoint(0.70f, 0.70f), NormalizedPoint(0.88f, 0.72f),
            NormalizedPoint(0.86f, 0.88f), NormalizedPoint(0.72f, 0.86f),
        )
        val (_, n) = PerspectiveWarpEngine.reprojectAlphaBytes(m, 400, 500, full, 0, disjoint, 0, 200, 200)
        assertThat(n).isEqualTo(0)
    }
}
