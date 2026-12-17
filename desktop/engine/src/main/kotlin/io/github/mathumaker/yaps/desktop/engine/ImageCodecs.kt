package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import android.graphics.Rect
import org.opencv.android.OpenCVLoader
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.OutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageReadParam
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream

/**
 * JPEG / PNG decode + encode for the Bitmap stand-in, through javax.imageio (IJG libjpeg: islow
 * IDCT, fancy upsampling, IJG quality tables, 4:2:0 — the same algorithms Android's libjpeg-turbo
 * uses by default, so decoded pixels normally match).
 */
object ImageCodecs {
    fun bounds(bytes: ByteArray): Triple<Int, Int, String>? {
        jpegSize(bytes)?.let { (w, h) -> return Triple(w, h, "image/jpeg") }
        return boundsImageIo(bytes)
    }

    /** JPEG frame size from the SOFn segment (what libjpeg reports), or null if not a JPEG. */
    fun jpegSize(bytes: ByteArray): Pair<Int, Int>? {
        var i = 0
        return parseJpegSize { n ->
            if (i + n > bytes.size) null else bytes.copyOfRange(i, i + n).also { i += n }
        }
    }

    /** Same as [jpegSize] but reads only the header segments of [file]. */
    fun jpegSize(file: java.io.File): Pair<Int, Int>? =
        java.io.RandomAccessFile(file, "r").use { raf ->
            parseJpegSize { n ->
                if (raf.filePointer + n > raf.length()) null else ByteArray(n).also { raf.readFully(it) }
            }
        }

    /** [read] returns the next n bytes (or null at EOF). Skipped segment bodies are read and dropped. */
    private inline fun parseJpegSize(read: (Int) -> ByteArray?): Pair<Int, Int>? {
        val soi = read(2) ?: return null
        if ((soi[0].toInt() and 0xFF) != 0xFF || (soi[1].toInt() and 0xFF) != 0xD8) return null
        while (true) {
            val b = read(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
            if (b != 0xFF) return null
            var marker: Int
            do {
                marker = read(1)?.get(0)?.toInt()?.and(0xFF) ?: return null
            } while (marker == 0xFF)
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (marker == 0xD9 || marker == 0xDA) return null
            val lenBytes = read(2) ?: return null
            val len = ((lenBytes[0].toInt() and 0xFF) shl 8) or (lenBytes[1].toInt() and 0xFF)
            if (len < 2) return null
            val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            val body = read(len - 2) ?: return null
            if (isSof) {
                if (body.size < 5) return null
                val h = ((body[1].toInt() and 0xFF) shl 8) or (body[2].toInt() and 0xFF)
                val w = ((body[3].toInt() and 0xFF) shl 8) or (body[4].toInt() and 0xFF)
                return if (w > 0 && h > 0) w to h else null
            }
        }
    }

    private fun boundsImageIo(bytes: ByteArray): Triple<Int, Int, String>? {
        ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.input = input
                val mime = reader.originatingProvider.mimeTypes.firstOrNull() ?: "image/*"
                return Triple(reader.getWidth(0), reader.getHeight(0), mime)
            } finally {
                reader.dispose()
            }
        }
    }

    /**
     * Decodes [region] (or the whole image) to ARGB_8888. [sampleSize] > 1 averages
     * sampleSize x sampleSize blocks (Android's libjpeg uses a scaled IDCT there: close, not exact).
     */
    fun decode(bytes: ByteArray, region: Rect?, sampleSize: Int): Bitmap? {
        if (bytes.size > 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            decodeJpegTurbo(bytes, region, sampleSize)?.let { return it }
        }
        val img: BufferedImage = ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.input = input
                val param: ImageReadParam = reader.defaultReadParam
                if (region != null) {
                    param.sourceRegion = java.awt.Rectangle(region.left, region.top, region.width(), region.height())
                }
                reader.read(0, param)
            } finally {
                reader.dispose()
            }
        } ?: return null
        val w = img.width
        val h = img.height
        val argb = img.getRGB(0, 0, w, h, null, 0, w)
        val full = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
        full.setHasAlpha(img.colorModel.hasAlpha())
        if (sampleSize <= 1) return full
        val s = Integer.highestOneBit(sampleSize)
        val ow = maxOf(1, w / s)
        val oh = maxOf(1, h / s)
        val out = IntArray(ow * oh)
        for (y in 0 until oh) for (x in 0 until ow) {
            var a = 0; var r = 0; var g = 0; var b = 0
            for (dy in 0 until s) for (dx in 0 until s) {
                val p = argb[(y * s + dy) * w + x * s + dx]
                a += p ushr 24; r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF
            }
            val n = s * s
            out[y * ow + x] = ((a + n / 2) / n shl 24) or ((r + n / 2) / n shl 16) or ((g + n / 2) / n shl 8) or ((b + n / 2) / n)
        }
        full.recycle()
        return Bitmap.createBitmap(out, ow, oh, Bitmap.Config.ARGB_8888)
    }

    /**
     * libjpeg-turbo (SIMD) through OpenCV imgcodecs: the decoder Android uses, ~4x faster than
     * javax.imageio. EXIF orientation is ignored like BitmapFactory; sampleSize 2/4/8 uses
     * libjpeg's scaled IDCT exactly like Android's inSampleSize. Pixels land straight in the bitmap.
     */
    private fun decodeJpegTurbo(bytes: ByteArray, region: Rect?, sampleSize: Int): Bitmap? {
        val s = when {
            sampleSize >= 8 -> 8
            sampleSize >= 4 -> 4
            sampleSize >= 2 -> 2
            else -> 1
        }
        decodeTurboJpegSimd(bytes, region, s)?.let { return it }
        OpenCVLoader.initLocal()
        val reduced = when (s) {
            2 -> Imgcodecs.IMREAD_REDUCED_COLOR_2
            4 -> Imgcodecs.IMREAD_REDUCED_COLOR_4
            8 -> Imgcodecs.IMREAD_REDUCED_COLOR_8
            else -> Imgcodecs.IMREAD_COLOR
        }
        val buf = MatOfByte(*bytes)
        val bgr = Imgcodecs.imdecode(buf, reduced or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        buf.release()
        if (bgr.empty()) return null
        try {
            val src: Mat = if (region != null) {
                val x0 = (region.left / s).coerceIn(0, bgr.cols() - 1)
                val y0 = (region.top / s).coerceIn(0, bgr.rows() - 1)
                val x1 = (region.right / s).coerceIn(x0 + 1, bgr.cols())
                val y1 = (region.bottom / s).coerceIn(y0 + 1, bgr.rows())
                bgr.submat(y0, y1, x0, x1)
            } else {
                bgr
            }
            val out = Bitmap.createForOverwrite(src.cols(), src.rows(), Bitmap.Config.ARGB_8888)
            val dst = Mat(out.height, out.width, CvType.CV_8UC4, out.buf())
            Imgproc.cvtColor(src, dst, Imgproc.COLOR_BGR2RGBA)
            dst.release()
            if (src !== bgr) src.release()
            return out
        } finally {
            bgr.release()
        }
    }

    /** SIMD TurboJPEG straight into the bitmap (same pixels as the OpenCV path below). */
    private fun decodeTurboJpegSimd(bytes: ByteArray, region: Rect?, s: Int): Bitmap? {
        val (fullW, fullH) = TurboJpeg.size(bytes) ?: return null
        val sw = (fullW + s - 1) / s
        val sh = (fullH + s - 1) / s
        val x0: Int
        val y0: Int
        val x1: Int
        val y1: Int
        if (region != null) {
            x0 = (region.left / s).coerceIn(0, sw - 1)
            y0 = (region.top / s).coerceIn(0, sh - 1)
            x1 = (region.right / s).coerceIn(x0 + 1, sw)
            y1 = (region.bottom / s).coerceIn(y0 + 1, sh)
        } else {
            x0 = 0; y0 = 0; x1 = sw; y1 = sh
        }
        val out = Bitmap.createForOverwrite(x1 - x0, y1 - y0, Bitmap.Config.ARGB_8888)
        if (!TurboJpeg.decode(bytes, sw, sh, x0, y0, x1 - x0, y1 - y0, out.buf(), out.rowBytes)) {
            out.recycle()
            return null
        }
        return out
    }

    private fun encodeJpegTurbo(bitmap: Bitmap, quality: Int, stream: OutputStream): Boolean {
        TurboJpeg.encode(bitmap.buf(), bitmap.width, bitmap.height, bitmap.rowBytes, quality.coerceIn(0, 100))?.let {
            stream.write(it)
            return true
        }
        return encodeJpegOpenCv(bitmap, quality, stream)
    }

    /** OpenCV imgcodecs (non-SIMD libjpeg-turbo) encoder; also the reference for the SIMD path's bytes. */
    internal fun encodeJpegOpenCv(bitmap: Bitmap, quality: Int, stream: OutputStream): Boolean {
        OpenCVLoader.initLocal()
        val rgba = Mat(bitmap.height, bitmap.width, CvType.CV_8UC4, bitmap.buf())
        val bgr = Mat()
        val out = MatOfByte()
        try {
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            val ok = Imgcodecs.imencode(".jpg", bgr, out, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, quality.coerceIn(0, 100)))
            if (!ok) return false
            stream.write(out.toArray())
            return true
        } finally {
            rgba.release()
            bgr.release()
            out.release()
        }
    }

    fun encode(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int, stream: OutputStream): Boolean {
        if (format == Bitmap.CompressFormat.JPEG && bitmap.config == Bitmap.Config.ARGB_8888) {
            return encodeJpegTurbo(bitmap, quality, stream)
        }
        val w = bitmap.width
        val h = bitmap.height
        val px = IntArray(w * h)
        bitmap.getPixels(px, 0, w, 0, 0, w, h)
        return when (format) {
            Bitmap.CompressFormat.JPEG -> {
                // Like Skia: alpha is dropped, RGB written as stored.
                val img = BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR)
                img.setRGB(0, 0, w, h, px, 0, w)
                val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
                try {
                    val param = writer.defaultWriteParam.apply {
                        compressionMode = ImageWriteParam.MODE_EXPLICIT
                        compressionQuality = quality.coerceIn(0, 100) / 100f
                    }
                    MemoryCacheImageOutputStream(stream).use { out ->
                        writer.output = out
                        writer.write(null, IIOImage(img, null, null), param)
                    }
                    true
                } finally {
                    writer.dispose()
                }
            }
            else -> {
                val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
                img.setRGB(0, 0, w, h, px, 0, w)
                val type = ImageTypeSpecifier.createFromRenderedImage(img)
                val writer = ImageIO.getImageWriters(type, "png").next()
                try {
                    MemoryCacheImageOutputStream(stream).use { out ->
                        writer.output = out
                        writer.write(img)
                    }
                    true
                } finally {
                    writer.dispose()
                }
            }
        }
    }
}
