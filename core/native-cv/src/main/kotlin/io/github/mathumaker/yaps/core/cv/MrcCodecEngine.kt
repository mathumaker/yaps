/*
 * YAPS — 3-Layer MRC Segmentation & CCITT Group 4 Codec Facade (Apache-2.0)
 */
package io.github.mathumaker.yaps.core.cv

import android.graphics.Bitmap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

data class MrcSegmentationResult(
    val maskWidth: Int,
    val maskHeight: Int,
    val packed1BitMask: ByteArray,
    val ccittG4MaskStream: ByteArray,
    val backgroundBitmap: Bitmap,
    val foregroundBitmap: Bitmap?,
    val isMonochromeInk: Boolean,
    val inkPixelCount: Int,
    val photoAreaPercent: Int,
    val meanInkRgb: Int,
) {
    fun recycleBitmaps() {
        if (!backgroundBitmap.isRecycled) backgroundBitmap.recycle()
        if (foregroundBitmap != null && !foregroundBitmap.isRecycled) foregroundBitmap.recycle()
    }
}

@Singleton
class MrcCodecEngine @Inject constructor() {

    /**
     * Encodes a packed 1-bit MSB-first mask (`(width + 7) / 8` bytes/row, bit 1 = black ink)
     * using exact ITU-T T.6 CCITT Group 4 lossless compression.
     * Uses C++20 native encoder on Android devices and identical pure-Kotlin codec on JVM.
     */
    fun encodeCcittGroup4(
        packed1BitMask: ByteArray,
        width: Int,
        height: Int,
        emitEofb: Boolean = true,
    ): ByteArray {
        return if (NativeCvBridge.ensureInitialized()) {
            NativeCvBridge.nativeEncodeCcittGroup4(packed1BitMask, width, height, emitEofb)
        } else {
            CcittGroup4Codec.encode(packed1BitMask, width, height, emitEofb)
        }
    }

    /**
     * Segments an enhanced full-resolution scan into 3-layer MRC:
     *   1. Full-res 1-bit CCITT G4 text stencil (`PhotoMask`-excluded)
     *   2. Downsampled text-erased background RGB bitmap (zero gray text halos)
     *   3. Downsampled Voronoi-dilated foreground RGB bitmap (omitted when [isMonochromeInk] is true
     *      so the PDF writer can emit the fast 2-layer `/ImageMask true` optimization!)
     */
    fun segmentMrc3Layer(
        bitmap: Bitmap,
        downsampleFactor: Int = 3,
        emitEofb: Boolean = true,
    ): MrcSegmentationResult {
        val w = bitmap.width
        val h = bitmap.height
        val factor = downsampleFactor.coerceIn(2, 4)
        val lowW = max(16, w / factor)
        val lowH = max(16, h / factor)

        val rowBytes = (w + 7) / 8
        val packedMask = ByteArray(rowBytes * h)
        val bgBitmap = Bitmap.createBitmap(lowW, lowH, Bitmap.Config.ARGB_8888)
        val fgBitmap = Bitmap.createBitmap(lowW, lowH, Bitmap.Config.ARGB_8888)
        val stats = IntArray(4)

        val rgbaSrc = if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }

        try {
            if (NativeCvBridge.ensureInitialized()) {
                NativeCvBridge.nativeSegmentMrc3Layer(rgbaSrc, packedMask, bgBitmap, fgBitmap, stats)
            }
        } finally {
            if (rgbaSrc !== bitmap) rgbaSrc.recycle()
        }

        val inkPixelCount = stats[0]
        val isMonochrome = stats[1] != 0
        val photoAreaPercent = stats[2]
        val meanInkRgb = stats[3]

        val g4Stream = encodeCcittGroup4(packedMask, w, h, emitEofb)

        val finalFg = if (isMonochrome) {
            fgBitmap.recycle()
            null
        } else {
            fgBitmap
        }

        return MrcSegmentationResult(
            maskWidth = w,
            maskHeight = h,
            packed1BitMask = packedMask,
            ccittG4MaskStream = g4Stream,
            backgroundBitmap = bgBitmap,
            foregroundBitmap = finalFg,
            isMonochromeInk = isMonochrome,
            inkPixelCount = inkPixelCount,
            photoAreaPercent = photoAreaPercent,
            meanInkRgb = meanInkRgb,
        )
    }
}
