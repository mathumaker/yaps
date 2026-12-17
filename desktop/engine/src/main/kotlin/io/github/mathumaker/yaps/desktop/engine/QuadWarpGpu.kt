package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.cv.DesktopQuadWarpHook
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat

/**
 * GPU replacement for PerspectiveWarpEngine's OpenCV quad pass (GaussianBlur 8U fixed point +
 * warpPerspective fixed-point remap + Core.rotate), bit-identical: the inverse matrix still comes
 * from OpenCV's own invert(), and native/gpu_filter.cpp reproduces OpenCV's Gaussian kernel,
 * interpolation tables, block-wise coordinate arithmetic and BORDER_REPLICATE taps.
 */
object QuadWarpGpu : DesktopQuadWarpHook {
    val available: Boolean by lazy {
        System.getenv("YAPS_GPU") != "0" && System.getenv("YAPS_GPU_QUADWARP") != "0" &&
            runCatching { NativeCvBridge.ensureInitialized() && nativeAvailable() }.getOrDefault(false)
    }

    override fun warp(source: Bitmap, homography: DoubleArray, outW: Int, outH: Int, linearScale: Double, rotationDegrees: Int): Bitmap? {
        if (rotationDegrees !in intArrayOf(0, 90, 180, 270) || source.config != Bitmap.Config.ARGB_8888) return null
        // warpPerspective without WARP_INVERSE_MAP inverts the matrix with invert() (default DECOMP_LU).
        val fwd = Mat(3, 3, CvType.CV_64F)
        val inv = Mat()
        val minv = DoubleArray(9)
        try {
            fwd.put(0, 0, *homography)
            Core.invert(fwd, inv)
            inv.get(0, 0, minv)
        } finally {
            fwd.release()
            inv.release()
        }
        // Same choices as PerspectiveWarpEngine.prepareAntiAliasedSourceMat / warpWithOpenCv.
        var ksize = 0
        var sigma = 0.0
        if (linearScale < 0.85) {
            sigma = (0.48 / linearScale.coerceAtLeast(0.1)).coerceIn(0.4, 2.2)
            ksize = Math.rint(sigma * 3 * 2 + 1).toInt() or 1 // createGaussianKernels for CV_8U
        }
        val cubic = !(linearScale < 0.70)
        val quarter = rotationDegrees == 90 || rotationDegrees == 270
        val out = Bitmap.createForOverwrite(if (quarter) outH else outW, if (quarter) outW else outH, Bitmap.Config.ARGB_8888)
        if (!nativeWarp(source, minv, outW, outH, cubic, ksize, sigma, rotationDegrees, out)) {
            out.recycle()
            return null
        }
        return out
    }

    fun gaussKernel(n: Int, sigma: Double): IntArray = nativeGaussKernel(n, sigma)

    @JvmStatic private external fun nativeAvailable(): Boolean
    @JvmStatic private external fun nativeWarp(
        src: Bitmap, minv: DoubleArray, outW: Int, outH: Int, cubic: Boolean, ksize: Int, sigma: Double, rot: Int, dst: Bitmap,
    ): Boolean
    @JvmStatic private external fun nativeGaussKernel(n: Int, sigma: Double): IntArray
}
