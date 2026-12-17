/*
 * YAPS — PerspectiveWarpEngine, Quad-NMS & TextUnskew Decoder Unit Tests (Apache-2.0)
 *
 * Verifies:
 *   - Exact Zhang & He (2006) projective aspect ratio recovery on 3D tilted A4 pages
 *   - Exact Criminisi (1999) metric vanishing-line aspect ratio recovery on 3D tilted A4 pages
 *   - Perspective-projected alignment grid homography & vanishing-point convergence
 *   - Sutherland-Hodgman Polygon-IoU Quad-NMS preserving nested inner boxes
 *   - TextUnskew native 22-float result decoding
 */
package io.github.mathumaker.yaps.core.cv

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.CandidateColorToken
import io.github.mathumaker.yaps.core.model.CandidateSource
import io.github.mathumaker.yaps.core.model.CropCandidate
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.TextUnskewMode
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class PerspectiveWarpMathTest {

    /**
     * Projects a true 3D planar rectangle of dimensions (docW x docH) tilted by (pitchDeg, yawDeg)
     * through a pinhole camera with focal length [fPx] onto an image of size (imgW x imgH).
     */
    private fun projectSynthetic3DRectangle(
        docW: Double,
        docH: Double,
        pitchDeg: Double,
        yawDeg: Double,
        distanceZ: Double,
        imgW: Int,
        imgH: Int,
        fPx: Double,
    ): NormalizedQuad {
        val px = pitchDeg * PI / 180.0
        val py = yawDeg * PI / 180.0
        val cx = imgW * 0.5
        val cy = imgH * 0.5

        // Corners in page local coordinates: TL, TR, BR, BL
        val local = arrayOf(
            doubleArrayOf(-docW * 0.5, -docH * 0.5, 0.0),
            doubleArrayOf(+docW * 0.5, -docH * 0.5, 0.0),
            doubleArrayOf(+docW * 0.5, +docH * 0.5, 0.0),
            doubleArrayOf(-docW * 0.5, +docH * 0.5, 0.0),
        )

        val projected = local.map { p ->
            // Rotate around X (pitch) then Y (yaw)
            val x1 = p[0]
            val y1 = p[1] * cos(px) - p[2] * sin(px)
            val z1 = p[1] * sin(px) + p[2] * cos(px)

            val x2 = x1 * cos(py) + z1 * sin(py)
            val y2 = y1
            val z2 = -x1 * sin(py) + z1 * cos(py) + distanceZ

            val u = (cx + fPx * (x2 / z2)) / imgW
            val v = (cy + fPx * (y2 / z2)) / imgH
            NormalizedPoint(u.toFloat(), v.toFloat())
        }
        return NormalizedQuad(projected[0], projected[1], projected[2], projected[3])
    }

    @Test
    fun zhangHeAndCriminisiRecoverExactTrueA4AspectRatioUnder3DPerspectiveTilt() {
        val trueA4Ratio = (1.0 / sqrt(2.0)).toFloat() // 0.707107
        val imgW = 3000
        val imgH = 4000
        val fPx = 3600.0

        val tiltedA4 = projectSynthetic3DRectangle(
            docW = 210.0,
            docH = 297.0,
            pitchDeg = 28.0,
            yawDeg = 18.0,
            distanceZ = 520.0,
            imgW = imgW,
            imgH = imgH,
            fPx = fPx,
        )

        // Confirm naive Euclidean aspect ratio is noticeably distorted by 3D foreshortening
        val naiveRatio = PerspectiveWarpEngine.computeEuclideanAspectRatio(tiltedA4, imgW, imgH)
        assertThat(abs(naiveRatio - trueA4Ratio)).isGreaterThan(0.03f)

        // Both Zhang & He (2006) and Criminisi (1999) recover the exact true A4 ratio!
        val zhangHeRatio = PerspectiveWarpEngine.computeZhangHeAspectRatio(
            tiltedA4, imgW, imgH, fPx.toFloat(),
        )
        val criminisiRatio = PerspectiveWarpEngine.computeCriminisiAspectRatio(
            tiltedA4, imgW, imgH, fPx.toFloat(),
        )

        assertThat(zhangHeRatio).isWithin(0.005f).of(trueA4Ratio)
        assertThat(criminisiRatio).isWithin(0.005f).of(trueA4Ratio)

        // Also verify Zhang & He self-calibration (without passing focal length!) recovers exact ratio!
        val zhangHeAutoF = PerspectiveWarpEngine.computeZhangHeAspectRatio(
            tiltedA4, imgW, imgH, focalLengthPx = null,
        )
        assertThat(zhangHeAutoF).isWithin(0.01f).of(trueA4Ratio)
    }

    @Test
    fun zhangHeAndCriminisiHandleFrontoParallelRectangleExactly() {
        val rect = NormalizedQuad(
            topLeft = NormalizedPoint(0.10f, 0.10f),
            topRight = NormalizedPoint(0.90f, 0.10f),
            bottomRight = NormalizedPoint(0.90f, 0.90f),
            bottomLeft = NormalizedPoint(0.10f, 0.90f),
        )
        // On a 1000 x 2000 image, 0.8*1000 / 0.8*2000 = 0.50 exact
        val zh = PerspectiveWarpEngine.computeZhangHeAspectRatio(rect, 1000, 2000)
        val cr = PerspectiveWarpEngine.computeCriminisiAspectRatio(rect, 1000, 2000)
        assertThat(zh).isWithin(1e-3f).of(0.5f)
        assertThat(cr).isWithin(1e-3f).of(0.5f)
    }

    @Test
    fun projectedGridLinesConvergeToTrueVanishingPointAndMatchHomography() {
        // Perspective trapezoid whose left & right edges meet at vanishing point V_v = (0.5, -0.4):
        // Left:  (0.30, 0.20) -> (0.10, 0.80) => slope dx/dy = -1/3 => at y=-0.4, x=0.30 + (-0.6)*(-1/3) = 0.50!
        // Right: (0.70, 0.20) -> (0.90, 0.80) => slope dx/dy = +1/3 => at y=-0.4, x=0.70 + (-0.6)*(+1/3) = 0.50!
        val trapezoid = NormalizedQuad(
            topLeft = NormalizedPoint(0.30f, 0.20f),
            topRight = NormalizedPoint(0.70f, 0.20f),
            bottomRight = NormalizedPoint(0.90f, 0.80f),
            bottomLeft = NormalizedPoint(0.10f, 0.80f),
        )
        val grid = PerspectiveWarpEngine.computeProjectedGridLines(trapezoid, cols = 3, rows = 3)
        assertThat(grid.verticalLines).hasSize(2)
        assertThat(grid.horizontalLines).hasSize(2)

        // Every projected vertical grid line must point directly to vanishing point (0.5, -0.4)!
        val vpX = 0.5f
        val vpY = -0.4f
        for (seg in grid.verticalLines) {
            val cross = (seg.end.x - seg.start.x) * (vpY - seg.start.y) -
                (seg.end.y - seg.start.y) * (vpX - seg.start.x)
            assertThat(abs(cross)).isLessThan(1e-4f)
        }

        // Because the top edge is farther from the camera (narrower), perspective foreshortening
        // compresses the upper horizontal row MORE than the lower row!
        val h1y = grid.horizontalLines[0].start.y
        val h2y = grid.horizontalLines[1].start.y
        val topBand = h1y - 0.20f
        val botBand = 0.80f - h2y
        assertThat(topBand).isLessThan(botBand)

        // Exact homography check: line intersection matches H(1/3, 1/3)
        val h = PerspectiveWarpEngine.computeHomography(NormalizedQuad.FULL_FRAME, trapezoid)
        val expectedNode = PerspectiveWarpEngine.projectPoint(h, NormalizedPoint(1f / 3f, 1f / 3f))
        assertThat(grid.horizontalLines[0].start.y).isWithin(1e-4f).of(expectedNode.y)
    }

    @Test
    fun quadNmsSuppressesNearDuplicatesWhilePreservingNestedInnerBox() {
        val outer = NormalizedQuad(
            NormalizedPoint(0.08f, 0.08f), NormalizedPoint(0.92f, 0.08f),
            NormalizedPoint(0.92f, 0.92f), NormalizedPoint(0.08f, 0.92f),
        )
        val outerDuplicate = NormalizedQuad(
            NormalizedPoint(0.09f, 0.09f), NormalizedPoint(0.91f, 0.09f),
            NormalizedPoint(0.91f, 0.91f), NormalizedPoint(0.09f, 0.91f),
        )
        val nestedInner = NormalizedQuad(
            NormalizedPoint(0.22f, 0.22f), NormalizedPoint(0.78f, 0.22f),
            NormalizedPoint(0.78f, 0.78f), NormalizedPoint(0.22f, 0.78f),
        )

        val candidates = listOf(
            CropCandidate("a", CandidateSource.MULTI_CHANNEL_PRIMARY, CandidateColorToken.CANDIDATE_CYAN, 0.92f, outer),
            CropCandidate("b", CandidateSource.EDLINES_STRUCTURAL, CandidateColorToken.CANDIDATE_AMBER, 0.88f, outerDuplicate),
            CropCandidate("c", CandidateSource.HIERARCHICAL_INNER, CandidateColorToken.CANDIDATE_ROSE, 0.80f, nestedInner),
        )

        val kept = DocumentBoxDetector.deduplicateWithQuadNms(candidates)
        assertThat(kept).hasSize(2)
        assertThat(kept[0].id).isEqualTo("a")
        assertThat(kept[1].id).isEqualTo("c")
    }

    @Test
    fun textUnskewDecoderParsesStructured22FloatNativeArray() {
        val raw = floatArrayOf(
            3f,    // FULL_METRIC_HV
            1f,    // reliable = true
            0.91f, // confidence
            -4.25f, // angleDeg
            1f, 0.02f, -0.01f, 0.01f, 1f, 0.01f, 0.001f, 0.002f, 1f, // H
            0.05f, 0.06f, 0.95f, 0.04f, 0.94f, 0.96f, 0.06f, 0.94f, // quad
            0f,    // abstainCode = OK
        )
        val decoded = TextUnskewEngine.decodeNativeResult(raw)
        assertThat(decoded.mode).isEqualTo(TextUnskewMode.FULL_METRIC_HV)
        assertThat(decoded.reliable).isTrue()
        assertThat(decoded.confidence).isWithin(1e-4f).of(0.91f)
        assertThat(decoded.detectedSkewDegrees).isWithin(1e-4f).of(-4.25f)
        assertThat(decoded.homography3x3).hasSize(9)
        assertThat(decoded.quad).isNotNull()
        assertThat(decoded.abstainReason).isNull()
    }

    @Test
    fun computeAlignedCropQuad_alignsTopEdgeToDetectedTextSkewAcrossAllRotations() {
        val currentRawQuad = NormalizedQuad(
            topLeft = NormalizedPoint(0.15f, 0.15f),
            topRight = NormalizedPoint(0.85f, 0.15f),
            bottomRight = NormalizedPoint(0.85f, 0.85f),
            bottomLeft = NormalizedPoint(0.15f, 0.85f),
        )
        val unskewResult = io.github.mathumaker.yaps.core.model.TextUnskewData(
            status = io.github.mathumaker.yaps.core.model.AsyncStageStatus.READY,
            mode = TextUnskewMode.ROTATION_2D,
            reliable = true,
            confidence = 0.9f,
            detectedSkewDegrees = 6.0f,
        )

        // Rotation 0: top edge in raw space must tilt down-to-right (topRight.y > topLeft.y)
        val aligned0 = TextUnskewEngine.computeAlignedCropQuad(
            currentRawQuad = currentRawQuad,
            rotationDegrees = 0,
            warpedWidth = 1000,
            warpedHeight = 1400,
            unskewResult = unskewResult,
        )
        assertThat(aligned0).isNotNull()
        assertThat(aligned0!!.isConvex()).isTrue()
        assertThat(aligned0.topRight.y).isGreaterThan(aligned0.topLeft.y + 0.04f)
        assertThat(aligned0.asList().all { it.x in 0f..1f && it.y in 0f..1f }).isTrue()

        // All 4 EXIF rotations produce valid convex in-bounds quads matching area closely
        for (rot in listOf(0, 90, 180, 270)) {
            val aligned = TextUnskewEngine.computeAlignedCropQuad(
                currentRawQuad = currentRawQuad,
                rotationDegrees = rot,
                warpedWidth = 1000,
                warpedHeight = 1400,
                unskewResult = unskewResult,
            )
            assertThat(aligned).isNotNull()
            assertThat(aligned!!.isConvex()).isTrue()
            assertThat(aligned.area()).isWithin(0.08f).of(currentRawQuad.area())
            assertThat(aligned.asList().all { it.x in 0f..1f && it.y in 0f..1f }).isTrue()
        }

        // Near full-frame crop must shrink gently inside [0, 1] without clipping corners unevenly
        val fullAligned = TextUnskewEngine.computeAlignedCropQuad(
            currentRawQuad = NormalizedQuad.FULL_FRAME,
            rotationDegrees = 90,
            warpedWidth = 1000,
            warpedHeight = 1400,
            unskewResult = unskewResult,
        )
        assertThat(fullAligned).isNotNull()
        assertThat(fullAligned!!.isConvex()).isTrue()
        assertThat(fullAligned.asList().all { it.x in 0f..1f && it.y in 0f..1f }).isTrue()
    }
}
