/*
 * YAPS — High-Craft Document Enhancement Filter Engine (Apache-2.0)
 */
package io.github.mathumaker.yaps.core.cv

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.FilterConfig
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

@Singleton
class DocumentFilterEngine @Inject constructor() {

    /**
     * Renders any of the 9 YAPS document filters directly on full-resolution RGBA bitmaps
     * in C++20 (using 1/4-res illumination fields for 16x speedup).
     */
    fun applyFilter(
        source: Bitmap,
        config: FilterConfig,
    ): Bitmap {
        val isNoOpOriginal = config.filterId == DocumentFilterId.ORIGINAL &&
            !config.deshadowEnabled &&
            abs(config.contrast) < 1e-4f &&
            abs(config.brightness) < 1e-4f
        if (isNoOpOriginal) {
            return source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val dst = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        applyFilterInto(source, dst, config)
        return dst
    }

    /**
     * Zero-allocation single-pass variant rendering [source] into pre-allocated [destination]
     * of identical dimensions. When [FilterConfig.deshadowEnabled] is true, Jung Water-Filling
     * shadow normalization runs in-place inside C++20 before the filter's tone/color mapping with
     * zero extra bitmap allocations.
     */
    fun applyFilterInto(
        source: Bitmap,
        destination: Bitmap,
        config: FilterConfig,
    ): Boolean {
        if (!NativeCvBridge.ensureInitialized()) {
            return false
        }
        val rgbaSrc = if (source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, false)
        }
        try {
            val effectiveOrdinal = if (
                config.filterId == DocumentFilterId.ORIGINAL && config.deshadowEnabled
            ) {
                PURE_DESHADOW_ORDINAL
            } else {
                config.filterId.ordinal
            }
            val effectiveDeshadow = config.deshadowEnabled ||
                config.filterId == DocumentFilterId.DEEP_DESHADOW

            return NativeCvBridge.nativeApplyFilter(
                srcBitmap = rgbaSrc,
                dstBitmap = destination,
                filterOrdinal = effectiveOrdinal,
                intensity = config.intensity.coerceIn(0f, 1f),
                contrast = config.contrast.coerceIn(-1f, 1f),
                brightness = config.brightness.coerceIn(-1f, 1f),
                deshadowEnabled = effectiveDeshadow,
            )
        } finally {
            if (rgbaSrc !== source && !rgbaSrc.isRecycled) rgbaSrc.recycle()
        }
    }

    companion object {
        private const val PURE_DESHADOW_ORDINAL = 9
    }
}
