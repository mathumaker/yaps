package org.opencv.android

import android.graphics.Bitmap
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/** Same contract as OpenCV's Android Utils for ARGB_8888 bitmaps (raw premultiplied RGBA bytes). */
object Utils {
    @JvmStatic
    fun bitmapToMat(bmp: Bitmap, mat: Mat) = bitmapToMat(bmp, mat, false)

    @JvmStatic
    fun bitmapToMat(bmp: Bitmap, mat: Mat, unPremultiplyAlpha: Boolean) {
        require(bmp.config == Bitmap.Config.ARGB_8888) { "bitmapToMat supports ARGB_8888 only" }
        val view = Mat(bmp.height, bmp.width, CvType.CV_8UC4, bmp.buf())
        try {
            if (unPremultiplyAlpha) Imgproc.cvtColor(view, mat, Imgproc.COLOR_mRGBA2RGBA) else view.copyTo(mat)
        } finally {
            view.release()
        }
    }

    @JvmStatic
    fun matToBitmap(mat: Mat, bmp: Bitmap) = matToBitmap(mat, bmp, false)

    @JvmStatic
    fun matToBitmap(mat: Mat, bmp: Bitmap, premultiplyAlpha: Boolean) {
        require(bmp.config == Bitmap.Config.ARGB_8888) { "matToBitmap supports ARGB_8888 only" }
        require(mat.rows() == bmp.height && mat.cols() == bmp.width) { "Mat ${mat.size()} != bitmap ${bmp.width}x${bmp.height}" }
        val view = Mat(bmp.height, bmp.width, CvType.CV_8UC4, bmp.buf())
        try {
            when (mat.type()) {
                CvType.CV_8UC1 -> Imgproc.cvtColor(mat, view, Imgproc.COLOR_GRAY2RGBA)
                CvType.CV_8UC3 -> Imgproc.cvtColor(mat, view, Imgproc.COLOR_RGB2RGBA)
                CvType.CV_8UC4 -> if (premultiplyAlpha) Imgproc.cvtColor(mat, view, Imgproc.COLOR_RGBA2mRGBA) else mat.copyTo(view)
                else -> throw IllegalArgumentException("matToBitmap: unsupported Mat type ${CvType.typeToString(mat.type())}")
            }
        } finally {
            view.release()
        }
    }
}
