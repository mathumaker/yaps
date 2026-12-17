/*
 * YAPS — Projective Aspect Ratio & Perspective Warp Engine (Apache-2.0)
 *
 * Clean-room implementations of:
 *   - Zhang & He (2006) projective planar rectangle aspect ratio
 *   - Criminisi, Reid & Zisserman (1999) metric vanishing-line planar aspect ratio
 *   - Exact perspective-projected alignment grid homography (for Crop UI overlay)
 *   - High-quality OpenCV perspective warp with rotation & optional text-unskew homography composition
 */
package io.github.mathumaker.yaps.core.cv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import io.github.mathumaker.yaps.core.model.CameraIntrinsics
import io.github.mathumaker.yaps.core.model.DewarpMeshData
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.TextUnskewData
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class GridLineSegment(
    val start: NormalizedPoint,
    val end: NormalizedPoint,
)

data class ProjectedGrid(
    val verticalLines: List<GridLineSegment>,
    val horizontalLines: List<GridLineSegment>,
)

/**
 * Padded perspective/mesh warp result carrying surrounding outside-crop camera pixels around
 * the rectified inner page rectangle `([innerX], [innerY], [innerW], [innerH])`.
 * Pixels outside the camera sensor frame have RGBA alpha = 0 (`BORDER_CONSTANT`).
 */
data class WarpedContextBitmap(
    val bitmap: Bitmap,
    val innerX: Int,
    val innerY: Int,
    val innerW: Int,
    val innerH: Int,
)

/**
 * Desktop-only replacement for the OpenCV pass of [PerspectiveWarpEngine.warpDocument] (PC Link
 * runs this engine on a GPU). Receives the forward 3x3 homography (row-major, source -> output),
 * the output size, the same linearScale and the quarter-turn rotation; returns the rotated output
 * bitmap, or null to fall back to OpenCV. Never set on Android.
 */
fun interface DesktopQuadWarpHook {
    fun warp(source: Bitmap, homography: DoubleArray, outW: Int, outH: Int, linearScale: Double, rotationDegrees: Int): Bitmap?
}

@Singleton
class PerspectiveWarpEngine @Inject constructor() {

    /**
     * Performs full-resolution perspective rectification of [source] using [quad],
     * optionally composing [textUnskew] homography and applying clockwise [rotationDegrees].
     */
    fun warpDocument(
        source: Bitmap,
        quad: NormalizedQuad,
        rotationDegrees: Int = 0,
        intrinsics: CameraIntrinsics? = null,
        textUnskew: TextUnskewData? = null,
        maxOutputDim: Int = 0,
    ): Bitmap {
        val canonical = quad.canonicalOrdered().clamped()
        val (outW, outH) = computeOutputDimensions(
            quad = canonical,
            imageWidth = source.width,
            imageHeight = source.height,
            intrinsics = intrinsics,
            maxOutputDim = maxOutputDim,
        )

        val normRot = ((rotationDegrees % 360) + 360) % 360
        if (NativeCvBridge.ensureInitialized() && NativeCvBridge.isOpenCvAvailable) {
            // Quarter-turn rotation is folded into the OpenCV pass as an exact pixel transpose/flip,
            // instead of a second full-size Skia bitmap rotation.
            return warpWithOpenCv(source, canonical, outW, outH, textUnskew, normRot)
        }
        val warped = warpWithAndroidMatrix(source, canonical, outW, outH)

        if (normRot == 0) return warped

        val mat = Matrix().apply { postRotate(normRot.toFloat()) }
        val rotated = Bitmap.createBitmap(warped, 0, 0, warped.width, warped.height, mat, true)
        if (rotated !== warped) warped.recycle()
        return rotated
    }

    /**
     * Smoothly dewarps and crops [source] in a single resampling pass using [mesh]
     * (whose `(u, v)` coordinates are already in upright reading order), returning the
     * already-upright rectified bitmap directly.
     */
    fun warpDocumentWithMesh(
        source: Bitmap,
        mesh: DewarpMeshData,
        maxOutputDim: Int = 3508,
    ): Bitmap {
        if (!mesh.isValid()) {
            return warpDocument(
                source = source,
                quad = NormalizedQuad.FULL_FRAME,
                rotationDegrees = 0,
                maxOutputDim = maxOutputDim,
            )
        }

        val w = source.width.toDouble()
        val h = source.height.toDouble()
        fun curveArcLength(samples: Int = 24, eval: (Float) -> NormalizedPoint): Double {
            var total = 0.0
            var prev = eval(0f)
            for (i in 1..samples) {
                val cur = eval(i.toFloat() / samples)
                total += hypot((cur.x - prev.x) * w, (cur.y - prev.y) * h)
                prev = cur
            }
            return total
        }

        val topArc = curveArcLength { t -> mesh.evaluateCropped(t, 0f) }
        val botArc = curveArcLength { t -> mesh.evaluateCropped(t, 1f) }
        val midHArc = curveArcLength { t -> mesh.evaluateCropped(t, 0.5f) }
        val leftArc = curveArcLength { t -> mesh.evaluateCropped(0f, t) }
        val rightArc = curveArcLength { t -> mesh.evaluateCropped(1f, t) }
        val midVArc = curveArcLength { t -> mesh.evaluateCropped(0.5f, t) }

        val naturalW = max(midHArc, 0.5 * (topArc + botArc)).coerceAtLeast(64.0)
        val naturalH = max(midVArc, 0.5 * (leftArc + rightArc)).coerceAtLeast(64.0)

        var outW = max(32, naturalW.roundToInt())
        var outH = max(32, naturalH.roundToInt())
        if (maxOutputDim > 0 && max(outW, outH) > maxOutputDim) {
            val down = maxOutputDim.toDouble() / max(outW, outH)
            outW = max(32, (outW * down).roundToInt())
            outH = max(32, (outH * down).roundToInt())
        }

        val linearScale = max(outW, outH).toDouble() / max(naturalW, naturalH).coerceAtLeast(1.0)

        // Primary path: exact full-resolution native C++20 separable C1 Catmull-Rom (A = -0.5)
        // mesh warper. Evaluates exact source coordinates at EVERY output pixel (zero coarse
        // coordinate-map resize ripples!) and avoids 150+ MB OpenCV Mat/mapX/mapY allocations.
        if (NativeCvBridge.ensureInitialized() && NativeCvBridge.isNativeAvailable) {
            val safeSrc = if (source.config == Bitmap.Config.ARGB_8888) {
                source
            } else {
                source.copy(Bitmap.Config.ARGB_8888, false)
            }
            val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            try {
                val r = mesh.cropUv.clamped()
                val pts = FloatArray(mesh.points.size) { mesh.points[it] }
                val ok = NativeCvBridge.nativeWarpBitmapWithMesh(
                    srcBitmap = safeSrc,
                    dstBitmap = outBmp,
                    cols = mesh.cols,
                    rows = mesh.rows,
                    pointsInterleaved = pts,
                    u0 = r.u0,
                    v0 = r.v0,
                    u1 = r.u1,
                    v1 = r.v1,
                    topBendX = mesh.topBend.x,
                    topBendY = mesh.topBend.y,
                    bottomBendX = mesh.bottomBend.x,
                    bottomBendY = mesh.bottomBend.y,
                    leftBendX = mesh.leftBend.x,
                    leftBendY = mesh.leftBend.y,
                    rightBendX = mesh.rightBend.x,
                    rightBendY = mesh.rightBend.y,
                    linearScale = linearScale.toFloat(),
                )
                if (ok) {
                    return outBmp
                }
                outBmp.recycle()
            } finally {
                if (safeSrc !== source && !safeSrc.isRecycled) safeSrc.recycle()
            }
        }

        if (NativeCvBridge.ensureInitialized() && NativeCvBridge.isOpenCvAvailable) {
            val srcMat = Mat()
            val filteredMat = Mat()
            val dstMat = Mat()
            val coarseX = Mat()
            val coarseY = Mat()
            val mapX = Mat()
            val mapY = Mat()
            try {
                Utils.bitmapToMat(source, srcMat)
                val warpInput = prepareAntiAliasedSourceMat(srcMat, linearScale, filteredMat)

                // OpenCV fallback: NEVER use INTER_CUBIC (A = -0.75) on coordinate maps because
                // it violates linear ramp precision and injects periodic ripples across glyphs.
                // Use dense grid + exact linear-preserving INTER_LINEAR instead!
                val coarseW = min(257, max(65, outW))
                val coarseH = min(341, max(85, outH))
                coarseX.create(coarseH, coarseW, CvType.CV_32FC1)
                coarseY.create(coarseH, coarseW, CvType.CV_32FC1)

                val xs = FloatArray(coarseW * coarseH)
                val ys = FloatArray(coarseW * coarseH)
                val maxSrcX = (source.width - 1).coerceAtLeast(0).toFloat()
                val maxSrcY = (source.height - 1).coerceAtLeast(0).toFloat()
                val denomU = (1f - 1f / outW).coerceAtLeast(1e-4f)
                val denomV = (1f - 1f / outH).coerceAtLeast(1e-4f)
                val halfInvOutW = 0.5f / outW
                val halfInvOutH = 0.5f / outH
                for (r in 0 until coarseH) {
                    val tv = ((r + 0.5f) / coarseH - halfInvOutH) / denomV
                    for (c in 0 until coarseW) {
                        val tu = ((c + 0.5f) / coarseW - halfInvOutW) / denomU
                        val p = mesh.evaluateCropped(tu, tv)
                        val idx = r * coarseW + c
                        xs[idx] = p.x * maxSrcX
                        ys[idx] = p.y * maxSrcY
                    }
                }
                coarseX.put(0, 0, xs)
                coarseY.put(0, 0, ys)

                val outSize = Size(outW.toDouble(), outH.toDouble())
                Imgproc.resize(coarseX, mapX, outSize, 0.0, 0.0, Imgproc.INTER_LINEAR)
                Imgproc.resize(coarseY, mapY, outSize, 0.0, 0.0, Imgproc.INTER_LINEAR)

                val interp = if (linearScale < 0.70) Imgproc.INTER_LINEAR else Imgproc.INTER_CUBIC
                Imgproc.remap(
                    warpInput,
                    dstMat,
                    mapX,
                    mapY,
                    interp,
                    Core.BORDER_REPLICATE,
                    Scalar(255.0, 255.0, 255.0, 255.0),
                )

                val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                Utils.matToBitmap(dstMat, outBmp)
                return outBmp
            } finally {
                srcMat.release()
                filteredMat.release()
                dstMat.release()
                coarseX.release()
                coarseY.release()
                mapX.release()
                mapY.release()
            }
        }

        // Pure-Kotlin bilinear fallback when OpenCV isn't loaded (e.g., JVM unit tests)
        return warpMeshBilinearFallback(source, mesh, outW, outH)
    }

    /**
     * Warps [source] using [quad] with an outer context band (`padFraction` of inner width/height
     * on each side) for outside-crop-context finger detection.
     *
     * Pixels outside camera sensor bounds are filled with transparent black `(0, 0, 0, 0)` via
     * OpenCV `BORDER_CONSTANT` (intentionally bypassing [desktopQuadWarpHook] so Android and
     * Desktop share 100% bit-identical alpha validity semantics).
     */
    fun warpDocumentWithContext(
        source: Bitmap,
        quad: NormalizedQuad,
        rotationDegrees: Int = 0,
        padFraction: Float = 0.14f,
        maxInnerDim: Int = 1024,
        intrinsics: CameraIntrinsics? = null,
        textUnskew: TextUnskewData? = null,
    ): WarpedContextBitmap {
        val normRot = ((rotationDegrees % 360) + 360) % 360
        if (normRot != 0 && normRot != 90 && normRot != 180 && normRot != 270) {
            val bmp = warpDocument(
                source = source,
                quad = quad,
                rotationDegrees = rotationDegrees,
                intrinsics = intrinsics,
                textUnskew = textUnskew,
                maxOutputDim = maxInnerDim,
            )
            return WarpedContextBitmap(bmp, 0, 0, bmp.width, bmp.height)
        }

        val canonical = quad.canonicalOrdered().clamped()
        val (innerW0, innerH0) = computeOutputDimensions(
            quad = canonical,
            imageWidth = source.width,
            imageHeight = source.height,
            intrinsics = intrinsics,
            maxOutputDim = maxInnerDim,
        )
        val clampedPad = padFraction.coerceIn(0f, 0.35f)
        val padX = (innerW0 * clampedPad).roundToInt().coerceAtLeast(0)
        val padY = (innerH0 * clampedPad).roundToInt().coerceAtLeast(0)
        val totW = innerW0 + 2 * padX
        val totH = innerH0 + 2 * padY

        if (NativeCvBridge.ensureInitialized() && NativeCvBridge.isOpenCvAvailable) {
            val safeSrc = if (source.config == Bitmap.Config.ARGB_8888) {
                source
            } else {
                source.copy(Bitmap.Config.ARGB_8888, false)
            }
            val srcMat = Mat()
            val filteredMat = Mat()
            val dstMat = Mat()
            val rotatedMat = Mat()
            var baseH: Mat? = null
            var paddedH: Mat? = null
            try {
                val w = safeSrc.width.toDouble()
                val h = safeSrc.height.toDouble()
                val srcPts = MatOfPoint2f(
                    Point(canonical.topLeft.x * w, canonical.topLeft.y * h),
                    Point(canonical.topRight.x * w, canonical.topRight.y * h),
                    Point(canonical.bottomRight.x * w, canonical.bottomRight.y * h),
                    Point(canonical.bottomLeft.x * w, canonical.bottomLeft.y * h),
                )
                val dstPts = MatOfPoint2f(
                    Point(0.0, 0.0),
                    Point(innerW0.toDouble(), 0.0),
                    Point(innerW0.toDouble(), innerH0.toDouble()),
                    Point(0.0, innerH0.toDouble()),
                )
                val hCrop = Imgproc.getPerspectiveTransform(srcPts, dstPts)
                srcPts.release()
                dstPts.release()

                baseH = if (textUnskew != null && textUnskew.reliable && textUnskew.homography3x3.size == 9) {
                    val unskewPx = Mat(3, 3, CvType.CV_64F)
                    val hArr = textUnskew.homography3x3
                    val hScaled = doubleArrayOf(
                        hArr[0].toDouble(), hArr[1].toDouble() * (innerW0.toDouble() / innerH0), hArr[2].toDouble() * innerW0,
                        hArr[3].toDouble() * (innerH0.toDouble() / innerW0), hArr[4].toDouble(), hArr[5].toDouble() * innerH0,
                        hArr[6].toDouble() / innerW0, hArr[7].toDouble() / innerH0, hArr[8].toDouble(),
                    )
                    unskewPx.put(0, 0, *hScaled)
                    val composed = Mat()
                    Core.gemm(unskewPx, hCrop, 1.0, Mat(), 0.0, composed)
                    unskewPx.release()
                    hCrop.release()
                    composed
                } else {
                    hCrop
                }

                // Premultiply by translation (padX, padY) so inner quad maps to [padX..padX+innerW0, padY..padY+innerH0].
                val m = DoubleArray(9)
                baseH.get(0, 0, m)
                val shifted = doubleArrayOf(
                    m[0] + padX * m[6], m[1] + padX * m[7], m[2] + padX * m[8],
                    m[3] + padY * m[6], m[4] + padY * m[7], m[5] + padY * m[8],
                    m[6], m[7], m[8],
                )
                paddedH = Mat(3, 3, CvType.CV_64F)
                paddedH.put(0, 0, *shifted)

                val edgeTop = hypot((canonical.topRight.x - canonical.topLeft.x) * w, (canonical.topRight.y - canonical.topLeft.y) * h)
                val edgeBot = hypot((canonical.bottomRight.x - canonical.bottomLeft.x) * w, (canonical.bottomRight.y - canonical.bottomLeft.y) * h)
                val edgeLeft = hypot((canonical.bottomLeft.x - canonical.topLeft.x) * w, (canonical.bottomLeft.y - canonical.topLeft.y) * h)
                val edgeRight = hypot((canonical.bottomRight.x - canonical.topRight.x) * w, (canonical.bottomRight.y - canonical.topRight.y) * h)
                val srcQuadLongestPx = max(max(edgeTop, edgeBot), max(edgeLeft, edgeRight)).coerceAtLeast(1.0)
                val linearScale = max(innerW0, innerH0).toDouble() / srcQuadLongestPx

                Utils.bitmapToMat(safeSrc, srcMat)
                val warpInput = prepareAntiAliasedSourceMat(srcMat, linearScale, filteredMat)
                Imgproc.warpPerspective(
                    warpInput,
                    dstMat,
                    paddedH,
                    Size(totW.toDouble(), totH.toDouble()),
                    Imgproc.INTER_LINEAR,
                    Core.BORDER_CONSTANT,
                    Scalar(0.0, 0.0, 0.0, 0.0),
                )

                val rotateCode = when (normRot) {
                    90 -> Core.ROTATE_90_CLOCKWISE
                    180 -> Core.ROTATE_180
                    270 -> Core.ROTATE_90_COUNTERCLOCKWISE
                    else -> null
                }
                val resultMat = if (rotateCode != null) {
                    Core.rotate(dstMat, rotatedMat, rotateCode)
                    rotatedMat
                } else {
                    dstMat
                }

                val outBmp = Bitmap.createBitmap(resultMat.cols(), resultMat.rows(), Bitmap.Config.ARGB_8888)
                outBmp.setHasAlpha(true)
                Utils.matToBitmap(resultMat, outBmp)
                val (rx, ry, rw, rh) = rotateInnerRect(padX, padY, innerW0, innerH0, totW, totH, normRot)
                return WarpedContextBitmap(outBmp, rx, ry, rw, rh)
            } finally {
                baseH?.release()
                paddedH?.release()
                srcMat.release()
                filteredMat.release()
                dstMat.release()
                rotatedMat.release()
                if (safeSrc !== source && !safeSrc.isRecycled) safeSrc.recycle()
            }
        }

        // Pure-Android / JVM fallback (Canvas leaves out-of-frame pixels transparent alpha = 0).
        val unrotated = Bitmap.createBitmap(totW, totH, Bitmap.Config.ARGB_8888)
        unrotated.setHasAlpha(true)
        val sw = source.width.toFloat()
        val sh = source.height.toFloat()
        val src = floatArrayOf(
            canonical.topLeft.x * sw, canonical.topLeft.y * sh,
            canonical.topRight.x * sw, canonical.topRight.y * sh,
            canonical.bottomRight.x * sw, canonical.bottomRight.y * sh,
            canonical.bottomLeft.x * sw, canonical.bottomLeft.y * sh,
        )
        val dst = floatArrayOf(
            padX.toFloat(), padY.toFloat(),
            (padX + innerW0).toFloat(), padY.toFloat(),
            (padX + innerW0).toFloat(), (padY + innerH0).toFloat(),
            padX.toFloat(), (padY + innerH0).toFloat(),
        )
        val matrix = Matrix()
        matrix.setPolyToPoly(src, 0, dst, 0, 4)
        val canvas = Canvas(unrotated)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, matrix, paint)

        val finalBmp = if (normRot == 0) {
            unrotated
        } else {
            val rotMat = Matrix().apply { postRotate(normRot.toFloat()) }
            val rotated = Bitmap.createBitmap(unrotated, 0, 0, unrotated.width, unrotated.height, rotMat, true)
            if (rotated !== unrotated) unrotated.recycle()
            rotated
        }
        val (rx, ry, rw, rh) = rotateInnerRect(padX, padY, innerW0, innerH0, totW, totH, normRot)
        return WarpedContextBitmap(finalBmp, rx, ry, rw, rh)
    }

    /**
     * Warps [source] using curved [mesh] with an outer context band (`padFraction` of inner
     * width/height on each side) for outside-crop-context finger detection.
     *
     * Note: [DewarpMeshData] is already parameterized in upright reading order (pass
     * `rotationDegrees = 0` for normal pipeline calls); non-zero quarter-turn [rotationDegrees]
     * is also supported and rotates both the bitmap and inner crop coordinates consistently.
     * Uses OpenCV `remap` with unclamped C1 tangent extrapolation and `BORDER_CONSTANT(0, 0, 0, 0)`
     * so Android and Desktop produce identical alpha validity masks.
     */
    fun warpDocumentWithMeshContext(
        source: Bitmap,
        mesh: DewarpMeshData,
        rotationDegrees: Int = 0,
        padFraction: Float = 0.14f,
        maxInnerDim: Int = 1024,
    ): WarpedContextBitmap {
        if (!mesh.isValid()) {
            return warpDocumentWithContext(
                source = source,
                quad = NormalizedQuad.FULL_FRAME,
                rotationDegrees = rotationDegrees,
                padFraction = padFraction,
                maxInnerDim = maxInnerDim,
            )
        }

        val normRot = ((rotationDegrees % 360) + 360) % 360
        if (normRot != 0 && normRot != 90 && normRot != 180 && normRot != 270) {
            val bmp = warpDocumentWithMesh(source = source, mesh = mesh, maxOutputDim = maxInnerDim)
            val rotMat = Matrix().apply { postRotate(normRot.toFloat()) }
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, rotMat, true)
            if (rotated !== bmp) bmp.recycle()
            return WarpedContextBitmap(rotated, 0, 0, rotated.width, rotated.height)
        }

        val w = source.width.toDouble()
        val h = source.height.toDouble()
        fun curveArcLength(samples: Int = 24, eval: (Float) -> NormalizedPoint): Double {
            var total = 0.0
            var prev = eval(0f)
            for (i in 1..samples) {
                val cur = eval(i.toFloat() / samples)
                total += hypot((cur.x - prev.x) * w, (cur.y - prev.y) * h)
                prev = cur
            }
            return total
        }

        val topArc = curveArcLength { t -> mesh.evaluateCropped(t, 0f) }
        val botArc = curveArcLength { t -> mesh.evaluateCropped(t, 1f) }
        val midHArc = curveArcLength { t -> mesh.evaluateCropped(t, 0.5f) }
        val leftArc = curveArcLength { t -> mesh.evaluateCropped(0f, t) }
        val rightArc = curveArcLength { t -> mesh.evaluateCropped(1f, t) }
        val midVArc = curveArcLength { t -> mesh.evaluateCropped(0.5f, t) }

        val naturalW = max(midHArc, 0.5 * (topArc + botArc)).coerceAtLeast(64.0)
        val naturalH = max(midVArc, 0.5 * (leftArc + rightArc)).coerceAtLeast(64.0)

        var innerW0 = max(32, naturalW.roundToInt())
        var innerH0 = max(32, naturalH.roundToInt())
        if (maxInnerDim > 0 && max(innerW0, innerH0) > maxInnerDim) {
            val down = maxInnerDim.toDouble() / max(innerW0, innerH0)
            innerW0 = max(32, (innerW0 * down).roundToInt())
            innerH0 = max(32, (innerH0 * down).roundToInt())
        }

        val linearScale = max(innerW0, innerH0).toDouble() / max(naturalW, naturalH).coerceAtLeast(1.0)
        val clampedPad = padFraction.coerceIn(0f, 0.35f)
        val padX = (innerW0 * clampedPad).roundToInt().coerceAtLeast(0)
        val padY = (innerH0 * clampedPad).roundToInt().coerceAtLeast(0)
        val totW = innerW0 + 2 * padX
        val totH = innerH0 + 2 * padY

        if (NativeCvBridge.ensureInitialized() && NativeCvBridge.isOpenCvAvailable) {
            val safeSrc = if (source.config == Bitmap.Config.ARGB_8888) {
                source
            } else {
                source.copy(Bitmap.Config.ARGB_8888, false)
            }
            val srcMat = Mat()
            val filteredMat = Mat()
            val dstMat = Mat()
            val rotatedMat = Mat()
            val coarseX = Mat()
            val coarseY = Mat()
            val mapX = Mat()
            val mapY = Mat()
            try {
                Utils.bitmapToMat(safeSrc, srcMat)
                val warpInput = prepareAntiAliasedSourceMat(srcMat, linearScale, filteredMat)

                val coarseW = min(161, max(65, totW))
                val coarseH = min(215, max(85, totH))
                coarseX.create(coarseH, coarseW, CvType.CV_32FC1)
                coarseY.create(coarseH, coarseW, CvType.CV_32FC1)

                val xs = FloatArray(coarseW * coarseH)
                val ys = FloatArray(coarseW * coarseH)
                val maxSrcX = (safeSrc.width - 1).coerceAtLeast(0).toFloat()
                val maxSrcY = (safeSrc.height - 1).coerceAtLeast(0).toFloat()
                val scaleXToTot = totW.toFloat() / coarseW
                val scaleYToTot = totH.toFloat() / coarseH
                val invInnerW = 1f / innerW0.coerceAtLeast(1)
                val invInnerH = 1f / innerH0.coerceAtLeast(1)

                for (r in 0 until coarseH) {
                    val tv = ((r + 0.5f) * scaleYToTot - padY) * invInnerH
                    val rowOff = r * coarseW
                    for (c in 0 until coarseW) {
                        val tu = ((c + 0.5f) * scaleXToTot - padX) * invInnerW
                        val p = evaluateMeshUnclamped(mesh, tu, tv)
                        xs[rowOff + c] = p.x * maxSrcX
                        ys[rowOff + c] = p.y * maxSrcY
                    }
                }
                coarseX.put(0, 0, xs)
                coarseY.put(0, 0, ys)

                // Always resize coordinate maps with linear-preserving INTER_LINEAR (never INTER_CUBIC!).
                val outSize = Size(totW.toDouble(), totH.toDouble())
                Imgproc.resize(coarseX, mapX, outSize, 0.0, 0.0, Imgproc.INTER_LINEAR)
                Imgproc.resize(coarseY, mapY, outSize, 0.0, 0.0, Imgproc.INTER_LINEAR)

                Imgproc.remap(
                    warpInput,
                    dstMat,
                    mapX,
                    mapY,
                    Imgproc.INTER_LINEAR,
                    Core.BORDER_CONSTANT,
                    Scalar(0.0, 0.0, 0.0, 0.0),
                )

                val rotateCode = when (normRot) {
                    90 -> Core.ROTATE_90_CLOCKWISE
                    180 -> Core.ROTATE_180
                    270 -> Core.ROTATE_90_COUNTERCLOCKWISE
                    else -> null
                }
                val resultMat = if (rotateCode != null) {
                    Core.rotate(dstMat, rotatedMat, rotateCode)
                    rotatedMat
                } else {
                    dstMat
                }

                val outBmp = Bitmap.createBitmap(resultMat.cols(), resultMat.rows(), Bitmap.Config.ARGB_8888)
                outBmp.setHasAlpha(true)
                Utils.matToBitmap(resultMat, outBmp)
                val (rx, ry, rw, rh) = rotateInnerRect(padX, padY, innerW0, innerH0, totW, totH, normRot)
                return WarpedContextBitmap(outBmp, rx, ry, rw, rh)
            } finally {
                srcMat.release()
                filteredMat.release()
                dstMat.release()
                rotatedMat.release()
                coarseX.release()
                coarseY.release()
                mapX.release()
                mapY.release()
                if (safeSrc !== source && !safeSrc.isRecycled) safeSrc.recycle()
            }
        }

        // Pure-Kotlin bilinear fallback when OpenCV isn't loaded (e.g., JVM unit tests).
        val unrotated = warpMeshContextBilinearFallback(source, mesh, innerW0, innerH0, padX, padY)
        val finalBmp = if (normRot == 0) {
            unrotated
        } else {
            val rotMat = Matrix().apply { postRotate(normRot.toFloat()) }
            val rotated = Bitmap.createBitmap(unrotated, 0, 0, unrotated.width, unrotated.height, rotMat, true)
            if (rotated !== unrotated) unrotated.recycle()
            rotated
        }
        val (rx, ry, rw, rh) = rotateInnerRect(padX, padY, innerW0, innerH0, totW, totH, normRot)
        return WarpedContextBitmap(finalBmp, rx, ry, rw, rh)
    }

    private data class InnerRect(val x: Int, val y: Int, val w: Int, val h: Int)

    private fun rotateInnerRect(
        innerX: Int,
        innerY: Int,
        innerW: Int,
        innerH: Int,
        totW: Int,
        totH: Int,
        normRot: Int,
    ): InnerRect = when (normRot) {
        90 -> InnerRect(totH - innerY - innerH, innerX, innerH, innerW)
        180 -> InnerRect(totW - innerX - innerW, totH - innerY - innerH, innerW, innerH)
        270 -> InnerRect(innerY, totW - innerX - innerW, innerH, innerW)
        else -> InnerRect(innerX, innerY, innerW, innerH)
    }

    /**
     * Evaluates [mesh] at unclamped cropped coordinates `(tu, tv)` (allowing `tu, tv` outside `[0, 1]`
     * and returning unclamped source normalized coordinates so pixels past the camera sensor boundary
     * map outside `[0, 1]` and receive `BORDER_CONSTANT(0, 0, 0, 0)`).
     */
    private fun evaluateMeshUnclamped(
        mesh: DewarpMeshData,
        tu: Float,
        tv: Float,
    ): NormalizedPoint {
        val cols = mesh.cols
        val rows = mesh.rows
        val pts = mesh.points
        val r = mesh.cropUv.clamped()
        val uRaw = r.u0 + tu * (r.u1 - r.u0)
        val vRaw = r.v0 + tv * (r.v1 - r.v0)

        fun sampleKnotX(c: Int, row: Int): Float {
            val rr = row.coerceIn(0, rows - 1)
            return when {
                c < 0 -> 2f * pts[(rr * cols) * 2] - pts[(rr * cols + 1) * 2]
                c >= cols -> 2f * pts[(rr * cols + cols - 1) * 2] - pts[(rr * cols + cols - 2) * 2]
                else -> pts[(rr * cols + c) * 2]
            }
        }

        fun sampleKnotY(c: Int, row: Int): Float {
            val rr = row.coerceIn(0, rows - 1)
            return when {
                c < 0 -> 2f * pts[(rr * cols) * 2 + 1] - pts[(rr * cols + 1) * 2 + 1]
                c >= cols -> 2f * pts[(rr * cols + cols - 1) * 2 + 1] - pts[(rr * cols + cols - 2) * 2 + 1]
                else -> pts[(rr * cols + c) * 2 + 1]
            }
        }

        fun knotX(c: Int, row: Int): Float = when {
            row < 0 -> 2f * sampleKnotX(c, 0) - sampleKnotX(c, 1)
            row >= rows -> 2f * sampleKnotX(c, rows - 1) - sampleKnotX(c, rows - 2)
            else -> sampleKnotX(c, row)
        }

        fun knotY(c: Int, row: Int): Float = when {
            row < 0 -> 2f * sampleKnotY(c, 0) - sampleKnotY(c, 1)
            row >= rows -> 2f * sampleKnotY(c, rows - 1) - sampleKnotY(c, rows - 2)
            else -> sampleKnotY(c, row)
        }

        fun catmullRom(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
            val t2 = t * t
            val t3 = t2 * t
            return 0.5f * (
                (2f * p1) +
                    (-p0 + p2) * t +
                    (2f * p0 - 5f * p1 + 4f * p2 - p3) * t2 +
                    (-p0 + 3f * p1 - 3f * p2 + p3) * t3
                )
        }

        fun evalGridBicubic(uClamped: Float, vClamped: Float): NormalizedPoint {
            val fx = uClamped * (cols - 1)
            val fy = vClamped * (rows - 1)
            val x0 = floor(fx).toInt().coerceIn(0, cols - 2)
            val y0 = floor(fy).toInt().coerceIn(0, rows - 2)
            val tx = (fx - x0).coerceIn(0f, 1f)
            val ty = (fy - y0).coerceIn(0f, 1f)

            var rx0 = 0f; var rx1 = 0f; var rx2 = 0f; var rx3 = 0f
            var ry0 = 0f; var ry1 = 0f; var ry2 = 0f; var ry3 = 0f
            for (dr in -1..2) {
                val rr = y0 + dr
                val cx = catmullRom(knotX(x0 - 1, rr), knotX(x0, rr), knotX(x0 + 1, rr), knotX(x0 + 2, rr), tx)
                val cy = catmullRom(knotY(x0 - 1, rr), knotY(x0, rr), knotY(x0 + 1, rr), knotY(x0 + 2, rr), tx)
                when (dr) {
                    -1 -> { rx0 = cx; ry0 = cy }
                    0 -> { rx1 = cx; ry1 = cy }
                    1 -> { rx2 = cx; ry2 = cy }
                    else -> { rx3 = cx; ry3 = cy }
                }
            }
            return NormalizedPoint(
                x = catmullRom(rx0, rx1, rx2, rx3, ty),
                y = catmullRom(ry0, ry1, ry2, ry3, ty),
            )
        }

        val uc = uRaw.coerceIn(0f, 1f)
        val vc = vRaw.coerceIn(0f, 1f)
        val base = evalGridBicubic(uc, vc)
        var bx = base.x
        var by = base.y

        if (uRaw != uc) {
            val epsU = (1f / (cols - 1).coerceAtLeast(1)).coerceAtMost(0.15f)
            val uA = (uc - epsU).coerceAtLeast(0f)
            val uB = (uc + epsU).coerceAtMost(1f)
            val spanU = (uB - uA).coerceAtLeast(1e-4f)
            val pA = evalGridBicubic(uA, vc)
            val pB = evalGridBicubic(uB, vc)
            val du = uRaw - uc
            bx += ((pB.x - pA.x) / spanU) * du
            by += ((pB.y - pA.y) / spanU) * du
        }
        if (vRaw != vc) {
            val epsV = (1f / (rows - 1).coerceAtLeast(1)).coerceAtMost(0.15f)
            val vA = (vc - epsV).coerceAtLeast(0f)
            val vB = (vc + epsV).coerceAtMost(1f)
            val spanV = (vB - vA).coerceAtLeast(1e-4f)
            val pA = evalGridBicubic(uc, vA)
            val pB = evalGridBicubic(uc, vB)
            val dv = vRaw - vc
            bx += ((pB.x - pA.x) / spanV) * dv
            by += ((pB.y - pA.y) / spanV) * dv
        }

        val lu = ((uRaw - r.u0) / (r.u1 - r.u0).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        val lv = ((vRaw - r.v0) / (r.v1 - r.v0).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        val bumpU = 4f * lu * (1f - lu)
        val bumpV = 4f * lv * (1f - lv)
        val bendX = bumpU * ((1f - lv) * mesh.topBend.x + lv * mesh.bottomBend.x) +
            bumpV * ((1f - lu) * mesh.leftBend.x + lu * mesh.rightBend.x)
        val bendY = bumpU * ((1f - lv) * mesh.topBend.y + lv * mesh.bottomBend.y) +
            bumpV * ((1f - lu) * mesh.leftBend.y + lu * mesh.rightBend.y)

        return NormalizedPoint(bx + bendX, by + bendY)
    }

    private fun warpMeshContextBilinearFallback(
        source: Bitmap,
        mesh: DewarpMeshData,
        innerW: Int,
        innerH: Int,
        padX: Int,
        padY: Int,
    ): Bitmap {
        val totW = innerW + 2 * padX
        val totH = innerH + 2 * padY
        val sw = source.width
        val sh = source.height
        val srcPixels = IntArray(sw * sh)
        source.getPixels(srcPixels, 0, sw, 0, 0, sw, sh)
        val dstPixels = IntArray(totW * totH)
        val maxX = (sw - 1).coerceAtLeast(0).toFloat()
        val maxY = (sh - 1).coerceAtLeast(0).toFloat()
        val invInnerW = 1f / innerW.coerceAtLeast(1)
        val invInnerH = 1f / innerH.coerceAtLeast(1)

        for (y in 0 until totH) {
            val tv = (y + 0.5f - padY) * invInnerH
            val rowOff = y * totW
            for (x in 0 until totW) {
                val tu = (x + 0.5f - padX) * invInnerW
                val p = evaluateMeshUnclamped(mesh, tu, tv)
                val sx = p.x * maxX
                val sy = p.y * maxY
                if (sx < 0f || sy < 0f || sx > maxX || sy > maxY) continue
                val x0 = floor(sx).toInt().coerceIn(0, (sw - 2).coerceAtLeast(0))
                val y0 = floor(sy).toInt().coerceIn(0, (sh - 2).coerceAtLeast(0))
                val x1 = min(x0 + 1, sw - 1)
                val y1 = min(y0 + 1, sh - 1)
                val fx = sx - x0
                val fy = sy - y0

                val p00 = srcPixels[y0 * sw + x0]
                val p10 = srcPixels[y0 * sw + x1]
                val p01 = srcPixels[y1 * sw + x0]
                val p11 = srcPixels[y1 * sw + x1]

                val w00 = (1f - fx) * (1f - fy)
                val w10 = fx * (1f - fy)
                val w01 = (1f - fx) * fy
                val w11 = fx * fy

                val r = (((p00 ushr 16) and 0xFF) * w00 + ((p10 ushr 16) and 0xFF) * w10 +
                    ((p01 ushr 16) and 0xFF) * w01 + ((p11 ushr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val g = (((p00 ushr 8) and 0xFF) * w00 + ((p10 ushr 8) and 0xFF) * w10 +
                    ((p01 ushr 8) and 0xFF) * w01 + ((p11 ushr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val b = ((p00 and 0xFF) * w00 + (p10 and 0xFF) * w10 +
                    (p01 and 0xFF) * w01 + (p11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                dstPixels[rowOff + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val out = Bitmap.createBitmap(totW, totH, Bitmap.Config.ARGB_8888)
        out.setHasAlpha(true)
        out.setPixels(dstPixels, 0, totW, 0, 0, totW, totH)
        return out
    }

    private fun prepareAntiAliasedSourceMat(
        srcMat: Mat,
        linearScale: Double,
        filteredMat: Mat,
    ): Mat {
        if (linearScale >= 0.85) return srcMat
        val sigma = (0.48 / linearScale.coerceAtLeast(0.1)).coerceIn(0.4, 2.2)
        Imgproc.GaussianBlur(srcMat, filteredMat, Size(0.0, 0.0), sigma, sigma, Core.BORDER_REPLICATE)
        return filteredMat
    }

    private fun warpMeshBilinearFallback(
        source: Bitmap,
        mesh: DewarpMeshData,
        outW: Int,
        outH: Int,
    ): Bitmap {
        val sw = source.width
        val sh = source.height
        val srcPixels = IntArray(sw * sh)
        source.getPixels(srcPixels, 0, sw, 0, 0, sw, sh)
        val dstPixels = IntArray(outW * outH)
        val maxX = (sw - 1).coerceAtLeast(0).toFloat()
        val maxY = (sh - 1).coerceAtLeast(0).toFloat()

        for (y in 0 until outH) {
            val tv = if (outH <= 1) 0f else y.toFloat() / (outH - 1)
            for (x in 0 until outW) {
                val tu = if (outW <= 1) 0f else x.toFloat() / (outW - 1)
                val p = mesh.evaluateCropped(tu, tv)
                val sx = (p.x * maxX).coerceIn(0f, maxX)
                val sy = (p.y * maxY).coerceIn(0f, maxY)
                val x0 = floor(sx).toInt().coerceIn(0, (sw - 2).coerceAtLeast(0))
                val y0 = floor(sy).toInt().coerceIn(0, (sh - 2).coerceAtLeast(0))
                val x1 = min(x0 + 1, sw - 1)
                val y1 = min(y0 + 1, sh - 1)
                val fx = sx - x0
                val fy = sy - y0

                val p00 = srcPixels[y0 * sw + x0]
                val p10 = srcPixels[y0 * sw + x1]
                val p01 = srcPixels[y1 * sw + x0]
                val p11 = srcPixels[y1 * sw + x1]

                val w00 = (1f - fx) * (1f - fy)
                val w10 = fx * (1f - fy)
                val w01 = (1f - fx) * fy
                val w11 = fx * fy

                val r = (((p00 ushr 16) and 0xFF) * w00 + ((p10 ushr 16) and 0xFF) * w10 +
                    ((p01 ushr 16) and 0xFF) * w01 + ((p11 ushr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val g = (((p00 ushr 8) and 0xFF) * w00 + ((p10 ushr 8) and 0xFF) * w10 +
                    ((p01 ushr 8) and 0xFF) * w01 + ((p11 ushr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val b = ((p00 and 0xFF) * w00 + (p10 and 0xFF) * w10 +
                    (p01 and 0xFF) * w01 + (p11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                dstPixels[y * outW + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        out.setPixels(dstPixels, 0, outW, 0, 0, outW, outH)
        return out
    }

    private fun warpWithOpenCv(
        source: Bitmap,
        quad: NormalizedQuad,
        outW: Int,
        outH: Int,
        textUnskew: TextUnskewData?,
        rotationDegrees: Int = 0,
    ): Bitmap {
        val srcMat = Mat()
        val filteredMat = Mat()
        val dstMat = Mat()
        val rotatedMat = Mat()
        try {
            val w = source.width.toDouble()
            val h = source.height.toDouble()
            val srcPts = MatOfPoint2f(
                Point(quad.topLeft.x * w, quad.topLeft.y * h),
                Point(quad.topRight.x * w, quad.topRight.y * h),
                Point(quad.bottomRight.x * w, quad.bottomRight.y * h),
                Point(quad.bottomLeft.x * w, quad.bottomLeft.y * h),
            )
            val dstPts = MatOfPoint2f(
                Point(0.0, 0.0),
                Point(outW.toDouble(), 0.0),
                Point(outW.toDouble(), outH.toDouble()),
                Point(0.0, outH.toDouble()),
            )
            val hCrop = Imgproc.getPerspectiveTransform(srcPts, dstPts)
            srcPts.release()
            dstPts.release()

            val finalH = if (textUnskew != null && textUnskew.reliable && textUnskew.homography3x3.size == 9) {
                // Compose crop homography with text-unskew normalized homography if valid
                val unskewPx = Mat(3, 3, CvType.CV_64F)
                val hArr = textUnskew.homography3x3
                val hScaled = doubleArrayOf(
                    hArr[0].toDouble(), hArr[1].toDouble() * (outW.toDouble() / outH), hArr[2].toDouble() * outW,
                    hArr[3].toDouble() * (outH.toDouble() / outW), hArr[4].toDouble(), hArr[5].toDouble() * outH,
                    hArr[6].toDouble() / outW, hArr[7].toDouble() / outH, hArr[8].toDouble(),
                )
                unskewPx.put(0, 0, *hScaled)
                val composed = Mat()
                Core.gemm(unskewPx, hCrop, 1.0, Mat(), 0.0, composed)
                unskewPx.release()
                hCrop.release()
                composed
            } else {
                hCrop
            }

            val edgeTop = hypot((quad.topRight.x - quad.topLeft.x) * w, (quad.topRight.y - quad.topLeft.y) * h)
            val edgeBot = hypot((quad.bottomRight.x - quad.bottomLeft.x) * w, (quad.bottomRight.y - quad.bottomLeft.y) * h)
            val edgeLeft = hypot((quad.bottomLeft.x - quad.topLeft.x) * w, (quad.bottomLeft.y - quad.topLeft.y) * h)
            val edgeRight = hypot((quad.bottomRight.x - quad.topRight.x) * w, (quad.bottomRight.y - quad.topRight.y) * h)
            val srcQuadLongestPx = max(max(edgeTop, edgeBot), max(edgeLeft, edgeRight)).coerceAtLeast(1.0)
            val linearScale = max(outW, outH).toDouble() / srcQuadLongestPx

            desktopQuadWarpHook?.let { hook ->
                val m = DoubleArray(9)
                finalH.get(0, 0, m)
                val out = hook.warp(source, m, outW, outH, linearScale, rotationDegrees)
                if (out != null) {
                    finalH.release()
                    return out
                }
            }
            Utils.bitmapToMat(source, srcMat)
            val warpInput = prepareAntiAliasedSourceMat(srcMat, linearScale, filteredMat)
            val interp = if (linearScale < 0.70) Imgproc.INTER_LINEAR else Imgproc.INTER_CUBIC

            Imgproc.warpPerspective(
                warpInput,
                dstMat,
                finalH,
                Size(outW.toDouble(), outH.toDouble()),
                interp,
                Core.BORDER_REPLICATE,
                Scalar(255.0, 255.0, 255.0, 255.0),
            )
            finalH.release()

            val rotateCode = when (rotationDegrees) {
                90 -> Core.ROTATE_90_CLOCKWISE
                180 -> Core.ROTATE_180
                270 -> Core.ROTATE_90_COUNTERCLOCKWISE
                else -> null
            }
            val resultMat = if (rotateCode != null) {
                Core.rotate(dstMat, rotatedMat, rotateCode)
                rotatedMat
            } else {
                dstMat
            }
            val outBmp = Bitmap.createBitmap(resultMat.cols(), resultMat.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(resultMat, outBmp)
            if (rotateCode == null && rotationDegrees != 0) {
                // Non-quarter-turn angles keep the original filtered Skia rotation.
                val mat = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
                val rotated = Bitmap.createBitmap(outBmp, 0, 0, outBmp.width, outBmp.height, mat, true)
                if (rotated !== outBmp) outBmp.recycle()
                return rotated
            }
            return outBmp
        } finally {
            srcMat.release()
            filteredMat.release()
            dstMat.release()
            rotatedMat.release()
        }
    }

    private fun warpWithAndroidMatrix(
        source: Bitmap,
        quad: NormalizedQuad,
        outW: Int,
        outH: Int,
    ): Bitmap {
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val w = source.width.toFloat()
        val h = source.height.toFloat()
        val src = floatArrayOf(
            quad.topLeft.x * w, quad.topLeft.y * h,
            quad.topRight.x * w, quad.topRight.y * h,
            quad.bottomRight.x * w, quad.bottomRight.y * h,
            quad.bottomLeft.x * w, quad.bottomLeft.y * h,
        )
        val dst = floatArrayOf(
            0f, 0f,
            outW.toFloat(), 0f,
            outW.toFloat(), outH.toFloat(),
            0f, outH.toFloat(),
        )
        val matrix = Matrix()
        matrix.setPolyToPoly(src, 0, dst, 0, 4)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(source, matrix, paint)
        return out
    }

    companion object {
        /** Desktop (PC Link) only: GPU replacement for the OpenCV quad pass; always null on Android. */
        @JvmStatic
        @Volatile
        var desktopQuadWarpHook: DesktopQuadWarpHook? = null
        private data class Vec3(val x: Double, val y: Double, val z: Double) {
            fun dot(o: Vec3): Double = x * o.x + y * o.y + z * o.z
            fun cross(o: Vec3): Vec3 = Vec3(
                y * o.z - z * o.y,
                z * o.x - x * o.z,
                x * o.y - y * o.x,
            )
            fun norm(): Double = sqrt(dot(this))
            fun normalized(): Vec3 {
                val n = norm()
                return if (n < 1e-12) Vec3(0.0, 0.0, 1.0) else Vec3(x / n, y / n, z / n)
            }
            operator fun minus(o: Vec3): Vec3 = Vec3(x - o.x, y - o.y, z - o.z)
            operator fun times(s: Double): Vec3 = Vec3(x * s, y * s, z * s)
        }

        /**
         * Derives camera focal length in pixels from Camera2 intrinsics, or returns standard
         * smartphone fallback `1.15 * max(W, H)` when unavailable.
         */
        fun computeFocalLengthPx(
            imageWidth: Int,
            imageHeight: Int,
            intrinsics: CameraIntrinsics?,
        ): Float {
            if (intrinsics != null && intrinsics.focalLengthMm > 0.5f && intrinsics.sensorWidthMm > 0.5f) {
                val longPx = max(imageWidth, imageHeight).toFloat()
                val longSensor = max(intrinsics.sensorWidthMm, intrinsics.sensorHeightMm)
                if (longSensor > 0.5f) {
                    return (intrinsics.focalLengthMm / longSensor) * longPx
                }
            }
            return 1.15f * max(imageWidth, imageHeight)
        }

        /**
         * Clean-room Zhang & He (2006) projective aspect-ratio calculation (`width / height`)
         * for a planar quadrilateral viewed under perspective projection.
         * Degenerates seamlessly to exact Euclidean aspect ratio for fronto-parallel views.
         */
        fun computeZhangHeAspectRatio(
            quad: NormalizedQuad,
            imageWidth: Int,
            imageHeight: Int,
            focalLengthPx: Float? = null,
        ): Float {
            val w = imageWidth.toDouble()
            val h = imageHeight.toDouble()
            val cx = w * 0.5
            val cy = h * 0.5

            // m1=TL, m2=TR, m3=BL, m4=BR in centered homogeneous coordinates (x - cx, y - cy, 1)
            val m1 = Vec3(quad.topLeft.x * w - cx, quad.topLeft.y * h - cy, 1.0)
            val m2 = Vec3(quad.topRight.x * w - cx, quad.topRight.y * h - cy, 1.0)
            val m3 = Vec3(quad.bottomLeft.x * w - cx, quad.bottomLeft.y * h - cy, 1.0)
            val m4 = Vec3(quad.bottomRight.x * w - cx, quad.bottomRight.y * h - cy, 1.0)

            val m1x4 = m1.cross(m4)
            val m2x4 = m2.cross(m4)
            val m3x4 = m3.cross(m4)

            val denom2 = m2x4.dot(m3)
            val denom3 = m3x4.dot(m2)
            if (abs(denom2) < 1e-9 || abs(denom3) < 1e-9) {
                return computeEuclideanAspectRatio(quad, imageWidth, imageHeight)
            }

            val k2 = m1x4.dot(m3) / denom2
            val k3 = m1x4.dot(m2) / denom3
            if (!k2.isFinite() || !k3.isFinite() || k2 <= 1e-4 || k3 <= 1e-4) {
                return computeEuclideanAspectRatio(quad, imageWidth, imageHeight)
            }

            // 3D edge vectors u = K^-1 (k2*m2 - m1), v = K^-1 (k3*m3 - m1)
            val n2x = k2 * m2.x - m1.x
            val n2y = k2 * m2.y - m1.y
            val n2z = k2 - 1.0

            val n3x = k3 * m3.x - m1.x
            val n3y = k3 * m3.y - m1.y
            val n3z = k3 - 1.0

            val defaultF = 1.15 * max(w, h)
            val f2: Double = if (focalLengthPx != null && focalLengthPx > 20f) {
                focalLengthPx.toDouble() * focalLengthPx.toDouble()
            } else {
                val zz = n2z * n3z
                val estF2 = if (abs(zz) > 1e-5) -(n2x * n3x + n2y * n3y) / zz else -1.0
                val minF2 = (0.45 * max(w, h)) * (0.45 * max(w, h))
                val maxF2 = (3.5 * max(w, h)) * (3.5 * max(w, h))
                if (estF2.isFinite() && estF2 in minF2..maxF2) estF2 else (defaultF * defaultF)
            }

            val uNormSq = n2x * n2x + n2y * n2y + n2z * n2z * f2
            val vNormSq = n3x * n3x + n3y * n3y + n3z * n3z * f2
            if (uNormSq <= 1e-9 || vNormSq <= 1e-9) {
                return computeEuclideanAspectRatio(quad, imageWidth, imageHeight)
            }
            return sqrt(uNormSq / vNormSq).toFloat().coerceIn(0.2f, 5.0f)
        }

        /**
         * Clean-room Criminisi, Reid & Zisserman (1999) planar metric aspect ratio (`width / height`)
         * via vanishing line back-projection onto the 3D plane using camera intrinsics `K`.
         */
        fun computeCriminisiAspectRatio(
            quad: NormalizedQuad,
            imageWidth: Int,
            imageHeight: Int,
            focalLengthPx: Float? = null,
        ): Float {
            val w = imageWidth.toDouble()
            val h = imageHeight.toDouble()
            val cx = w * 0.5
            val cy = h * 0.5
            val f = if (focalLengthPx != null && focalLengthPx > 20f) {
                focalLengthPx.toDouble()
            } else {
                1.15 * max(w, h)
            }

            // Back-projected normalized camera rays r_i = K^-1 * p_i
            val rTL = Vec3((quad.topLeft.x * w - cx) / f, (quad.topLeft.y * h - cy) / f, 1.0)
            val rTR = Vec3((quad.topRight.x * w - cx) / f, (quad.topRight.y * h - cy) / f, 1.0)
            val rBR = Vec3((quad.bottomRight.x * w - cx) / f, (quad.bottomRight.y * h - cy) / f, 1.0)
            val rBL = Vec3((quad.bottomLeft.x * w - cx) / f, (quad.bottomLeft.y * h - cy) / f, 1.0)

            // Vanishing directions in normalized camera coordinates (K^-1 * v_h and K^-1 * v_v)
            val lTop = rTL.cross(rTR)
            val lBot = rBL.cross(rBR)
            val lLeft = rTL.cross(rBL)
            val lRight = rTR.cross(rBR)

            val vh = lTop.cross(lBot)
            val vv = lLeft.cross(lRight)

            val nRaw = vh.cross(vv)
            if (nRaw.norm() < 1e-12) {
                return computeEuclideanAspectRatio(quad, imageWidth, imageHeight)
            }
            var planeNormal = nRaw.normalized()
            // Orient normal so plane lies in front of camera (n · r_center > 0)
            val rCenter = Vec3(
                (rTL.x + rTR.x + rBR.x + rBL.x) * 0.25,
                (rTL.y + rTR.y + rBR.y + rBL.y) * 0.25,
                1.0,
            )
            if (planeNormal.dot(rCenter) < 0.0) {
                planeNormal = planeNormal * -1.0
            }

            // Intersect all 4 camera rays with 3D plane (planeNormal · X = 1)
            val dTL = planeNormal.dot(rTL)
            val dTR = planeNormal.dot(rTR)
            val dBR = planeNormal.dot(rBR)
            val dBL = planeNormal.dot(rBL)
            if (dTL <= 1e-4 || dTR <= 1e-4 || dBR <= 1e-4 || dBL <= 1e-4) {
                return computeEuclideanAspectRatio(quad, imageWidth, imageHeight)
            }

            val pTL = rTL * (1.0 / dTL)
            val pTR = rTR * (1.0 / dTR)
            val pBR = rBR * (1.0 / dBR)
            val pBL = rBL * (1.0 / dBL)

            val width3D = 0.5 * ((pTR - pTL).norm() + (pBR - pBL).norm())
            val height3D = 0.5 * ((pBL - pTL).norm() + (pBR - pTR).norm())
            if (width3D <= 1e-9 || height3D <= 1e-9) {
                return computeEuclideanAspectRatio(quad, imageWidth, imageHeight)
            }
            return (width3D / height3D).toFloat().coerceIn(0.2f, 5.0f)
        }

        fun computeEuclideanAspectRatio(
            quad: NormalizedQuad,
            imageWidth: Int,
            imageHeight: Int,
        ): Float {
            val w = imageWidth.toFloat()
            val h = imageHeight.toFloat()
            val top = hypot((quad.topRight.x - quad.topLeft.x) * w, (quad.topRight.y - quad.topLeft.y) * h)
            val bot = hypot((quad.bottomRight.x - quad.bottomLeft.x) * w, (quad.bottomRight.y - quad.bottomLeft.y) * h)
            val left = hypot((quad.bottomLeft.x - quad.topLeft.x) * w, (quad.bottomLeft.y - quad.topLeft.y) * h)
            val right = hypot((quad.bottomRight.x - quad.topRight.x) * w, (quad.bottomRight.y - quad.topRight.y) * h)
            val avgW = 0.5f * (top + bot)
            val avgH = 0.5f * (left + right)
            return if (avgH < 1e-3f) 1f else (avgW / avgH).coerceIn(0.2f, 5.0f)
        }

        /**
         * Computes optimal rectified pixel dimensions `(width, height)` preserving native document
         * sharpness while respecting true projective aspect ratio (Zhang & He + Criminisi consensus).
         */
        fun computeOutputDimensions(
            quad: NormalizedQuad,
            imageWidth: Int,
            imageHeight: Int,
            intrinsics: CameraIntrinsics? = null,
            maxOutputDim: Int = 0,
        ): Pair<Int, Int> {
            val fPx = computeFocalLengthPx(imageWidth, imageHeight, intrinsics)
            val rZh = computeZhangHeAspectRatio(quad, imageWidth, imageHeight, fPx)
            val rCr = computeCriminisiAspectRatio(quad, imageWidth, imageHeight, fPx)
            // Consensus aspect ratio (geometric mean is invariant to inversion)
            val aspect = sqrt((rZh * rCr).toDouble()).toFloat().coerceIn(0.25f, 4.0f)

            val w = imageWidth.toFloat()
            val h = imageHeight.toFloat()
            val maxW = max(
                hypot((quad.topRight.x - quad.topLeft.x) * w, (quad.topRight.y - quad.topLeft.y) * h),
                hypot((quad.bottomRight.x - quad.bottomLeft.x) * w, (quad.bottomRight.y - quad.bottomLeft.y) * h),
            )
            val maxH = max(
                hypot((quad.bottomLeft.x - quad.topLeft.x) * w, (quad.bottomLeft.y - quad.topLeft.y) * h),
                hypot((quad.bottomRight.x - quad.topRight.x) * w, (quad.bottomRight.y - quad.topRight.y) * h),
            )

            var targetW: Int
            var targetH: Int
            if (aspect >= 1f) {
                targetW = max(64, maxW.roundToInt())
                targetH = max(64, (targetW / aspect).roundToInt())
            } else {
                targetH = max(64, maxH.roundToInt())
                targetW = max(64, (targetH * aspect).roundToInt())
            }

            if (maxOutputDim > 0 && max(targetW, targetH) > maxOutputDim) {
                val s = maxOutputDim.toFloat() / max(targetW, targetH)
                targetW = max(32, (targetW * s).roundToInt())
                targetH = max(32, (targetH * s).roundToInt())
            }
            return targetW to targetH
        }

        /**
         * Solves exact 3x3 planar homography mapping [srcQuad] -> [dstQuad] (9 floats row-major, H[8] = 1).
         */
        fun computeHomography(
            srcQuad: NormalizedQuad,
            dstQuad: NormalizedQuad,
        ): FloatArray {
            val s = srcQuad.asList()
            val d = dstQuad.asList()
            val a = Array(8) { DoubleArray(8) }
            val b = DoubleArray(8)

            for (i in 0 until 4) {
                val sx = s[i].x.toDouble()
                val sy = s[i].y.toDouble()
                val dx = d[i].x.toDouble()
                val dy = d[i].y.toDouble()

                val r0 = i * 2
                a[r0][0] = sx; a[r0][1] = sy; a[r0][2] = 1.0
                a[r0][3] = 0.0; a[r0][4] = 0.0; a[r0][5] = 0.0
                a[r0][6] = -dx * sx; a[r0][7] = -dx * sy
                b[r0] = dx

                val r1 = r0 + 1
                a[r1][0] = 0.0; a[r1][1] = 0.0; a[r1][2] = 0.0
                a[r1][3] = sx; a[r1][4] = sy; a[r1][5] = 1.0
                a[r1][6] = -dy * sx; a[r1][7] = -dy * sy
                b[r1] = dy
            }

            val sol = solve8x8(a, b) ?: return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            return floatArrayOf(
                sol[0].toFloat(), sol[1].toFloat(), sol[2].toFloat(),
                sol[3].toFloat(), sol[4].toFloat(), sol[5].toFloat(),
                sol[6].toFloat(), sol[7].toFloat(), 1f,
            )
        }

        fun projectPoint(h: FloatArray, p: NormalizedPoint): NormalizedPoint {
            val denom = h[6] * p.x + h[7] * p.y + h[8]
            if (abs(denom) < 1e-8f) return p
            val x = (h[0] * p.x + h[1] * p.y + h[2]) / denom
            val y = (h[3] * p.x + h[4] * p.y + h[5]) / denom
            return NormalizedPoint(x, y)
        }

        /**
         * Reprojects an ALPHA_8 finger mask from an old crop/rotation coordinate space
         * into a new crop/rotation coordinate space via exact projective homography through
         * raw source coordinates. Returns `(reprojectedMask, nonZeroPixelCount)`.
         */
        fun reprojectAlphaMask(
            oldMask: Bitmap,
            oldQuad: NormalizedQuad,
            oldRotationDegrees: Int,
            newQuad: NormalizedQuad,
            newRotationDegrees: Int,
            targetWidth: Int = oldMask.width,
            targetHeight: Int = oldMask.height,
        ): Pair<Bitmap, Int> {
            val outW = targetWidth.coerceAtLeast(32)
            val outH = targetHeight.coerceAtLeast(32)
            val oldRot = ((oldRotationDegrees % 360) + 360) % 360
            val newRot = ((newRotationDegrees % 360) + 360) % 360

            fun unrotate(p: NormalizedPoint, rotCw: Int): NormalizedPoint = when (rotCw) {
                90 -> NormalizedPoint(p.y, 1f - p.x)
                180 -> NormalizedPoint(1f - p.x, 1f - p.y)
                270 -> NormalizedPoint(1f - p.y, p.x)
                else -> p
            }

            fun rotate(p: NormalizedPoint, rotCw: Int): NormalizedPoint = when (rotCw) {
                90 -> NormalizedPoint(1f - p.y, p.x)
                180 -> NormalizedPoint(1f - p.x, 1f - p.y)
                270 -> NormalizedPoint(p.y, 1f - p.x)
                else -> p
            }

            // Exact per-pixel INVERSE mapping (new mask pixel -> raw source -> old mask pixel).
            // Wave 10: the old forward approach pushed only the 4 old-mask corners through the
            // composite homography and handed them to setPolyToPoly. After an extreme re-crop the old
            // page corners can land beyond the new crop's vanishing line (w <= 0), which flips the
            // quad and smeared/overlaid the mask across the page. Inverse sampling with a w > 0 test
            // is exact for every crop and simply drops pixels that have no preimage.
            val hNewUnitToRaw = computeHomography(NormalizedQuad.FULL_FRAME, newQuad.canonicalOrdered())
            val oldCanon = oldQuad.canonicalOrdered()
            val hRawToOldUnit = computeHomography(oldCanon, NormalizedQuad.FULL_FRAME)
            // h[8] is fixed to 1, so the sign of w on the old page's side of its horizon is taken
            // from the old quad's centroid rather than assumed positive.
            val oc = oldCanon.asList()
            val ocx = oc.sumOf { it.x.toDouble() }.toFloat() / 4f
            val ocy = oc.sumOf { it.y.toDouble() }.toFloat() / 4f
            val oldWSign = if (hRawToOldUnit[6] * ocx + hRawToOldUnit[7] * ocy + hRawToOldUnit[8] >= 0f) 1f else -1f

            val mw = oldMask.width
            val mh = oldMask.height
            val oldBytes = ByteArray(mw * mh)
            if (oldMask.config == Bitmap.Config.ALPHA_8) {
                oldMask.copyPixelsToBuffer(java.nio.ByteBuffer.wrap(oldBytes))
            } else {
                val px = IntArray(mw * mh)
                oldMask.getPixels(px, 0, mw, 0, 0, mw, mh)
                for (i in px.indices) oldBytes[i] = ((px[i] ushr 24) and 0xFF).toByte()
            }
            val (outBytes, surviving) = reprojectAlphaBytes(
                oldBytes, mw, mh, hNewUnitToRaw, hRawToOldUnit, oldWSign, oldRot, newRot, outW, outH,
            )
            val outAlpha = Bitmap.createBitmap(outW, outH, Bitmap.Config.ALPHA_8)
            outAlpha.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(outBytes))
            return outAlpha to surviving
        }

        /** Pure-JVM core of [reprojectAlphaMask] (unit-testable without android.graphics). */
        fun reprojectAlphaBytes(
            oldBytes: ByteArray,
            mw: Int,
            mh: Int,
            oldQuad: NormalizedQuad,
            oldRotationDegrees: Int,
            newQuad: NormalizedQuad,
            newRotationDegrees: Int,
            outW: Int,
            outH: Int,
        ): Pair<ByteArray, Int> {
            val oldCanon = oldQuad.canonicalOrdered()
            val hRawToOldUnit = computeHomography(oldCanon, NormalizedQuad.FULL_FRAME)
            val oc = oldCanon.asList()
            val ocx = oc.sumOf { it.x.toDouble() }.toFloat() / 4f
            val ocy = oc.sumOf { it.y.toDouble() }.toFloat() / 4f
            val oldWSign = if (hRawToOldUnit[6] * ocx + hRawToOldUnit[7] * ocy + hRawToOldUnit[8] >= 0f) 1f else -1f
            return reprojectAlphaBytes(
                oldBytes, mw, mh,
                computeHomography(NormalizedQuad.FULL_FRAME, newQuad.canonicalOrdered()),
                hRawToOldUnit, oldWSign,
                ((oldRotationDegrees % 360) + 360) % 360,
                ((newRotationDegrees % 360) + 360) % 360,
                outW, outH,
            )
        }

        private fun reprojectAlphaBytes(
            oldBytes: ByteArray,
            mw: Int,
            mh: Int,
            hNewUnitToRaw: FloatArray,
            hRawToOldUnit: FloatArray,
            oldWSign: Float,
            oldRot: Int,
            newRot: Int,
            outW: Int,
            outH: Int,
        ): Pair<ByteArray, Int> {
            fun unrotate(p: NormalizedPoint, rotCw: Int): NormalizedPoint = when (rotCw) {
                90 -> NormalizedPoint(p.y, 1f - p.x)
                180 -> NormalizedPoint(1f - p.x, 1f - p.y)
                270 -> NormalizedPoint(1f - p.y, p.x)
                else -> p
            }

            fun rotate(p: NormalizedPoint, rotCw: Int): NormalizedPoint = when (rotCw) {
                90 -> NormalizedPoint(1f - p.y, p.x)
                180 -> NormalizedPoint(1f - p.x, 1f - p.y)
                270 -> NormalizedPoint(p.y, 1f - p.x)
                else -> p
            }

            val outBytes = ByteArray(outW * outH)
            var surviving = 0
            for (y in 0 until outH) {
                val ny = (y + 0.5f) / outH
                for (x in 0 until outW) {
                    val nx = (x + 0.5f) / outW
                    val pNew = unrotate(NormalizedPoint(nx, ny), newRot)
                    val h1 = hNewUnitToRaw
                    val w1 = h1[6] * pNew.x + h1[7] * pNew.y + h1[8]
                    if (w1 <= 1e-9f) continue
                    val rx = (h1[0] * pNew.x + h1[1] * pNew.y + h1[2]) / w1
                    val ry = (h1[3] * pNew.x + h1[4] * pNew.y + h1[5]) / w1
                    val h2 = hRawToOldUnit
                    val w2 = h2[6] * rx + h2[7] * ry + h2[8]
                    if (w2 * oldWSign <= 1e-9f) continue
                    val ou = (h2[0] * rx + h2[1] * ry + h2[2]) / w2
                    val ov = (h2[3] * rx + h2[4] * ry + h2[5]) / w2
                    if (ou < 0f || ov < 0f || ou >= 1f || ov >= 1f) continue
                    val pOld = rotate(NormalizedPoint(ou, ov), oldRot)
                    val sx = (pOld.x * mw).toInt().coerceIn(0, mw - 1)
                    val sy = (pOld.y * mh).toInt().coerceIn(0, mh - 1)
                    if ((oldBytes[sy * mw + sx].toInt() and 0xFF) >= 128) {
                        outBytes[y * outW + x] = 0xFF.toByte()
                        surviving++
                    }
                }
            }
            return outBytes to surviving
        }

        /**
         * Computes exact perspective-projected alignment grid lines inside [quad].
         * Maps uniform grid coordinates on the canonical unit square through the quad's exact
         * projective homography so all internal vertical & horizontal grid lines converge cleanly
         * to the page's true vanishing points!
         */
        fun computeProjectedGridLines(
            quad: NormalizedQuad,
            cols: Int = 3,
            rows: Int = 3,
        ): ProjectedGrid {
            val h = computeHomography(NormalizedQuad.FULL_FRAME, quad)
            val verticals = mutableListOf<GridLineSegment>()
            val horizontals = mutableListOf<GridLineSegment>()

            for (c in 1 until cols.coerceAtLeast(2)) {
                val u = c.toFloat() / cols
                verticals.add(
                    GridLineSegment(
                        start = projectPoint(h, NormalizedPoint(u, 0f)),
                        end = projectPoint(h, NormalizedPoint(u, 1f)),
                    )
                )
            }
            for (r in 1 until rows.coerceAtLeast(2)) {
                val v = r.toFloat() / rows
                horizontals.add(
                    GridLineSegment(
                        start = projectPoint(h, NormalizedPoint(0f, v)),
                        end = projectPoint(h, NormalizedPoint(1f, v)),
                    )
                )
            }
            return ProjectedGrid(verticalLines = verticals, horizontalLines = horizontals)
        }

        private fun solve8x8(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
            val n = 8
            for (col in 0 until n) {
                var pivot = col
                var maxAbs = abs(a[col][col])
                for (row in col + 1 until n) {
                    val v = abs(a[row][col])
                    if (v > maxAbs) {
                        maxAbs = v
                        pivot = row
                    }
                }
                if (maxAbs < 1e-12) return null
                if (pivot != col) {
                    val tmpRow = a[col]; a[col] = a[pivot]; a[pivot] = tmpRow
                    val tmpB = b[col]; b[col] = b[pivot]; b[pivot] = tmpB
                }
                val diag = a[col][col]
                for (row in col + 1 until n) {
                    val factor = a[row][col] / diag
                    a[row][col] = 0.0
                    for (k in col + 1 until n) {
                        a[row][k] -= factor * a[col][k]
                    }
                    b[row] -= factor * b[col]
                }
            }
            val x = DoubleArray(n)
            for (row in n - 1 downTo 0) {
                var sum = b[row]
                for (k in row + 1 until n) sum -= a[row][k] * x[k]
                x[row] = sum / a[row][row]
            }
            return x
        }
    }
}
