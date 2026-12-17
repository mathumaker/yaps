/*
 * Copyright 2026 YAPS Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.github.mathumaker.yaps.core.storage

import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile

internal data class ImageMetadata(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
)

/**
 * Reads image pixel dimensions, EXIF rotation, and file format magic bytes without
 * allocating full-resolution decoded bitmaps into JVM heap.
 */
internal object ImageMetadataReader {

    fun read(file: File): ImageMetadata {
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            return ImageMetadata(0, 0, 0)
        }

        val exif = runCatching { ExifInterface(file) }.getOrNull()
        val rotation = when (
            exif?.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        ) {
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_TRANSPOSE,
            -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSVERSE,
            -> 270
            else -> 0
        }

        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }
        if (opts.outWidth > 0 && opts.outHeight > 0) {
            return ImageMetadata(opts.outWidth, opts.outHeight, rotation)
        }

        // Pure-Kotlin header fallback (handles formats/environments where BitmapFactory shadow returns 0)
        parseHeaderDimensions(file)?.let { (w, h) ->
            return ImageMetadata(w, h, rotation)
        }

        val exifW = exif?.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0) ?: 0
        val exifH = exif?.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0) ?: 0
        if (exifW > 0 && exifH > 0) {
            return ImageMetadata(exifW, exifH, rotation)
        }

        return ImageMetadata(0, 0, rotation)
    }

    fun sniffExtension(file: File): String? {
        if (!file.exists() || file.length() < 4L) return null
        val header = ByteArray(16)
        val read = runCatching {
            FileInputStream(file).use { it.read(header) }
        }.getOrDefault(0)
        if (read < 4) return null

        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (read >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte()
        ) {
            return "png"
        }

        // JPEG: FF D8 FF
        if (header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }

        // WebP: RIFF....WEBP
        if (read >= 12 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() &&
            header[11] == 'P'.code.toByte()
        ) {
            return "webp"
        }

        // BMP: BM
        if (header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte()) {
            return "bmp"
        }

        // HEIC/HEIF ISO BMFF: ....ftypheic / heix / mif1
        if (read >= 12 &&
            header[4] == 'f'.code.toByte() &&
            header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() &&
            header[7] == 'p'.code.toByte()
        ) {
            val brand = String(header, 8, 4, Charsets.US_ASCII).lowercase()
            if (brand.startsWith("hei") || brand == "mif1" || brand == "msf1") {
                return "heic"
            }
        }

        return null
    }

    private fun parseHeaderDimensions(file: File): Pair<Int, Int>? {
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                if (raf.length() < 10) return null
                val b0 = raf.read()
                val b1 = raf.read()

                // PNG
                if (b0 == 0x89 && b1 == 0x50 && raf.length() >= 24) {
                    val sig = ByteArray(6)
                    raf.readFully(sig)
                    if (sig[0] == 0x4E.toByte() && sig[1] == 0x47.toByte()) {
                        raf.seek(16)
                        val w = raf.readInt()
                        val h = raf.readInt()
                        if (w > 0 && h > 0) return w to h
                    }
                }

                // JPEG
                if (b0 == 0xFF && b1 == 0xD8) {
                    return parseJpegDimensions(raf)
                }

                // BMP
                if (b0 == 'B'.code && b1 == 'M'.code && raf.length() >= 26) {
                    raf.seek(18)
                    val w = readLittleEndianInt(raf)
                    val h = kotlin.math.abs(readLittleEndianInt(raf))
                    if (w > 0 && h > 0) return w to h
                }

                null
            }
        }.getOrNull()
    }

    private fun parseJpegDimensions(raf: RandomAccessFile): Pair<Int, Int>? {
        val len = raf.length()
        while (raf.filePointer < len - 1) {
            var markerPrefix = raf.read()
            if (markerPrefix == -1) return null
            if (markerPrefix != 0xFF) continue
            var marker = raf.read()
            while (marker == 0xFF) {
                marker = raf.read()
            }
            if (marker == -1 || marker == 0xD9 || marker == 0xDA) return null
            // Standalone markers without length
            if (marker == 0x01 || (marker in 0xD0..0xD8)) continue

            val segmentLen = raf.readUnsignedShort()
            if (segmentLen < 2) return null

            val isSof = marker in listOf(
                0xC0, 0xC1, 0xC2, 0xC3,
                0xC5, 0xC6, 0xC7,
                0xC9, 0xCA, 0xCB,
                0xCD, 0xCE, 0xCF,
            )
            if (isSof && segmentLen >= 7) {
                raf.readUnsignedByte() // sample precision
                val height = raf.readUnsignedShort()
                val width = raf.readUnsignedShort()
                if (width > 0 && height > 0) return width to height
                return null
            }

            val skip = segmentLen - 2L
            if (raf.filePointer + skip > len) return null
            raf.seek(raf.filePointer + skip)
        }
        return null
    }

    private fun readLittleEndianInt(raf: RandomAccessFile): Int {
        val b0 = raf.readUnsignedByte()
        val b1 = raf.readUnsignedByte()
        val b2 = raf.readUnsignedByte()
        val b3 = raf.readUnsignedByte()
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }
}
