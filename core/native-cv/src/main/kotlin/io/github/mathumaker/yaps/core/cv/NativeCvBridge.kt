/*
 * YAPS — Native CV & OpenCV Bridge (Apache-2.0)
 */
package io.github.mathumaker.yaps.core.cv

import android.graphics.Bitmap
import org.opencv.android.OpenCVLoader
import java.util.concurrent.atomic.AtomicBoolean

object NativeCvBridge {
    private val initialized = AtomicBoolean(false)

    @Volatile
    var isNativeAvailable: Boolean = false
        private set

    @Volatile
    var isOpenCvAvailable: Boolean = false
        private set

    fun ensureInitialized(): Boolean {
        if (initialized.compareAndSet(false, true)) {
            isNativeAvailable = try {
                System.loadLibrary("yaps_native")
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            } catch (_: SecurityException) {
                false
            }

            isOpenCvAvailable = try {
                OpenCVLoader.initLocal()
            } catch (_: Throwable) {
                false
            }
        }
        return isNativeAvailable
    }

    /**
     * Extracts EDLines-inspired structural line segments in normalized [0, 1] space.
     * Returned array packs 7 floats per segment: [x1, y1, x2, y2, nx, ny, strength].
     */
    external fun nativeExtractSnapLines(
        bitmap: Bitmap,
        workMaxDim: Int,
        minLengthRatio: Float,
    ): FloatArray

    /**
     * Extracts downscaled continuous smoothed Scharr oriented gradient energy field.
     * Writes [width, height] into [outDims] and returns interleaved [gx, gy] floats in [-1, 1].
     */
    external fun nativeExtractGradientField(
        bitmap: Bitmap,
        fieldMaxDim: Int,
        outDims: IntArray,
    ): FloatArray

    /**
     * High-res normal-strip Sobel edge refinement with opposite-polarity peak-pair filter
     * (rejects thin printed form/table rules while snapping cleanly onto paper borders).
     */
    external fun nativeRefineEdgeSnap(
        bitmap: Bitmap,
        quadNorm: FloatArray,
        searchBandRatio: Float,
        samplesPerEdge: Int,
    ): FloatArray

    /**
     * Non-OCR text-line deskew & projective rectification with fail-closed 6-Gate Uncertainty Guard.
     * Returns 22 floats: [mode, reliable, confidence, angleDeg, h0..h8, qx0..qy3, abstainCode].
     */
    external fun nativeAnalyzeTextUnskew(
        bitmap: Bitmap,
        focalLengthPx: Float,
    ): FloatArray

    /**
     * Classical curved-baseline polynomial spline mesh estimator for open/curled book pages.
     * Returns [reliable, confidence, cols*rows*2 normalized upright source (ux, uy)...].
     */
    external fun nativeAnalyzeCurvedDewarp(
        bitmap: Bitmap,
        cols: Int,
        rows: Int,
    ): FloatArray

    /**
     * Exact full-resolution separable C1 Catmull-Rom (A = -0.5) mesh warper.
     * Eliminates coarse coordinate-map resize ripples and ringing so every dewarped glyph
     * retains native flatbed-scan straightness and OCR accuracy.
     */
    external fun nativeWarpBitmapWithMesh(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        cols: Int,
        rows: Int,
        pointsInterleaved: FloatArray,
        u0: Float,
        v0: Float,
        u1: Float,
        v1: Float,
        topBendX: Float,
        topBendY: Float,
        bottomBendX: Float,
        bottomBendY: Float,
        leftBendX: Float,
        leftBendY: Float,
        rightBendX: Float,
        rightBendY: Float,
        linearScale: Float,
    ): Boolean

    /**
     * Skin-tone-agnostic CIELAB border-connected finger/occluder detector with cast-shadow halo.
     * Writes 0/255 mask into [outMaskBitmap] (ALPHA_8) and [regionCount, overlapsText] into [outStats].
     */
    external fun nativeDetectFingers(
        bitmap: Bitmap,
        outMaskBitmap: Bitmap,
        outStats: IntArray,
    ): Boolean

    /**
     * Outside-crop-context CIELAB border-connected finger/occluder detector.
     * [paddedBitmap] is an RGBA_8888 warped bitmap carrying surrounding outside-crop context
     * pixels (alpha = 255 inside camera sensor bounds, alpha = 0 outside frame) around the
     * inner crop rect ([innerX], [innerY], [innerW], [innerH]).
     * Writes 0/255 mask strictly for the inner crop into [outMaskBitmap] (ALPHA_8) and
     * [regionCount, overlapsText] into [outStats].
     */
    external fun nativeDetectFingersWithContext(
        paddedBitmap: Bitmap,
        innerX: Int,
        innerY: Int,
        innerW: Int,
        innerH: Int,
        outMaskBitmap: Bitmap,
        outStats: IntArray,
    ): Boolean

    /**
     * Safe Kotlin wrapper around [nativeDetectFingersWithContext] that checks initialization and
     * degrades gracefully if the native library is unavailable (e.g. pure JVM tests).
     */
    fun detectFingersWithContext(
        paddedBitmap: Bitmap,
        innerX: Int,
        innerY: Int,
        innerW: Int,
        innerH: Int,
        outMaskBitmap: Bitmap,
        outStats: IntArray,
    ): Boolean {
        if (!ensureInitialized()) return false
        return try {
            nativeDetectFingersWithContext(
                paddedBitmap = paddedBitmap,
                innerX = innerX,
                innerY = innerY,
                innerW = innerW,
                innerH = innerH,
                outMaskBitmap = outMaskBitmap,
                outStats = outStats,
            )
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    /**
     * Isolate Content: finds what the page says (text, tables, photos, boxes) by growing from the
     * centre and writes everything else - fingers, binding, shadows, edges - as 0/255 into
     * [outMaskBitmap] (ALPHA_8). [outStats] = [kept area permille, content blocks, edge regions].
     * Returns false with an empty mask when no content was found.
     */
    external fun nativeIsolateContent(
        bitmap: Bitmap,
        outMaskBitmap: Bitmap,
        outStats: IntArray,
    ): Boolean

    /**
     * Local native-resolution ROI finger inpainting (in-place on [bitmap]):
     * methodOrdinal: 0 = FAST_PAPER_FILL, 1 = RULED_TEXTURE_FILL, 2 = SMART_HYBRID_FILL.
     */
    external fun nativeInpaintFingerRoi(
        bitmap: Bitmap,
        maskBitmap: Bitmap,
        methodOrdinal: Int,
    ): Boolean

    /**
     * Applies any of the 9 high-craft document enhancement filters (plus optional single-pass
     * Jung Water-Filling deshadow) directly on RGBA_8888 bitmaps.
     */
    external fun nativeApplyFilter(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        filterOrdinal: Int,
        intensity: Float,
        contrast: Float,
        brightness: Float,
        deshadowEnabled: Boolean,
    ): Boolean

    fun nativeApplyFilter(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        filterOrdinal: Int,
        intensity: Float,
        contrast: Float,
        brightness: Float,
    ): Boolean = nativeApplyFilter(
        srcBitmap = srcBitmap,
        dstBitmap = dstBitmap,
        filterOrdinal = filterOrdinal,
        intensity = intensity,
        contrast = contrast,
        brightness = brightness,
        deshadowEnabled = false,
    )

    /**
     * Exact ITU-T T.6 CCITT Group 4 1-bit lossless encoder.
     * [packed1BitMask] is MSB-first packed ((width + 7) / 8 bytes/row, bit 1 = black ink, bit 0 = white).
     */
    external fun nativeEncodeCcittGroup4(
        packed1BitMask: ByteArray,
        width: Int,
        height: Int,
        emitEofb: Boolean,
    ): ByteArray

    /**
     * Segments enhanced full-res scan into 3-layer MRC:
     * 1-bit packed text mask (PhotoMask-excluded), text-erased background RGBA, Voronoi foreground RGBA.
     * Writes [inkPixelCount, isMonochromeInk, photoAreaPercent, meanInkRgb] into [outStats].
     */
    external fun nativeSegmentMrc3Layer(
        bitmap: Bitmap,
        outMaskPacked: ByteArray,
        outBgBitmap: Bitmap,
        outFgBitmap: Bitmap,
        outStats: IntArray,
    ): Boolean
}
