/*
 * YAPS — Non-OCR Text-Aligned Deskew & Projective Rectification Facade (Apache-2.0)
 */
package io.github.mathumaker.yaps.core.cv

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.model.AsyncStageStatus
import io.github.mathumaker.yaps.core.model.CameraIntrinsics
import io.github.mathumaker.yaps.core.model.DewarpEngineMode
import io.github.mathumaker.yaps.core.model.DewarpMeshData
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.TextUnskewData
import io.github.mathumaker.yaps.core.model.TextUnskewMode
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@Singleton
class TextUnskewEngine @Inject constructor() {

    data class DewarpResult(
        val mesh: DewarpMeshData?,
        val reliable: Boolean,
        val message: String,
    )

    /**
     * Runs the native C++20 Non-OCR Text-Aligned Deskew & Projective Rectification pipeline
     * with fail-closed 6-Gate Uncertainty Guard.
     */
    fun analyze(
        bitmap: Bitmap,
        intrinsics: CameraIntrinsics? = null,
    ): TextUnskewData {
        if (!NativeCvBridge.ensureInitialized()) {
            return TextUnskewData(
                status = AsyncStageStatus.FAILED,
                reliable = false,
                mode = TextUnskewMode.ABSTAIN_UNCERTAIN,
                abstainReason = "Native CV engine unavailable",
            )
        }
        val focalPx = if (intrinsics != null && intrinsics.focalLengthMm > 0.5f && intrinsics.sensorWidthMm > 0.5f) {
            PerspectiveWarpEngine.computeFocalLengthPx(bitmap.width, bitmap.height, intrinsics)
        } else {
            0f
        }
        val raw = NativeCvBridge.nativeAnalyzeTextUnskew(bitmap, focalPx)
        return decodeNativeResult(raw)
    }

    /**
     * Crop-relative text unskew:
     * Analyzes text line orientation & perspective inside an already-cropped, upright-rotated
     * bitmap ([warpedUprightBitmap]) and adjusts [currentRawQuad] in raw source coordinates so
     * its perspective grid lines align directly with the majority of detected text baselines.
     */
    fun analyzeWithinCrop(
        warpedUprightBitmap: Bitmap,
        currentRawQuad: NormalizedQuad,
        rotationDegrees: Int,
        intrinsics: CameraIntrinsics? = null,
    ): TextUnskewData {
        val rawResult = analyze(warpedUprightBitmap, intrinsics)
        if (!rawResult.reliable) return rawResult

        val adjustedQuad = computeAlignedCropQuad(
            currentRawQuad = currentRawQuad,
            rotationDegrees = rotationDegrees,
            warpedWidth = warpedUprightBitmap.width,
            warpedHeight = warpedUprightBitmap.height,
            unskewResult = rawResult,
        ) ?: return rawResult.copy(
            reliable = false,
            mode = TextUnskewMode.ABSTAIN_UNCERTAIN,
            quad = null,
            homography3x3 = emptyList(),
            abstainReason = "Adjusted text crop fell outside image bounds",
        )

        // The adjusted crop polygon itself aligns the grid lines to the text baselines, so
        // homography3x3 is left empty to prevent double-warping during perspective rectification.
        return rawResult.copy(
            quad = adjustedQuad,
            homography3x3 = emptyList(),
        )
    }

    /**
     * Classical Curved-Baseline Spline Dewarp ("Dewarp"):
     * Traces curved text baselines inside [warpedUprightBitmap], fits Huber-IRLS polynomials,
     * and returns a monotonic `9 x 13` [DewarpMeshData] mapped back to RAW source coordinates.
     * Seamlessly falls back to planar [analyze] rotation/perspective rectification when flat.
     */
    fun analyzeCurvedDewarp(
        warpedUprightBitmap: Bitmap,
        currentRawQuad: NormalizedQuad,
        rotationDegrees: Int,
        intrinsics: CameraIntrinsics? = null,
    ): DewarpResult {
        if (!NativeCvBridge.ensureInitialized()) {
            return DewarpResult(null, false, "Native CV engine unavailable")
        }
        if (warpedUprightBitmap.width < 32 || warpedUprightBitmap.height < 32) {
            return DewarpResult(null, false, "Bitmap too small for dewarp analysis")
        }

        val rgbaBmp = if (warpedUprightBitmap.config == Bitmap.Config.ARGB_8888) {
            warpedUprightBitmap
        } else {
            warpedUprightBitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        try {
            val cols = CURVED_DEWARP_COLS
            val rows = CURVED_DEWARP_ROWS
            val raw = NativeCvBridge.nativeAnalyzeCurvedDewarp(rgbaBmp, cols, rows)
            val expectedLen = 2 + cols * rows * 2
            if (raw.size >= expectedLen && raw[0] >= 0.5f) {
                val uprightPts = FloatArray(cols * rows * 2)
                System.arraycopy(raw, 2, uprightPts, 0, uprightPts.size)
                val maxCurv = computeMaxRowCurvature(uprightPts, cols, rows)
                if (maxCurv >= FLAT_CURVATURE_THRESHOLD) {
                    val mesh = projectUprightGridToRawMesh(
                        uprightPoints = uprightPts,
                        cols = cols,
                        rows = rows,
                        currentRawQuad = currentRawQuad,
                        rotationDegrees = rotationDegrees,
                        mode = DewarpEngineMode.CLASSICAL_SPLINE,
                        confidence = raw[1].coerceIn(0f, 1f),
                        note = "Curved baseline spline dewarp",
                    )
                    return DewarpResult(
                        mesh = mesh,
                        reliable = true,
                        message = "Curved dewarp applied",
                    )
                }
            }

            // Flat page (max curvature < 0.004 * H) or sparse curves -> seamless planar fallback
            val planar = analyze(rgbaBmp, intrinsics)
            if (!planar.reliable) {
                val reason = planar.abstainReason ?: "Unable to detect text baselines"
                return DewarpResult(null, false, reason)
            }
            val planarMesh = buildPlanarMeshFromUnskew(
                currentRawQuad = currentRawQuad,
                rotationDegrees = rotationDegrees,
                warpedWidth = rgbaBmp.width,
                warpedHeight = rgbaBmp.height,
                unskewResult = planar,
                cols = cols,
                rows = rows,
            ) ?: return DewarpResult(null, false, "Planar deskew fell outside image bounds")

            return DewarpResult(
                mesh = planarMesh,
                reliable = true,
                message = "Planar deskew applied",
            )
        } finally {
            if (rgbaBmp !== warpedUprightBitmap && !rgbaBmp.isRecycled) {
                rgbaBmp.recycle()
            }
        }
    }

    companion object {
        const val NATIVE_RESULT_LENGTH = 22
        private const val CURVED_DEWARP_COLS = 9
        private const val CURVED_DEWARP_ROWS = 13
        private const val FLAT_CURVATURE_THRESHOLD = 0.004f

        internal fun unrotatePoint(p: NormalizedPoint, rotationDegrees: Int): NormalizedPoint {
            val normRot = ((rotationDegrees % 360) + 360) % 360
            return when (normRot) {
                90 -> NormalizedPoint(p.y, 1f - p.x)
                180 -> NormalizedPoint(1f - p.x, 1f - p.y)
                270 -> NormalizedPoint(1f - p.y, p.x)
                else -> p
            }
        }

        /**
         * Projects a `(cols x rows)` grid of upright source coordinates `(ux, uy)` back into
         * RAW source normalized `[0, 1]^2` coordinates via `unrotate(rotationDegrees)` and
         * `H(FULL_FRAME -> currentRawQuad.canonicalOrdered())`, keeping all points inside `[0, 1]`.
         */
        internal fun projectUprightGridToRawMesh(
            uprightPoints: FloatArray,
            cols: Int,
            rows: Int,
            currentRawQuad: NormalizedQuad,
            rotationDegrees: Int,
            mode: DewarpEngineMode,
            confidence: Float,
            note: String?,
        ): DewarpMeshData {
            val canonicalRaw = currentRawQuad.canonicalOrdered()
            val hUnitToRaw = PerspectiveWarpEngine.computeHomography(
                NormalizedQuad.FULL_FRAME,
                canonicalRaw,
            )

            fun projectGrid(shrink: Float): List<Float> {
                val out = ArrayList<Float>(cols * rows * 2)
                for (i in 0 until cols * rows) {
                    val ux = 0.5f + (uprightPoints[i * 2] - 0.5f) * shrink
                    val uy = 0.5f + (uprightPoints[i * 2 + 1] - 0.5f) * shrink
                    val rawPt = PerspectiveWarpEngine.projectPoint(
                        hUnitToRaw,
                        unrotatePoint(NormalizedPoint(ux, uy), rotationDegrees),
                    )
                    out.add(rawPt.x)
                    out.add(rawPt.y)
                }
                return out
            }

            fun allInside(pts: List<Float>): Boolean {
                for (v in pts) {
                    if (v < 0f || v > 1f || !v.isFinite()) return false
                }
                return true
            }

            var rawPts = projectGrid(1.0f)
            if (!allInside(rawPts)) {
                var lo = 0.50f
                var hi = 1.0f
                var best: List<Float>? = null
                for (iter in 0 until 12) {
                    val mid = 0.5f * (lo + hi)
                    val cand = projectGrid(mid)
                    if (allInside(cand)) {
                        best = cand
                        lo = mid
                    } else {
                        hi = mid
                    }
                }
                rawPts = (best ?: rawPts).map { it.coerceIn(0f, 1f) }
            }

            return DewarpMeshData(
                mode = mode,
                cols = cols,
                rows = rows,
                points = rawPts,
                confidence = confidence.coerceIn(0f, 1f),
                note = note,
            )
        }

        private fun computeMaxRowCurvature(uprightPts: FloatArray, cols: Int, rows: Int): Float {
            var maxDev = 0f
            for (r in 0 until rows) {
                val rowOff = r * cols * 2
                val x0 = uprightPts[rowOff]
                val y0 = uprightPts[rowOff + 1]
                val x1 = uprightPts[rowOff + (cols - 1) * 2]
                val y1 = uprightPts[rowOff + (cols - 1) * 2 + 1]
                val dx = x1 - x0
                val dy = y1 - y0
                val len = hypot(dx, dy).coerceAtLeast(1e-5f)
                for (c in 1 until cols - 1) {
                    val px = uprightPts[rowOff + c * 2]
                    val py = uprightPts[rowOff + c * 2 + 1]
                    val dev = abs((px - x0) * dy - (py - y0) * dx) / len
                    if (dev > maxDev) maxDev = dev
                }
            }
            return maxDev
        }

        private fun buildPlanarMeshFromUnskew(
            currentRawQuad: NormalizedQuad,
            rotationDegrees: Int,
            warpedWidth: Int,
            warpedHeight: Int,
            unskewResult: TextUnskewData,
            cols: Int,
            rows: Int,
        ): DewarpMeshData? {
            if (!unskewResult.reliable || warpedWidth <= 0 || warpedHeight <= 0) return null
            val evalPoint = createUprightUnrectifier(warpedWidth, warpedHeight, unskewResult)
                ?: return null

            val canonicalRaw = currentRawQuad.canonicalOrdered()
            val hUnitToRaw = PerspectiveWarpEngine.computeHomography(
                NormalizedQuad.FULL_FRAME,
                canonicalRaw,
            )

            fun cornersInside(scale: Float): Boolean {
                return NormalizedQuad.FULL_FRAME.asList().all { c ->
                    val up = evalPoint(c.x, c.y, scale)
                    val rp = PerspectiveWarpEngine.projectPoint(hUnitToRaw, unrotatePoint(up, rotationDegrees))
                    rp.x in 0f..1f && rp.y in 0f..1f
                }
            }

            var bestScale = 1.0f
            if (!cornersInside(1.0f)) {
                var lo = 0.50f
                var hi = 1.0f
                for (iter in 0 until 14) {
                    val mid = 0.5f * (lo + hi)
                    if (cornersInside(mid)) {
                        bestScale = mid
                        lo = mid
                    } else {
                        hi = mid
                    }
                }
                if (!cornersInside(bestScale)) bestScale = 0.92f
            }

            val uprightPts = FloatArray(cols * rows * 2)
            for (r in 0 until rows) {
                val v = r.toFloat() / (rows - 1)
                for (c in 0 until cols) {
                    val u = c.toFloat() / (cols - 1)
                    val up = evalPoint(u, v, bestScale)
                    val idx = (r * cols + c) * 2
                    uprightPts[idx] = up.x
                    uprightPts[idx + 1] = up.y
                }
            }

            val tl = evalPoint(0f, 0f, bestScale)
            val tr = evalPoint(1f, 0f, bestScale)
            val br = evalPoint(1f, 1f, bestScale)
            val bl = evalPoint(0f, 1f, bestScale)
            val checkQuad = NormalizedQuad(
                PerspectiveWarpEngine.projectPoint(hUnitToRaw, unrotatePoint(tl, rotationDegrees)),
                PerspectiveWarpEngine.projectPoint(hUnitToRaw, unrotatePoint(tr, rotationDegrees)),
                PerspectiveWarpEngine.projectPoint(hUnitToRaw, unrotatePoint(br, rotationDegrees)),
                PerspectiveWarpEngine.projectPoint(hUnitToRaw, unrotatePoint(bl, rotationDegrees)),
            ).canonicalOrdered().clamped()
            if (!checkQuad.isConvex() || checkQuad.area() < 0.03f) return null

            return projectUprightGridToRawMesh(
                uprightPoints = uprightPts,
                cols = cols,
                rows = rows,
                currentRawQuad = currentRawQuad,
                rotationDegrees = rotationDegrees,
                mode = DewarpEngineMode.CLASSICAL_SPLINE,
                confidence = unskewResult.confidence,
                note = "Planar text-aligned dewarp",
            )
        }

        private fun createUprightUnrectifier(
            warpedWidth: Int,
            warpedHeight: Int,
            unskewResult: TextUnskewData,
        ): ((Float, Float, Float) -> NormalizedPoint)? {
            val useProjectiveH = (unskewResult.mode == TextUnskewMode.HORIZONTAL_VP_ONLY ||
                unskewResult.mode == TextUnskewMode.FULL_METRIC_HV) &&
                unskewResult.homography3x3.size == 9
            val hInv = if (useProjectiveH) invert3x3(unskewResult.homography3x3) else null
            if (useProjectiveH && hInv == null) return null

            if (hInv != null) {
                val unitMapped = NormalizedQuad.FULL_FRAME.asList().map { p ->
                    PerspectiveWarpEngine.projectPoint(hInv, p)
                }
                val rawArea = NormalizedQuad(unitMapped[0], unitMapped[1], unitMapped[2], unitMapped[3]).area()
                val baseRectScale = if (rawArea > 0.05f) (1f / sqrt(rawArea)).coerceIn(0.65f, 1.35f) else 1f
                val centerRect = PerspectiveWarpEngine.projectPoint(hInv, NormalizedPoint(0.5f, 0.5f))
                val offsetX = 0.5f - centerRect.x
                val offsetY = 0.5f - centerRect.y
                return { u, v, scale ->
                    val s = baseRectScale * scale
                    val rp = NormalizedPoint(
                        x = 0.5f + (u - 0.5f) * s,
                        y = 0.5f + (v - 0.5f) * s,
                    )
                    val mp = PerspectiveWarpEngine.projectPoint(hInv, rp)
                    NormalizedPoint(mp.x + offsetX, mp.y + offsetY)
                }
            }

            val rad = unskewResult.detectedSkewDegrees * (PI / 180.0)
            val cosA = cos(rad).toFloat()
            val sinA = sin(rad).toFloat()
            return { u, v, scale ->
                val dx = (u - 0.5f) * warpedWidth * scale
                val dy = (v - 0.5f) * warpedHeight * scale
                val rx = dx * cosA - dy * sinA
                val ry = dx * sinA + dy * cosA
                NormalizedPoint(
                    x = (rx + warpedWidth * 0.5f) / warpedWidth,
                    y = (ry + warpedHeight * 0.5f) / warpedHeight,
                )
            }
        }

        /**
         * Maps a text-line correction detected in upright cropped page space back onto [currentRawQuad]
         * in raw source image coordinates, preserving exact text-line parallelism and keeping all 4
         * corners strictly inside `[0, 1]`.
         */
        fun computeAlignedCropQuad(
            currentRawQuad: NormalizedQuad,
            rotationDegrees: Int,
            warpedWidth: Int,
            warpedHeight: Int,
            unskewResult: TextUnskewData,
        ): NormalizedQuad? {
            if (!unskewResult.reliable || warpedWidth <= 0 || warpedHeight <= 0) return null

            val evalPoint = createUprightUnrectifier(warpedWidth, warpedHeight, unskewResult)
                ?: return null

            fun computeUprightCorners(scale: Float): List<NormalizedPoint> =
                NormalizedQuad.FULL_FRAME.asList().map { p -> evalPoint(p.x, p.y, scale) }

            // Step 2: Undo display rotationDegrees CW to get pre-rotation warped unit-square coords
            // Step 3: Project through H(unit square -> currentRawQuad) back into raw source space.
            // If rotation causes a corner to overshoot [0, 1] of the raw photo, shrink in rectified
            // space so parallelism / vanishing points with text lines stay 100% exact!
            val canonicalRaw = currentRawQuad.canonicalOrdered()
            val hUnitToRaw = PerspectiveWarpEngine.computeHomography(
                NormalizedQuad.FULL_FRAME,
                canonicalRaw,
            )

            fun projectScaled(scale: Float): List<NormalizedPoint> = computeUprightCorners(scale).map { p ->
                PerspectiveWarpEngine.projectPoint(hUnitToRaw, unrotatePoint(p, rotationDegrees))
            }

            fun allInside(pts: List<NormalizedPoint>): Boolean =
                pts.all { it.x in 0f..1f && it.y in 0f..1f }

            var rawPts = projectScaled(1.0f)
            if (!allInside(rawPts)) {
                var lo = 0.50f
                var hi = 1.0f
                var bestPts: List<NormalizedPoint>? = null
                for (iter in 0 until 14) {
                    val mid = 0.5f * (lo + hi)
                    val cand = projectScaled(mid)
                    if (allInside(cand)) {
                        bestPts = cand
                        lo = mid
                    } else {
                        hi = mid
                    }
                }
                rawPts = bestPts ?: projectScaled(0.95f).map { it.clamped() }
            }

            val resultQuad = NormalizedQuad(rawPts[0], rawPts[1], rawPts[2], rawPts[3])
                .canonicalOrdered()
                .clamped()
            return if (resultQuad.isConvex() && resultQuad.area() >= 0.03f) resultQuad else null
        }

        private fun invert3x3(m: List<Float>): FloatArray? {
            if (m.size < 9) return null
            val a = m[0].toDouble(); val b = m[1].toDouble(); val c = m[2].toDouble()
            val d = m[3].toDouble(); val e = m[4].toDouble(); val f = m[5].toDouble()
            val g = m[6].toDouble(); val h = m[7].toDouble(); val i = m[8].toDouble()
            val c00 = e * i - f * h
            val c01 = -(d * i - f * g)
            val c02 = d * h - e * g
            val det = a * c00 + b * c01 + c * c02
            if (abs(det) < 1e-10) return null
            val invDet = 1.0 / det
            val c10 = -(b * i - c * h)
            val c11 = a * i - c * g
            val c12 = -(a * h - b * g)
            val c20 = b * f - c * e
            val c21 = -(a * f - c * d)
            val c22 = a * e - b * d
            return floatArrayOf(
                (c00 * invDet).toFloat(), (c10 * invDet).toFloat(), (c20 * invDet).toFloat(),
                (c01 * invDet).toFloat(), (c11 * invDet).toFloat(), (c21 * invDet).toFloat(),
                (c02 * invDet).toFloat(), (c12 * invDet).toFloat(), (c22 * invDet).toFloat(),
            )
        }

        fun decodeNativeResult(raw: FloatArray): TextUnskewData {
            if (raw.size < NATIVE_RESULT_LENGTH) {
                return TextUnskewData(
                    status = AsyncStageStatus.FAILED,
                    reliable = false,
                    mode = TextUnskewMode.ABSTAIN_UNCERTAIN,
                    abstainReason = "Malformed native unskew result",
                )
            }
            val modeCode = raw[0].roundToInt()
            val mode = when (modeCode) {
                0 -> TextUnskewMode.NONE
                1 -> TextUnskewMode.ROTATION_2D
                2 -> TextUnskewMode.HORIZONTAL_VP_ONLY
                3 -> TextUnskewMode.FULL_METRIC_HV
                else -> TextUnskewMode.ABSTAIN_UNCERTAIN
            }
            val reliable = raw[1] >= 0.5f &&
                (mode == TextUnskewMode.ROTATION_2D ||
                    mode == TextUnskewMode.HORIZONTAL_VP_ONLY ||
                    mode == TextUnskewMode.FULL_METRIC_HV)
            val confidence = raw[2].coerceIn(0f, 1f)
            val angleDeg = raw[3]
            val homography = List(9) { raw[4 + it] }
            val quad = NormalizedQuad(
                topLeft = NormalizedPoint(raw[13], raw[14]),
                topRight = NormalizedPoint(raw[15], raw[16]),
                bottomRight = NormalizedPoint(raw[17], raw[18]),
                bottomLeft = NormalizedPoint(raw[19], raw[20]),
            ).clamped()
            val abstainCode = raw[21].roundToInt()
            val abstainReason = when (abstainCode) {
                0 -> null
                1 -> "Insufficient text glyphs for reliable alignment"
                2 -> "Non-text content or high stroke-width variance"
                3 -> "Too few consistent text baselines detected"
                4 -> "Low text line orientation consensus"
                5 -> "Failed spectral/projection cross-verification"
                6 -> "Page text is already straight"
                7 -> "Estimated projective tilt exceeded safety limit"
                else -> "Uncertain text geometry"
            }

            return TextUnskewData(
                status = AsyncStageStatus.READY,
                reliable = reliable,
                confidence = confidence,
                detectedSkewDegrees = angleDeg,
                mode = mode,
                homography3x3 = if (reliable) homography else emptyList(),
                quad = if (reliable && quad.isConvex()) quad else null,
                abstainReason = abstainReason,
            )
        }
    }
}
