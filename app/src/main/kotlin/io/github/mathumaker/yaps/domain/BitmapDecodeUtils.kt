package io.github.mathumaker.yaps.domain

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import androidx.exifinterface.media.ExifInterface
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.model.DewarpMeshData
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object BitmapDecodeUtils {

    private const val MAX_FULLRES_DECODE_DIM = 4200

    /**
     * Smoothly resizes [bitmap] to ([targetWidth], [targetHeight]) using OpenCV `INTER_AREA`
     * when shrinking (or `INTER_LANCZOS4` when upscaling), falling back to iterative 2x halving
     * with bilinear filtering if OpenCV is not loaded. Never recycles [bitmap].
     */
    fun scaleDownAntiAliased(bitmap: Bitmap, targetWidth: Int, targetHeight: Int): Bitmap {
        val dstW = targetWidth.coerceAtLeast(1)
        val dstH = targetHeight.coerceAtLeast(1)
        if (bitmap.width == dstW && bitmap.height == dstH) return bitmap

        if (NativeCvBridge.ensureInitialized() && NativeCvBridge.isOpenCvAvailable) {
            val safeSrc = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            }
            val srcMat = Mat()
            val dstMat = Mat()
            try {
                Utils.bitmapToMat(safeSrc, srcMat)
                val interp = if (dstW <= safeSrc.width && dstH <= safeSrc.height) {
                    Imgproc.INTER_AREA
                } else {
                    Imgproc.INTER_LANCZOS4
                }
                Imgproc.resize(
                    srcMat,
                    dstMat,
                    Size(dstW.toDouble(), dstH.toDouble()),
                    0.0,
                    0.0,
                    interp,
                )
                val outBmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
                Utils.matToBitmap(dstMat, outBmp)
                return outBmp
            } finally {
                srcMat.release()
                dstMat.release()
                if (safeSrc !== bitmap && !safeSrc.isRecycled) safeSrc.recycle()
            }
        }

        // Pure-Android fallback: iterative 2x halving so box/bilinear filter never aliases >2x jumps
        var current = bitmap
        while (current.width / 2 >= dstW && current.height / 2 >= dstH &&
            (current.width / 2 > dstW || current.height / 2 > dstH)
        ) {
            val halfW = (current.width / 2).coerceAtLeast(dstW)
            val halfH = (current.height / 2).coerceAtLeast(dstH)
            val next = Bitmap.createScaledBitmap(current, halfW, halfH, true)
            if (current !== bitmap && next !== current && !current.isRecycled) {
                current.recycle()
            }
            current = next
        }
        val finalBmp = Bitmap.createScaledBitmap(current, dstW, dstH, true)
        if (current !== bitmap && finalBmp !== current && !current.isRecycled) {
            current.recycle()
        }
        return finalBmp
    }

    /**
     * Memory-safe subsampled bitmap decoder bounded by [maxDim] on the longest edge.
     * Avoids coarse 2x2 IDCT libjpeg decimation on <= 4200px sources when downscaling moderately,
     * using [scaleDownAntiAliased] (`INTER_AREA`) for crisp text strokes.
     */
    fun decodeSubsampled(
        file: File,
        maxDim: Int = 2048,
        applyExifOrientation: Boolean = false,
    ): Bitmap? {
        if (!file.isFile || file.length() <= 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        var inSampleSize = 1
        val longest = max(srcW, srcH)
        if (maxDim > 0 && longest > maxDim) {
            val minDecodedEdge = if (longest <= MAX_FULLRES_DECODE_DIM && maxDim >= 800) {
                longest + 1 // keep inSampleSize = 1 and let INTER_AREA handle anti-aliased scaling
            } else {
                max(maxDim * 2, maxDim)
            }
            while ((longest / (inSampleSize * 2)) >= minDecodedEdge) {
                inSampleSize *= 2
            }
        }

        val opts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val scaled = if (maxDim > 0 && max(decoded.width, decoded.height) > maxDim) {
            val scale = maxDim.toFloat() / max(decoded.width, decoded.height).toFloat()
            val nw = max(1, (decoded.width * scale).roundToInt())
            val nh = max(1, (decoded.height * scale).roundToInt())
            val s = scaleDownAntiAliased(decoded, nw, nh)
            if (s !== decoded) decoded.recycle()
            s
        } else {
            decoded
        }

        if (!applyExifOrientation) return scaled

        val rot = readExifRotation(file)
        if (rot == 0) return scaled
        val m = Matrix().apply { postRotate(rot.toFloat()) }
        val rotated = Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, m, true)
        if (rotated !== scaled) scaled.recycle()
        return rotated
    }

    private data class DecodedRoi(
        val bitmap: Bitmap,
        val srcW: Int,
        val srcH: Int,
        val leftPx: Int,
        val topPx: Int,
        val roiW: Int,
        val roiH: Int,
        val isFullFrameFallback: Boolean,
    )

    @Suppress("DEPRECATION")
    private fun decodeRoiBounds(
        file: File,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        padRatio: Float,
        targetMaxDim: Int,
    ): DecodedRoi? {
        if (!file.isFile || file.length() <= 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val srcW = bounds.outWidth
        val srcH = bounds.outHeight
        if (srcW <= 0 || srcH <= 0) return null

        val leftPx = floor((minX - padRatio).coerceAtLeast(0f) * srcW).toInt().coerceIn(0, srcW - 1)
        val topPx = floor((minY - padRatio).coerceAtLeast(0f) * srcH).toInt().coerceIn(0, srcH - 1)
        val rightPx = ceil((maxX + padRatio).coerceAtMost(1f) * srcW).toInt().coerceIn(leftPx + 1, srcW)
        val bottomPx = ceil((maxY + padRatio).coerceAtMost(1f) * srcH).toInt().coerceIn(topPx + 1, srcH)

        val roiW = rightPx - leftPx
        val roiH = bottomPx - topPx
        val roiLongest = max(roiW, roiH)
        val coversAlmostAll = roiW >= (srcW * 0.96f) && roiH >= (srcH * 0.96f)

        // Keep inSampleSize = 1 whenever roiLongest <= 4200 to prevent coarse 2x2 IDCT decimation!
        var inSampleSize = 1
        if (roiLongest > MAX_FULLRES_DECODE_DIM && targetMaxDim > 0 && roiLongest > targetMaxDim) {
            while ((roiLongest / (inSampleSize * 2)) >= targetMaxDim) {
                inSampleSize *= 2
            }
        }

        if (!coversAlmostAll) {
            val regionBitmap = runCatching {
                val decoder = BitmapRegionDecoder.newInstance(file.absolutePath, false)
                try {
                    val opts = BitmapFactory.Options().apply {
                        this.inSampleSize = inSampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    decoder.decodeRegion(Rect(leftPx, topPx, rightPx, bottomPx), opts)
                } finally {
                    decoder.recycle()
                }
            }.getOrNull()

            if (regionBitmap != null && regionBitmap.width > 0 && regionBitmap.height > 0) {
                return DecodedRoi(
                    bitmap = regionBitmap,
                    srcW = srcW,
                    srcH = srcH,
                    leftPx = leftPx,
                    topPx = topPx,
                    roiW = roiW,
                    roiH = roiH,
                    isFullFrameFallback = false,
                )
            }
        }

        // Full-frame or unsupported region format fallback: decode with ROI-aware maxDim cap
        val effectiveFullMaxDim = if (targetMaxDim <= 0) {
            0
        } else {
            val quadSpan = max(maxX - minX, maxY - minY).coerceIn(0.25f, 1f)
            min(max(srcW, srcH), (targetMaxDim / quadSpan).roundToInt()).coerceAtMost(MAX_FULLRES_DECODE_DIM)
        }
        val bmp = decodeSubsampled(file, maxDim = effectiveFullMaxDim, applyExifOrientation = false) ?: return null
        return DecodedRoi(
            bitmap = bmp,
            srcW = srcW,
            srcH = srcH,
            leftPx = 0,
            topPx = 0,
            roiW = srcW,
            roiH = srcH,
            isFullFrameFallback = true,
        )
    }

    /**
     * Full-native-resolution ROI decoder for perspective cropping:
     * Decodes ONLY the bounding box around [quad] (with small safety padding) via
     * [BitmapRegionDecoder] at crisp resolution (`inSampleSize = 1` when `roiLongest <= 4200`),
     * instead of prematurely downscaling the full camera sensor before cropping.
     */
    fun decodeRegionForQuad(
        file: File,
        quad: NormalizedQuad,
        targetMaxDim: Int = 3508,
        padRatio: Float = 0.015f,
    ): Pair<Bitmap, NormalizedQuad>? {
        val pts = quad.clamped().asList()
        val roi = decodeRoiBounds(
            file = file,
            minX = pts.minOf { it.x },
            minY = pts.minOf { it.y },
            maxX = pts.maxOf { it.x },
            maxY = pts.maxOf { it.y },
            padRatio = padRatio.coerceIn(0f, 0.5f),
            targetMaxDim = targetMaxDim,
        ) ?: return null

        if (roi.isFullFrameFallback) {
            return roi.bitmap to quad.clamped()
        }
        fun remap(p: NormalizedPoint): NormalizedPoint {
            val px = p.x * roi.srcW
            val py = p.y * roi.srcH
            val nx = ((px - roi.leftPx) / roi.roiW.toFloat()).coerceIn(0f, 1f)
            val ny = ((py - roi.topPx) / roi.roiH.toFloat()).coerceIn(0f, 1f)
            return NormalizedPoint(nx, ny)
        }
        val remapped = NormalizedQuad(
            topLeft = remap(quad.topLeft),
            topRight = remap(quad.topRight),
            bottomRight = remap(quad.bottomRight),
            bottomLeft = remap(quad.bottomLeft),
        )
        return roi.bitmap to remapped
    }

    /**
     * Full-native-resolution ROI decoder for curved mesh dewarping:
     * Computes `mesh.croppedBounds()`, adds 2% safety padding, decodes ROI via
     * [BitmapRegionDecoder] (`inSampleSize = 1` when `roiLongest <= 4200`), and remaps
     * `mesh.points` + `topBend/bottomBend/leftBend/rightBend` into the ROI bitmap's `[0, 1]` space.
     */
    fun decodeRegionForMesh(
        file: File,
        mesh: DewarpMeshData,
        targetMaxDim: Int = 3508,
        padRatio: Float = 0.02f,
    ): Pair<Bitmap, DewarpMeshData>? {
        if (!mesh.isValid()) return null
        val bounds = mesh.croppedBounds()
        val roi = decodeRoiBounds(
            file = file,
            minX = bounds[0],
            minY = bounds[1],
            maxX = bounds[2],
            maxY = bounds[3],
            padRatio = padRatio.coerceIn(0f, 0.5f),
            targetMaxDim = targetMaxDim,
        ) ?: return null

        if (roi.isFullFrameFallback) {
            return roi.bitmap to mesh
        }

        val scaleX = roi.srcW.toFloat() / roi.roiW.toFloat()
        val scaleY = roi.srcH.toFloat() / roi.roiH.toFloat()
        val remappedPts = ArrayList<Float>(mesh.points.size)
        var i = 0
        while (i + 1 < mesh.points.size) {
            val px = mesh.points[i] * roi.srcW
            val py = mesh.points[i + 1] * roi.srcH
            remappedPts.add((px - roi.leftPx) / roi.roiW.toFloat())
            remappedPts.add((py - roi.topPx) / roi.roiH.toFloat())
            i += 2
        }
        fun scaleBend(b: NormalizedPoint): NormalizedPoint =
            NormalizedPoint(b.x * scaleX, b.y * scaleY)

        val remappedMesh = mesh.copy(
            points = remappedPts,
            topBend = scaleBend(mesh.topBend),
            bottomBend = scaleBend(mesh.bottomBend),
            leftBend = scaleBend(mesh.leftBend),
            rightBend = scaleBend(mesh.rightBend),
        )
        return roi.bitmap to remappedMesh
    }

    fun readExifRotation(file: File): Int {
        return runCatching {
            when (
                ExifInterface(file.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            ) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        }.getOrDefault(0)
    }

    fun compressJpegToFile(bitmap: Bitmap, outFile: File, quality: Int = 92) {
        outFile.parentFile?.mkdirs()
        FileOutputStream(outFile).use { fos ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), fos)
            fos.flush()
        }
    }

    fun compressJpegToBytes(bitmap: Bitmap, quality: Int): ByteArray {
        val baos = ByteArrayOutputStream(65536)
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(10, 100), baos)
        return baos.toByteArray()
    }

    /**
     * Saves an ALPHA_8 mask bitmap cleanly as a lossless ARGB PNG (white with alpha = mask value)
     * so standard PNG decoders preserve every mask pixel identically.
     */
    fun saveAlphaMaskPng(alphaMask: Bitmap, outFile: File) {
        outFile.parentFile?.mkdirs()
        val w = alphaMask.width
        val h = alphaMask.height
        val argb = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(w * h)
        if (alphaMask.config == Bitmap.Config.ALPHA_8) {
            val buf = java.nio.ByteBuffer.allocate(w * h)
            alphaMask.copyPixelsToBuffer(buf)
            val bytes = buf.array()
            for (i in pixels.indices) {
                val a = bytes[i].toInt() and 0xFF
                pixels[i] = Color.argb(a, 244, 63, 94)
            }
        } else {
            alphaMask.getPixels(pixels, 0, w, 0, 0, w, h)
        }
        argb.setPixels(pixels, 0, w, 0, 0, w, h)
        try {
            FileOutputStream(outFile).use { fos ->
                argb.compress(Bitmap.CompressFormat.PNG, 100, fos)
                fos.flush()
            }
        } finally {
            argb.recycle()
        }
    }

    /**
     * Loads a saved mask PNG back into a mutable ALPHA_8 bitmap (alpha channel = mask intensity).
     */
    fun loadAlphaMaskPng(file: File): Bitmap? {
        if (!file.isFile || file.length() <= 0L) return null
        val decoded = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
        ) ?: return null
        val w = decoded.width
        val h = decoded.height
        val pixels = IntArray(w * h)
        decoded.getPixels(pixels, 0, w, 0, 0, w, h)
        decoded.recycle()

        val bytes = ByteArray(w * h)
        for (i in pixels.indices) {
            bytes[i] = ((pixels[i] ushr 24) and 0xFF).toByte()
        }
        val alpha = Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8)
        alpha.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(bytes))
        return alpha
    }

    fun extractRgbBytes(bitmap: Bitmap): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = ByteArray(w * h * 3)
        var j = 0
        for (p in pixels) {
            out[j++] = ((p ushr 16) and 0xFF).toByte()
            out[j++] = ((p ushr 8) and 0xFF).toByte()
            out[j++] = (p and 0xFF).toByte()
        }
        return out
    }

    fun extractGrayBytes(bitmap: Bitmap): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val out = ByteArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            out[i] = ((77 * r + 150 * g + 29 * b) ushr 8).toByte()
        }
        return out
    }

    fun pack1BitBilevelMask(bitmap: Bitmap, threshold: Int = 148): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val rowBytes = (w + 7) / 8
        val out = ByteArray(rowBytes * h)
        val row = IntArray(w)
        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            val rowOff = y * rowBytes
            for (x in 0 until w) {
                val p = row[x]
                val lum = (77 * ((p ushr 16) and 0xFF) + 150 * ((p ushr 8) and 0xFF) + 29 * (p and 0xFF)) ushr 8
                if (lum < threshold) {
                    out[rowOff + (x ushr 3)] = (out[rowOff + (x ushr 3)].toInt() or (0x80 ushr (x and 7))).toByte()
                }
            }
        }
        return out
    }
}
