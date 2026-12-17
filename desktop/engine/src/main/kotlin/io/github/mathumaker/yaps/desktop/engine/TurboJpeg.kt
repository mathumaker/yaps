package io.github.mathumaker.yaps.desktop.engine

import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import java.nio.ByteBuffer

/**
 * SIMD libjpeg-turbo (TurboJPEG API, `turbojpeg.dll` loaded by yaps_native at runtime; see
 * native/turbo_jpeg.cpp). Null/false when the DLL is missing: callers fall back to OpenCV imgcodecs,
 * which produces the same pixels about 3x slower.
 */
object TurboJpeg {
    val available: Boolean by lazy {
        runCatching { NativeCvBridge.ensureInitialized() && nativeAvailable() }.getOrDefault(false)
    }

    val encodeAvailable: Boolean by lazy {
        runCatching { available && nativeEncodeAvailable() }.getOrDefault(false)
    }

    /** Baseline 4:2:0 JPEG (libjpeg defaults, islow FDCT) of an RGBA buffer, or null. */
    fun encode(src: ByteBuffer, w: Int, h: Int, stride: Int, quality: Int): ByteArray? =
        if (encodeAvailable) nativeEncode(src, w, h, stride, quality) else null

    fun size(bytes: ByteArray): Pair<Int, Int>? {
        if (!available) return null
        val wh = IntArray(2)
        return if (nativeHeader(bytes, bytes.size, wh)) wh[0] to wh[1] else null
    }

    fun decode(bytes: ByteArray, scaledW: Int, scaledH: Int, x0: Int, y0: Int, w: Int, h: Int, dst: ByteBuffer, dstStride: Int): Boolean =
        available && nativeDecode(bytes, bytes.size, scaledW, scaledH, x0, y0, w, h, dst, dstStride) == 0

    @JvmStatic private external fun nativeAvailable(): Boolean
    @JvmStatic private external fun nativeEncodeAvailable(): Boolean
    @JvmStatic private external fun nativeEncode(src: ByteBuffer, w: Int, h: Int, stride: Int, quality: Int): ByteArray?
    @JvmStatic private external fun nativeHeader(src: ByteArray, len: Int, outWh: IntArray): Boolean
    @JvmStatic private external fun nativeDecode(
        src: ByteArray, len: Int, scaledW: Int, scaledH: Int, x0: Int, y0: Int, w: Int, h: Int, dst: ByteBuffer, dstStride: Int,
    ): Int
}
