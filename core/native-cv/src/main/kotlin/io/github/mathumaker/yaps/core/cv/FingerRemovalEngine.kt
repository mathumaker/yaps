/*
 * YAPS — Skin-Tone-Agnostic Finger Detection & Local ROI Inpainting Facade (Apache-2.0)
 */
package io.github.mathumaker.yaps.core.cv

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt

data class FingerDetectionResult(
    val maskBitmap: Bitmap,
    val regionCount: Int,
    val overlapsTextWarning: Boolean,
)

@Singleton
class FingerRemovalEngine @Inject constructor() {

    /**
     * Detects border-intruding fingers, nails, sleeves, and their cast shadows across
     * all skin tones (Fitzpatrick I-VI) in CIELAB, producing an editable ALPHA_8 mask bitmap.
     */
    fun detectFingers(
        croppedBitmap: Bitmap,
        maskMaxDim: Int = 512,
    ): FingerDetectionResult {
        val maxSrc = max(croppedBitmap.width, croppedBitmap.height)
        val scale = if (maxSrc > maskMaxDim) maskMaxDim.toFloat() / maxSrc else 1f
        val maskW = max(32, (croppedBitmap.width * scale).roundToInt())
        val maskH = max(32, (croppedBitmap.height * scale).roundToInt())
        val mask = Bitmap.createBitmap(maskW, maskH, Bitmap.Config.ALPHA_8)

        if (!NativeCvBridge.ensureInitialized()) {
            return FingerDetectionResult(mask, regionCount = 0, overlapsTextWarning = false)
        }

        val rgbaSrc = ensureRgba8888(croppedBitmap)
        val stats = IntArray(2)
        try {
            val ok = NativeCvBridge.nativeDetectFingers(rgbaSrc, mask, stats)
            return if (ok) {
                FingerDetectionResult(
                    maskBitmap = mask,
                    regionCount = stats[0],
                    overlapsTextWarning = stats[1] != 0,
                )
            } else {
                FingerDetectionResult(mask, regionCount = 0, overlapsTextWarning = false)
            }
        } finally {
            if (rgbaSrc !== croppedBitmap) rgbaSrc.recycle()
        }
    }

    /**
     * Detects border-intruding fingers, nails, sleeves, and their cast shadows using
     * outside-crop context pixels from [warpedContext] (where RGBA alpha = 0 marks out-of-sensor
     * areas), producing an editable ALPHA_8 mask bitmap strictly aligned to the inner crop rect.
     */
    fun detectFingersWithContext(
        warpedContext: WarpedContextBitmap,
        maskMaxDim: Int = 512,
    ): FingerDetectionResult {
        val innerW = warpedContext.innerW.coerceAtLeast(1)
        val innerH = warpedContext.innerH.coerceAtLeast(1)
        val maxInner = max(innerW, innerH)
        val scale = if (maxInner > maskMaxDim) maskMaxDim.toFloat() / maxInner else 1f
        val maskW = max(32, (innerW * scale).roundToInt())
        val maskH = max(32, (innerH * scale).roundToInt())
        val mask = Bitmap.createBitmap(maskW, maskH, Bitmap.Config.ALPHA_8)

        if (!NativeCvBridge.ensureInitialized()) {
            return FingerDetectionResult(mask, regionCount = 0, overlapsTextWarning = false)
        }

        val rgbaSrc = ensureRgba8888(warpedContext.bitmap)
        val stats = IntArray(2)
        try {
            val ok = NativeCvBridge.detectFingersWithContext(
                paddedBitmap = rgbaSrc,
                innerX = warpedContext.innerX,
                innerY = warpedContext.innerY,
                innerW = innerW,
                innerH = innerH,
                outMaskBitmap = mask,
                outStats = stats,
            )
            return if (ok) {
                FingerDetectionResult(
                    maskBitmap = mask,
                    regionCount = stats[0],
                    overlapsTextWarning = stats[1] != 0,
                )
            } else {
                FingerDetectionResult(mask, regionCount = 0, overlapsTextWarning = false)
            }
        } finally {
            if (rgbaSrc !== warpedContext.bitmap) rgbaSrc.recycle()
        }
    }

    /**
     * Removes masked finger regions at native page resolution using local ROI extraction
     * (never downscales the page!).
     */
    fun inpaintFingers(
        croppedBitmap: Bitmap,
        maskBitmap: Bitmap,
        method: FingerRemovalMethod,
    ): Bitmap {
        val out = croppedBitmap.copy(Bitmap.Config.ARGB_8888, true)
        if (!NativeCvBridge.ensureInitialized()) return out

        val alphaMask = if (maskBitmap.config == Bitmap.Config.ALPHA_8) {
            maskBitmap
        } else {
            maskBitmap.copy(Bitmap.Config.ALPHA_8, false)
        }
        try {
            NativeCvBridge.nativeInpaintFingerRoi(out, alphaMask, method.ordinal)
            return out
        } finally {
            if (alphaMask !== maskBitmap) alphaMask.recycle()
        }
    }

    private fun ensureRgba8888(bmp: Bitmap): Bitmap =
        if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
}
