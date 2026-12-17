/*
 * YAPS — Isolate Content facade (Apache-2.0)
 */
package io.github.mathumaker.yaps.core.cv

import android.graphics.Bitmap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt

data class ContentIsolationResult(
    /** ALPHA_8, 255 = remove (everything that is not the page's content). */
    val maskBitmap: Bitmap,
    /** False when no content was found: the mask is then empty (nothing removed). */
    val found: Boolean,
    val keptPermille: Int,
    val contentBlocks: Int,
    val edgeRegions: Int,
)

/**
 * Isolate Content: instead of detecting fingers, keeps what the page says (text, tables, photos,
 * coloured boxes, drawings) - grown outward from the page centre - and marks everything around it
 * (fingers, binding, shadows, the desk, punch holes, the facing page's rim) for removal.
 * The mask uses the same space and size rules as the finger mask, so the same editor, brushes
 * and removal methods apply to it.
 */
@Singleton
class ContentIsolationEngine @Inject constructor() {

    fun isolateContent(croppedBitmap: Bitmap, maskMaxDim: Int = 512): ContentIsolationResult {
        val maxSrc = max(croppedBitmap.width, croppedBitmap.height)
        val scale = if (maxSrc > maskMaxDim) maskMaxDim.toFloat() / maxSrc else 1f
        val maskW = max(32, (croppedBitmap.width * scale).roundToInt())
        val maskH = max(32, (croppedBitmap.height * scale).roundToInt())
        val mask = Bitmap.createBitmap(maskW, maskH, Bitmap.Config.ALPHA_8)
        if (!NativeCvBridge.ensureInitialized()) {
            return ContentIsolationResult(mask, found = false, keptPermille = 0, contentBlocks = 0, edgeRegions = 0)
        }
        val rgba = if (croppedBitmap.config == Bitmap.Config.ARGB_8888) {
            croppedBitmap
        } else {
            croppedBitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        try {
            val stats = IntArray(3)
            val found = NativeCvBridge.nativeIsolateContent(rgba, mask, stats)
            return ContentIsolationResult(mask, found, stats[0], stats[1], stats[2])
        } finally {
            if (rgba !== croppedBitmap) rgba.recycle()
        }
    }
}
