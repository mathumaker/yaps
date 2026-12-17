/*
 * Copyright 2026 YAPS Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.mathumaker.yaps.core.pdf

import io.github.mathumaker.yaps.core.model.PageSizeMode
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

enum class PdfColorSpace(val pdfName: String, val components: Int) {
    DeviceRGB("/DeviceRGB", 3),
    DeviceGray("/DeviceGray", 1),
}

data class PdfPageDimensions(
    val widthPt: Float,
    val heightPt: Float,
)

data class PdfDrawRect(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
)

/**
 * Computes ISO 32000-1 page MediaBox dimensions (in 1/72-inch PDF user-space points)
 * and aspect-preserving image placement rectangles.
 */
object PdfPageSizing {
    const val A4_WIDTH_PT: Float = 595.28f
    const val A4_HEIGHT_PT: Float = 841.89f
    const val US_LETTER_WIDTH_PT: Float = 612f
    const val US_LETTER_HEIGHT_PT: Float = 792f
    const val DEFAULT_NATIVE_DPI: Float = 300f
    const val MAX_PDF_DIMENSION_PT: Float = 14400f

    fun computePagePoints(
        pixelWidth: Int,
        pixelHeight: Int,
        dpi: Int,
        pageSizeMode: PageSizeMode,
    ): PdfPageDimensions {
        require(pixelWidth > 0 && pixelHeight > 0) {
            "Pixel dimensions must be positive (got ${pixelWidth}x${pixelHeight})"
        }
        val landscape = pixelWidth > pixelHeight
        return when (pageSizeMode) {
            PageSizeMode.A4 -> if (landscape) {
                PdfPageDimensions(A4_HEIGHT_PT, A4_WIDTH_PT)
            } else {
                PdfPageDimensions(A4_WIDTH_PT, A4_HEIGHT_PT)
            }

            PageSizeMode.US_LETTER -> if (landscape) {
                PdfPageDimensions(US_LETTER_HEIGHT_PT, US_LETTER_WIDTH_PT)
            } else {
                PdfPageDimensions(US_LETTER_WIDTH_PT, US_LETTER_HEIGHT_PT)
            }

            PageSizeMode.AUTO_FIT -> {
                val effectiveDpi = if (dpi > 0) dpi.toFloat() else DEFAULT_NATIVE_DPI
                var w = (pixelWidth.toFloat() * 72f) / effectiveDpi
                var h = (pixelHeight.toFloat() * 72f) / effectiveDpi
                val maxDim = max(w, h)
                if (maxDim > MAX_PDF_DIMENSION_PT) {
                    val downscale = MAX_PDF_DIMENSION_PT / maxDim
                    w *= downscale
                    h *= downscale
                }
                PdfPageDimensions(
                    widthPt = max(1f, w),
                    heightPt = max(1f, h),
                )
            }
        }
    }

    /**
     * Fits an image of size [imageWidth]x[imageHeight] inside a page of size [pageWidthPt]x[pageHeightPt]
     * centered without aspect-ratio distortion.
     */
    fun computeAspectFitRect(
        imageWidth: Int,
        imageHeight: Int,
        pageWidthPt: Float,
        pageHeightPt: Float,
    ): PdfDrawRect {
        require(imageWidth > 0 && imageHeight > 0) { "Image dimensions must be positive" }
        require(pageWidthPt > 0f && pageHeightPt > 0f) { "Page dimensions must be positive" }
        val scale = min(pageWidthPt / imageWidth.toFloat(), pageHeightPt / imageHeight.toFloat())
        var drawW = imageWidth.toFloat() * scale
        var drawH = imageHeight.toFloat() * scale
        var drawX = (pageWidthPt - drawW) * 0.5f
        var drawY = (pageHeightPt - drawH) * 0.5f

        // Snap sub-0.01pt rounding drift to exact page bounds for clean full-bleed matrices.
        if (abs(drawW - pageWidthPt) < 0.01f) {
            drawW = pageWidthPt
            drawX = 0f
        }
        if (abs(drawH - pageHeightPt) < 0.01f) {
            drawH = pageHeightPt
            drawY = 0f
        }
        return PdfDrawRect(x = drawX, y = drawY, width = drawW, height = drawH)
    }
}

/**
 * All five PDF 1.7 (ISO 32000-1) page image payload representations supported by [StreamingPdfWriter].
 */
sealed class PdfPagePayload {
    abstract val pageWidthPt: Float
    abstract val pageHeightPt: Float

    /**
     * Zero-copy JPEG passthrough via `/DCTDecode`.
     */
    data class JpegPage(
        val jpegBytes: ByteArray,
        val pixelWidth: Int,
        val pixelHeight: Int,
        val colorSpace: PdfColorSpace = PdfColorSpace.DeviceRGB,
        override val pageWidthPt: Float,
        override val pageHeightPt: Float,
    ) : PdfPagePayload() {
        init {
            require(jpegBytes.isNotEmpty()) { "jpegBytes must not be empty" }
            require(pixelWidth > 0 && pixelHeight > 0) { "Invalid JPEG dimensions ${pixelWidth}x${pixelHeight}" }
            require(pageWidthPt > 0f && pageHeightPt > 0f) { "Invalid page dimensions ${pageWidthPt}x${pageHeightPt}" }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is JpegPage) return false
            return pixelWidth == other.pixelWidth &&
                pixelHeight == other.pixelHeight &&
                colorSpace == other.colorSpace &&
                pageWidthPt == other.pageWidthPt &&
                pageHeightPt == other.pageHeightPt &&
                jpegBytes.contentEquals(other.jpegBytes)
        }

        override fun hashCode(): Int {
            var result = jpegBytes.contentHashCode()
            result = 31 * result + pixelWidth
            result = 31 * result + pixelHeight
            result = 31 * result + colorSpace.hashCode()
            result = 31 * result + pageWidthPt.hashCode()
            result = 31 * result + pageHeightPt.hashCode()
            return result
        }
    }

    /**
     * Lossless RGB (`components = 3`) or Grayscale (`components = 1`) encoded with
     * PNG Paeth row predictor (`/Predictor 15`) + zlib `/FlateDecode`.
     * May carry [precompressedFlateBytes] directly to avoid redundant re-compression
     * across estimation, caching, and final PDF streaming.
     */
    data class FlateLosslessPage(
        val rgbOrGrayBytes: ByteArray,
        val pixelWidth: Int,
        val pixelHeight: Int,
        val components: Int = 3,
        override val pageWidthPt: Float,
        override val pageHeightPt: Float,
        val precompressedFlateBytes: ByteArray? = null,
    ) : PdfPagePayload() {
        init {
            require(components == 1 || components == 3) { "components must be 1 (Gray) or 3 (RGB), got $components" }
            require(pixelWidth > 0 && pixelHeight > 0) { "Invalid Flate dimensions ${pixelWidth}x${pixelHeight}" }
            if (precompressedFlateBytes != null) {
                require(precompressedFlateBytes.isNotEmpty()) { "precompressedFlateBytes must not be empty" }
            } else {
                val expectedSize = pixelWidth.toLong() * pixelHeight.toLong() * components.toLong()
                require(rgbOrGrayBytes.size.toLong() == expectedSize) {
                    "Expected $expectedSize bytes for ${pixelWidth}x${pixelHeight}x$components, got ${rgbOrGrayBytes.size}"
                }
            }
            require(pageWidthPt > 0f && pageHeightPt > 0f) { "Invalid page dimensions ${pageWidthPt}x${pageHeightPt}" }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FlateLosslessPage) return false
            val preEq = if (precompressedFlateBytes != null) {
                other.precompressedFlateBytes != null &&
                    precompressedFlateBytes.contentEquals(other.precompressedFlateBytes)
            } else {
                other.precompressedFlateBytes == null
            }
            return pixelWidth == other.pixelWidth &&
                pixelHeight == other.pixelHeight &&
                components == other.components &&
                pageWidthPt == other.pageWidthPt &&
                pageHeightPt == other.pageHeightPt &&
                rgbOrGrayBytes.contentEquals(other.rgbOrGrayBytes) &&
                preEq
        }

        override fun hashCode(): Int {
            var result = rgbOrGrayBytes.contentHashCode()
            result = 31 * result + pixelWidth
            result = 31 * result + pixelHeight
            result = 31 * result + components
            result = 31 * result + pageWidthPt.hashCode()
            result = 31 * result + pageHeightPt.hashCode()
            result = 31 * result + (precompressedFlateBytes?.contentHashCode() ?: 0)
            return result
        }
    }

    /**
     * 1-bit bi-level archival scan via `/CCITTFaxDecode` (Group 4, `/K -1`).
     */
    data class CcittG4BilevelPage(
        val g4Bytes: ByteArray,
        val pixelWidth: Int,
        val pixelHeight: Int,
        override val pageWidthPt: Float,
        override val pageHeightPt: Float,
    ) : PdfPagePayload() {
        init {
            require(g4Bytes.isNotEmpty()) { "g4Bytes must not be empty" }
            require(pixelWidth > 0 && pixelHeight > 0) { "Invalid CCITT dimensions ${pixelWidth}x${pixelHeight}" }
            require(pageWidthPt > 0f && pageHeightPt > 0f) { "Invalid page dimensions ${pageWidthPt}x${pageHeightPt}" }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CcittG4BilevelPage) return false
            return pixelWidth == other.pixelWidth &&
                pixelHeight == other.pixelHeight &&
                pageWidthPt == other.pageWidthPt &&
                pageHeightPt == other.pageHeightPt &&
                g4Bytes.contentEquals(other.g4Bytes)
        }

        override fun hashCode(): Int {
            var result = g4Bytes.contentHashCode()
            result = 31 * result + pixelWidth
            result = 31 * result + pixelHeight
            result = 31 * result + pageWidthPt.hashCode()
            result = 31 * result + pageHeightPt.hashCode()
            return result
        }
    }

    /**
     * 2-Layer MRC: Smooth background JPEG (`/DCTDecode`) + crisp 300 DPI black
     * `/ImageMask true` (`/CCITTFaxDecode`) stencil painted directly on top (ISO 32000-1 §8.9.6.2).
     */
    data class Mrc2LayerPage(
        val bgJpegBytes: ByteArray,
        val bgWidth: Int,
        val bgHeight: Int,
        val maskG4Bytes: ByteArray,
        val maskWidth: Int,
        val maskHeight: Int,
        override val pageWidthPt: Float,
        override val pageHeightPt: Float,
    ) : PdfPagePayload() {
        init {
            require(bgJpegBytes.isNotEmpty()) { "bgJpegBytes must not be empty" }
            require(maskG4Bytes.isNotEmpty()) { "maskG4Bytes must not be empty" }
            require(bgWidth > 0 && bgHeight > 0) { "Invalid bg dimensions ${bgWidth}x${bgHeight}" }
            require(maskWidth > 0 && maskHeight > 0) { "Invalid mask dimensions ${maskWidth}x${maskHeight}" }
            require(pageWidthPt > 0f && pageHeightPt > 0f) { "Invalid page dimensions ${pageWidthPt}x${pageHeightPt}" }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Mrc2LayerPage) return false
            return bgWidth == other.bgWidth &&
                bgHeight == other.bgHeight &&
                maskWidth == other.maskWidth &&
                maskHeight == other.maskHeight &&
                pageWidthPt == other.pageWidthPt &&
                pageHeightPt == other.pageHeightPt &&
                bgJpegBytes.contentEquals(other.bgJpegBytes) &&
                maskG4Bytes.contentEquals(other.maskG4Bytes)
        }

        override fun hashCode(): Int {
            var result = bgJpegBytes.contentHashCode()
            result = 31 * result + bgWidth
            result = 31 * result + bgHeight
            result = 31 * result + maskG4Bytes.contentHashCode()
            result = 31 * result + maskWidth
            result = 31 * result + maskHeight
            result = 31 * result + pageWidthPt.hashCode()
            result = 31 * result + pageHeightPt.hashCode()
            return result
        }
    }

    /**
     * 3-Layer MRC (ISO 32000-1 §8.9.6.3): Background `/DCTDecode` + Foreground `/DCTDecode`
     * carrying explicit `/Mask <MaskObjRef>` pointing to a 300 DPI 1-bit `/ImageMask true`
     * `/CCITTFaxDecode` XObject.
     */
    data class Mrc3LayerPage(
        val bgJpegBytes: ByteArray,
        val bgWidth: Int,
        val bgHeight: Int,
        val fgJpegBytes: ByteArray,
        val fgWidth: Int,
        val fgHeight: Int,
        val maskG4Bytes: ByteArray,
        val maskWidth: Int,
        val maskHeight: Int,
        override val pageWidthPt: Float,
        override val pageHeightPt: Float,
    ) : PdfPagePayload() {
        init {
            require(bgJpegBytes.isNotEmpty()) { "bgJpegBytes must not be empty" }
            require(fgJpegBytes.isNotEmpty()) { "fgJpegBytes must not be empty" }
            require(maskG4Bytes.isNotEmpty()) { "maskG4Bytes must not be empty" }
            require(bgWidth > 0 && bgHeight > 0) { "Invalid bg dimensions ${bgWidth}x${bgHeight}" }
            require(fgWidth > 0 && fgHeight > 0) { "Invalid fg dimensions ${fgWidth}x${fgHeight}" }
            require(maskWidth > 0 && maskHeight > 0) { "Invalid mask dimensions ${maskWidth}x${maskHeight}" }
            require(pageWidthPt > 0f && pageHeightPt > 0f) { "Invalid page dimensions ${pageWidthPt}x${pageHeightPt}" }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Mrc3LayerPage) return false
            return bgWidth == other.bgWidth &&
                bgHeight == other.bgHeight &&
                fgWidth == other.fgWidth &&
                fgHeight == other.fgHeight &&
                maskWidth == other.maskWidth &&
                maskHeight == other.maskHeight &&
                pageWidthPt == other.pageWidthPt &&
                pageHeightPt == other.pageHeightPt &&
                bgJpegBytes.contentEquals(other.bgJpegBytes) &&
                fgJpegBytes.contentEquals(other.fgJpegBytes) &&
                maskG4Bytes.contentEquals(other.maskG4Bytes)
        }

        override fun hashCode(): Int {
            var result = bgJpegBytes.contentHashCode()
            result = 31 * result + bgWidth
            result = 31 * result + bgHeight
            result = 31 * result + fgJpegBytes.contentHashCode()
            result = 31 * result + fgWidth
            result = 31 * result + fgHeight
            result = 31 * result + maskG4Bytes.contentHashCode()
            result = 31 * result + maskWidth
            result = 31 * result + maskHeight
            result = 31 * result + pageWidthPt.hashCode()
            result = 31 * result + pageHeightPt.hashCode()
            return result
        }
    }
}

data class PdfWriteResult(
    val pageCount: Int,
    val totalBytes: Long,
    val objectCount: Int,
)

/**
 * Zero-dependency, O(1)-RAM PDF 1.7 (ISO 32000-1) streaming writer.
 *
 * Each page's XObjects and content streams are flushed immediately to [outputStream].
 * Only a compact primitive `Long` offset table (~24-40 bytes per page) and a balanced
 * 2-level `/Pages` tree index are retained in memory, allowing 1,000-5,000+ page PDFs
 * to be emitted in <5 MB heap with zero arbitrary page limit.
 */
class StreamingPdfWriter(
    outputStream: OutputStream,
    private val title: String = "YAPS Document",
    private val producer: String = DEFAULT_PRODUCER,
    private val creator: String = DEFAULT_CREATOR,
    private val creationDate: ZonedDateTime = ZonedDateTime.now(ZoneOffset.UTC),
    bufferSize: Int = DEFAULT_BUFFER_SIZE,
) : Closeable {

    private val out = CountingBufferedOutputStream(outputStream, bufferSize)

    // Object ID 0 = free head; 1 = Catalog; 2 = Root Pages; 3 = Info; 4+ = dynamic objects.
    private val offsets = LongList(initialCapacity = 256)
    private val groupNodeIds = IntList(initialCapacity = 32)
    private val currentGroupPages = IntArray(PAGES_PER_GROUP)
    private var currentGroupSize = 0
    private var currentGroupObjId = -1

    private var _pageCount = 0
    private var headerWritten = false
    private var finished = false
    private var closed = false

    val pageCount: Int get() = _pageCount
    val bytesWritten: Long get() = out.bytesWritten

    init {
        // Reserve slots 0..3 upfront.
        offsets.add(0L) // obj 0 (unused slot, written as free entry 0000000000 65535 f)
        offsets.add(-1L) // obj 1: Catalog
        offsets.add(-1L) // obj 2: Root /Pages
        offsets.add(-1L) // obj 3: /Info
        writeHeaderAndFixedObjects()
    }

    private fun writeHeaderAndFixedObjects() {
        // PDF 1.7 header + binary comment bytes (>127) per ISO 32000-1 §7.5.2.
        out.writeAscii("%PDF-1.7\n%")
        out.write(BINARY_COMMENT_BYTES)
        out.write('\n'.code)

        // Object 1: Document Catalog
        beginObject(OBJ_CATALOG)
        out.writeAscii("<< /Type /Catalog /Pages $OBJ_ROOT_PAGES 0 R >>\n")
        endObject()

        // Object 3: Document Info dictionary
        val pdfDate = PDF_DATE_FORMATTER.format(creationDate.withZoneSameInstant(ZoneOffset.UTC))
        beginObject(OBJ_INFO)
        out.writeAscii(
            "<< /Title (${escapePdfString(title)}) " +
                "/Producer (${escapePdfString(producer)}) " +
                "/Creator (${escapePdfString(creator)}) " +
                "/CreationDate (D:$pdfDate) >>\n",
        )
        endObject()

        headerWritten = true
    }

    /**
     * Streams a single [PdfPagePayload] directly to the underlying output stream.
     * The caller may release references to [payload] immediately upon return.
     */
    fun addPage(payload: PdfPagePayload) {
        check(!finished && !closed) { "Cannot add pages after finish() or close()" }
        ensureActivePageGroup()

        val parentId = currentGroupObjId
        val pageObjId = when (payload) {
            is PdfPagePayload.JpegPage -> writeJpegPage(payload, parentId)
            is PdfPagePayload.FlateLosslessPage -> writeFlateLosslessPage(payload, parentId)
            is PdfPagePayload.CcittG4BilevelPage -> writeCcittG4Page(payload, parentId)
            is PdfPagePayload.Mrc2LayerPage -> writeMrc2LayerPage(payload, parentId)
            is PdfPagePayload.Mrc3LayerPage -> writeMrc3LayerPage(payload, parentId)
        }

        currentGroupPages[currentGroupSize++] = pageObjId
        _pageCount++

        if (currentGroupSize == PAGES_PER_GROUP) {
            flushCurrentPageGroup()
        }
    }

    /**
     * Writes the `/Pages` tree, cross-reference table (`xref`), trailer, and `%%EOF`,
     * flushing all buffered bytes. Safe to call once; subsequent calls return the cached result.
     */
    fun finish(): PdfWriteResult {
        if (finished) {
            return PdfWriteResult(
                pageCount = _pageCount,
                totalBytes = out.bytesWritten,
                objectCount = offsets.size - 1,
            )
        }
        check(!closed) { "Writer is already closed" }

        if (currentGroupSize > 0) {
            flushCurrentPageGroup()
        }

        // Write Object 2: Root /Pages node referencing all group /Pages nodes.
        beginObject(OBJ_ROOT_PAGES)
        out.writeAscii("<< /Type /Pages /Kids [")
        for (i in 0 until groupNodeIds.size) {
            if (i > 0) out.write(' '.code)
            out.writeAscii("${groupNodeIds[i]} 0 R")
        }
        out.writeAscii("] /Count $_pageCount >>\n")
        endObject()

        val totalEntries = offsets.size
        // Sanity check: every object ID 1..totalEntries-1 was written.
        for (id in 1 until totalEntries) {
            check(offsets[id] >= 0L) { "Internal PDF error: reserved object $id was never emitted" }
        }

        val xrefOffset = out.bytesWritten
        out.writeAscii("xref\n")
        out.writeAscii("0 $totalEntries\n")
        // Entry 0: exact 20 bytes ("0000000000 65535 f \n")
        out.writeAscii("0000000000 65535 f \n")
        for (id in 1 until totalEntries) {
            out.writeXrefEntry(offsets[id])
        }

        out.writeAscii(
            "trailer\n" +
                "<< /Size $totalEntries /Root $OBJ_CATALOG 0 R /Info $OBJ_INFO 0 R >>\n" +
                "startxref\n" +
                "$xrefOffset\n" +
                "%%EOF\n",
        )
        out.flush()
        finished = true

        return PdfWriteResult(
            pageCount = _pageCount,
            totalBytes = out.bytesWritten,
            objectCount = totalEntries - 1,
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        out.close()
    }

    private fun writeJpegPage(page: PdfPagePayload.JpegPage, parentId: Int): Int {
        val imgId = allocateObjectId()
        writeStreamObject(
            objId = imgId,
            dict = "<< /Type /XObject /Subtype /Image " +
                "/Width ${page.pixelWidth} /Height ${page.pixelHeight} " +
                "/ColorSpace ${page.colorSpace.pdfName} /BitsPerComponent 8 " +
                "/Filter /DCTDecode /Length ${page.jpegBytes.size} >>",
            data = page.jpegBytes,
        )

        val rect = PdfPageSizing.computeAspectFitRect(
            imageWidth = page.pixelWidth,
            imageHeight = page.pixelHeight,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
        )
        val content = "q\n${formatDrawMatrix(rect)}\n/Im0 Do\nQ\n"
        val contentId = writeContentStream(content)

        return writePageObject(
            parentId = parentId,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
            xObjectDict = "/Im0 $imgId 0 R",
            contentId = contentId,
        )
    }

    private fun writeFlateLosslessPage(page: PdfPagePayload.FlateLosslessPage, parentId: Int): Int {
        val compressed = page.precompressedFlateBytes ?: encodeFlatePaeth(
            rgbOrGrayBytes = page.rgbOrGrayBytes,
            pixelWidth = page.pixelWidth,
            pixelHeight = page.pixelHeight,
            components = page.components,
        )
        val colorSpace = if (page.components == 1) PdfColorSpace.DeviceGray else PdfColorSpace.DeviceRGB
        val imgId = allocateObjectId()
        writeStreamObject(
            objId = imgId,
            dict = "<< /Type /XObject /Subtype /Image " +
                "/Width ${page.pixelWidth} /Height ${page.pixelHeight} " +
                "/ColorSpace ${colorSpace.pdfName} /BitsPerComponent 8 " +
                "/Filter /FlateDecode " +
                "/DecodeParms << /Predictor 15 /Colors ${page.components} /BitsPerComponent 8 /Columns ${page.pixelWidth} >> " +
                "/Length ${compressed.size} >>",
            data = compressed,
        )

        val rect = PdfPageSizing.computeAspectFitRect(
            imageWidth = page.pixelWidth,
            imageHeight = page.pixelHeight,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
        )
        val content = "q\n${formatDrawMatrix(rect)}\n/Im0 Do\nQ\n"
        val contentId = writeContentStream(content)

        return writePageObject(
            parentId = parentId,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
            xObjectDict = "/Im0 $imgId 0 R",
            contentId = contentId,
        )
    }

    private fun writeCcittG4Page(page: PdfPagePayload.CcittG4BilevelPage, parentId: Int): Int {
        val imgId = allocateObjectId()
        writeStreamObject(
            objId = imgId,
            dict = "<< /Type /XObject /Subtype /Image " +
                "/Width ${page.pixelWidth} /Height ${page.pixelHeight} " +
                "/ColorSpace /DeviceGray /BitsPerComponent 1 " +
                "/Filter /CCITTFaxDecode " +
                "/DecodeParms << /K -1 /Columns ${page.pixelWidth} /Rows ${page.pixelHeight} /EndOfBlock false /BlackIs1 false >> " +
                "/Length ${page.g4Bytes.size} >>",
            data = page.g4Bytes,
        )

        val rect = PdfPageSizing.computeAspectFitRect(
            imageWidth = page.pixelWidth,
            imageHeight = page.pixelHeight,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
        )
        val content = "q\n${formatDrawMatrix(rect)}\n/Im0 Do\nQ\n"
        val contentId = writeContentStream(content)

        return writePageObject(
            parentId = parentId,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
            xObjectDict = "/Im0 $imgId 0 R",
            contentId = contentId,
        )
    }

    private fun writeMrc2LayerPage(page: PdfPagePayload.Mrc2LayerPage, parentId: Int): Int {
        val bgId = allocateObjectId()
        writeStreamObject(
            objId = bgId,
            dict = "<< /Type /XObject /Subtype /Image " +
                "/Width ${page.bgWidth} /Height ${page.bgHeight} " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                "/Filter /DCTDecode /Length ${page.bgJpegBytes.size} >>",
            data = page.bgJpegBytes,
        )

        // ISO 32000-1 §8.9.6.2 Stencil Mask (/ImageMask true; /ColorSpace MUST NOT be specified).
        val maskId = allocateObjectId()
        writeStreamObject(
            objId = maskId,
            dict = "<< /Type /XObject /Subtype /Image " +
                "/Width ${page.maskWidth} /Height ${page.maskHeight} " +
                "/ImageMask true /BitsPerComponent 1 " +
                "/Filter /CCITTFaxDecode " +
                "/DecodeParms << /K -1 /Columns ${page.maskWidth} /Rows ${page.maskHeight} /EndOfBlock false /BlackIs1 false >> " +
                "/Length ${page.maskG4Bytes.size} >>",
            data = page.maskG4Bytes,
        )

        val rect = PdfPageSizing.computeAspectFitRect(
            imageWidth = page.maskWidth,
            imageHeight = page.maskHeight,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
        )
        // Paint smooth background JPEG, then crisp black 1-bit stencil directly on top.
        val content = "q\n${formatDrawMatrix(rect)}\n/Bg Do\n0 g\n/Mask Do\nQ\n"
        val contentId = writeContentStream(content)

        return writePageObject(
            parentId = parentId,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
            xObjectDict = "/Bg $bgId 0 R /Mask $maskId 0 R",
            contentId = contentId,
        )
    }

    private fun writeMrc3LayerPage(page: PdfPagePayload.Mrc3LayerPage, parentId: Int): Int {
        val bgId = allocateObjectId()
        writeStreamObject(
            objId = bgId,
            dict = "<< /Type /XObject /Subtype /Image " +
                "/Width ${page.bgWidth} /Height ${page.bgHeight} " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                "/Filter /DCTDecode /Length ${page.bgJpegBytes.size} >>",
            data = page.bgJpegBytes,
        )

        // ISO 32000-1 §8.9.6.3 Explicit Mask XObject referenced by Foreground /Mask entry.
        val maskId = allocateObjectId()
        writeStreamObject(
            objId = maskId,
            dict = "<< /Type /XObject /Subtype /Image " +
                "/Width ${page.maskWidth} /Height ${page.maskHeight} " +
                "/ImageMask true /BitsPerComponent 1 " +
                "/Filter /CCITTFaxDecode " +
                "/DecodeParms << /K -1 /Columns ${page.maskWidth} /Rows ${page.maskHeight} /EndOfBlock false /BlackIs1 false >> " +
                "/Length ${page.maskG4Bytes.size} >>",
            data = page.maskG4Bytes,
        )

        val fgId = allocateObjectId()
        writeStreamObject(
            objId = fgId,
            dict = "<< /Type /XObject /Subtype /Image " +
                "/Width ${page.fgWidth} /Height ${page.fgHeight} " +
                "/ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                "/Filter /DCTDecode " +
                "/Mask $maskId 0 R " +
                "/Length ${page.fgJpegBytes.size} >>",
            data = page.fgJpegBytes,
        )

        val rect = PdfPageSizing.computeAspectFitRect(
            imageWidth = page.maskWidth,
            imageHeight = page.maskHeight,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
        )
        val content = "q\n${formatDrawMatrix(rect)}\n/Bg Do\n/Fg Do\nQ\n"
        val contentId = writeContentStream(content)

        return writePageObject(
            parentId = parentId,
            pageWidthPt = page.pageWidthPt,
            pageHeightPt = page.pageHeightPt,
            xObjectDict = "/Bg $bgId 0 R /Fg $fgId 0 R",
            contentId = contentId,
        )
    }

    private fun writeContentStream(commands: String): Int {
        val bytes = commands.toByteArray(StandardCharsets.ISO_8859_1)
        val contentId = allocateObjectId()
        writeStreamObject(
            objId = contentId,
            dict = "<< /Length ${bytes.size} >>",
            data = bytes,
        )
        return contentId
    }

    private fun writePageObject(
        parentId: Int,
        pageWidthPt: Float,
        pageHeightPt: Float,
        xObjectDict: String,
        contentId: Int,
    ): Int {
        val pageId = allocateObjectId()
        beginObject(pageId)
        out.writeAscii(
            "<< /Type /Page /Parent $parentId 0 R " +
                "/MediaBox [0 0 ${formatPdfNumber(pageWidthPt)} ${formatPdfNumber(pageHeightPt)}] " +
                "/Resources << /XObject << $xObjectDict >> >> " +
                "/Contents $contentId 0 R >>\n",
        )
        endObject()
        return pageId
    }

    private fun writeStreamObject(objId: Int, dict: String, data: ByteArray) {
        beginObject(objId)
        out.writeAscii(dict)
        out.writeAscii("\nstream\n")
        out.write(data)
        out.writeAscii("\nendstream\n")
        endObject()
    }

    private fun ensureActivePageGroup() {
        if (currentGroupObjId == -1) {
            currentGroupObjId = allocateObjectId()
            currentGroupSize = 0
        }
    }

    private fun flushCurrentPageGroup() {
        val groupId = currentGroupObjId
        check(groupId != -1)
        beginObject(groupId)
        out.writeAscii("<< /Type /Pages /Parent $OBJ_ROOT_PAGES 0 R /Kids [")
        for (i in 0 until currentGroupSize) {
            if (i > 0) out.write(' '.code)
            out.writeAscii("${currentGroupPages[i]} 0 R")
        }
        out.writeAscii("] /Count $currentGroupSize >>\n")
        endObject()
        groupNodeIds.add(groupId)
        currentGroupObjId = -1
        currentGroupSize = 0
    }

    private fun allocateObjectId(): Int {
        val id = offsets.size
        offsets.add(-1L)
        return id
    }

    private fun beginObject(objId: Int) {
        offsets[objId] = out.bytesWritten
        out.writeAscii("$objId 0 obj\n")
    }

    private fun endObject() {
        out.writeAscii("endobj\n")
    }

    companion object {
        private const val OBJ_CATALOG = 1
        private const val OBJ_ROOT_PAGES = 2
        private const val OBJ_INFO = 3
        private const val PAGES_PER_GROUP = 64
        private const val DEFAULT_BUFFER_SIZE = 64 * 1024

        const val DEFAULT_PRODUCER = "YAPS PDF 1.7 Streaming Engine"
        const val DEFAULT_CREATOR = "YAPS"

        private val BINARY_COMMENT_BYTES = byteArrayOf(
            0xE2.toByte(),
            0xE3.toByte(),
            0xCF.toByte(),
            0xD3.toByte(),
        )

        private val PDF_DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'", Locale.US)

        /**
         * Encodes raw interleaved RGB (`components = 3`) or Grayscale (`components = 1`) pixels
         * using PNG Paeth row prediction (filter tag `4` per scanline, matching PDF `/Predictor 15`)
         * followed by zlib `Deflater` (default level 5 for 5-10x faster compression at near-optimal ratio).
         */
        @JvmOverloads
        fun encodeFlatePaeth(
            rgbOrGrayBytes: ByteArray,
            pixelWidth: Int,
            pixelHeight: Int,
            components: Int,
            compressionLevel: Int = DEFAULT_FLATE_COMPRESSION_LEVEL,
        ): ByteArray {
            require(components == 1 || components == 3) { "components must be 1 or 3" }
            val rowStride = pixelWidth * components
            require(rgbOrGrayBytes.size.toLong() == rowStride.toLong() * pixelHeight.toLong()) {
                "Input buffer length mismatch"
            }

            val baos = ByteArrayOutputStream(max(256, rgbOrGrayBytes.size / 4))
            val deflater = Deflater(compressionLevel.coerceIn(0, 9))
            try {
                val deflaterOut = DeflaterOutputStream(baos, deflater, 32 * 1024)
                val filteredRow = ByteArray(1 + rowStride)
                filteredRow[0] = PNG_FILTER_PAETH

                if (pixelHeight > 0) {
                    // Row 0: prev row is zero, so Paeth(a, 0, 0) == a
                    var x = 0
                    while (x < components && x < rowStride) {
                        filteredRow[1 + x] = rgbOrGrayBytes[x]
                        x++
                    }
                    while (x < rowStride) {
                        val raw = rgbOrGrayBytes[x].toInt() and 0xFF
                        val a = rgbOrGrayBytes[x - components].toInt() and 0xFF
                        filteredRow[1 + x] = ((raw - a) and 0xFF).toByte()
                        x++
                    }
                    deflaterOut.write(filteredRow)
                }

                for (y in 1 until pixelHeight) {
                    val currRow = y * rowStride
                    val prevRow = (y - 1) * rowStride
                    var x = 0
                    while (x < components && x < rowStride) {
                        val raw = rgbOrGrayBytes[currRow + x].toInt() and 0xFF
                        val b = rgbOrGrayBytes[prevRow + x].toInt() and 0xFF
                        filteredRow[1 + x] = ((raw - b) and 0xFF).toByte()
                        x++
                    }
                    while (x < rowStride) {
                        val raw = rgbOrGrayBytes[currRow + x].toInt() and 0xFF
                        val a = rgbOrGrayBytes[currRow + x - components].toInt() and 0xFF
                        val b = rgbOrGrayBytes[prevRow + x].toInt() and 0xFF
                        val c = rgbOrGrayBytes[prevRow + x - components].toInt() and 0xFF
                        val p = a + b - c
                        val pa = abs(p - a)
                        val pb = abs(p - b)
                        val pc = abs(p - c)
                        val pred = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                        filteredRow[1 + x] = ((raw - pred) and 0xFF).toByte()
                        x++
                    }
                    deflaterOut.write(filteredRow)
                }
                deflaterOut.finish()
            } finally {
                deflater.end()
            }
            return baos.toByteArray()
        }

        /**
         * Estimates exact PDF byte contribution of a single [PdfPagePayload] (stream payload +
         * PDF object dictionary/content/xref overhead).
         */
        fun measurePayloadPdfBytes(payload: PdfPagePayload): Long {
            return when (payload) {
                is PdfPagePayload.JpegPage -> payload.jpegBytes.size.toLong() + 420L
                is PdfPagePayload.FlateLosslessPage -> {
                    val compressedSize = payload.precompressedFlateBytes?.size?.toLong()
                        ?: encodeFlatePaeth(
                            payload.rgbOrGrayBytes,
                            payload.pixelWidth,
                            payload.pixelHeight,
                            payload.components,
                        ).size.toLong()
                    compressedSize + 500L
                }
                is PdfPagePayload.CcittG4BilevelPage -> payload.g4Bytes.size.toLong() + 480L
                is PdfPagePayload.Mrc2LayerPage -> {
                    payload.bgJpegBytes.size.toLong() + payload.maskG4Bytes.size.toLong() + 720L
                }
                is PdfPagePayload.Mrc3LayerPage -> {
                    payload.bgJpegBytes.size.toLong() +
                        payload.fgJpegBytes.size.toLong() +
                        payload.maskG4Bytes.size.toLong() + 940L
                }
            }
        }

        internal fun paethPredictor(a: Int, b: Int, c: Int): Int {
            val p = a + b - c
            val pa = abs(p - a)
            val pb = abs(p - b)
            val pc = abs(p - c)
            return when {
                pa <= pb && pa <= pc -> a
                pb <= pc -> b
                else -> c
            }
        }

        private const val DEFAULT_FLATE_COMPRESSION_LEVEL = 5
        private const val PNG_FILTER_PAETH: Byte = 4

        private fun formatDrawMatrix(rect: PdfDrawRect): String {
            return "${formatPdfNumber(rect.width)} 0 0 ${formatPdfNumber(rect.height)} " +
                "${formatPdfNumber(rect.x)} ${formatPdfNumber(rect.y)} cm"
        }

        internal fun formatPdfNumber(value: Float): String {
            val scaled = (value.toDouble() * 100.0).roundToLong()
            if (scaled == 0L) return "0"
            val negative = scaled < 0L
            val absScaled = abs(scaled)
            val whole = absScaled / 100L
            val frac = absScaled % 100L
            val prefix = if (negative) "-" else ""
            return when {
                frac == 0L -> "$prefix$whole"
                frac % 10L == 0L -> "$prefix$whole.${frac / 10L}"
                else -> String.format(Locale.US, "%s%d.%02d", prefix, whole, frac)
            }
        }

        internal fun escapePdfString(raw: String): String {
            val sb = StringBuilder(raw.length + 8)
            for (ch in raw) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '(' -> sb.append("\\(")
                    ')' -> sb.append("\\)")
                    '\r' -> sb.append("\\r")
                    '\n' -> sb.append("\\n")
                    else -> if (ch.code in 0x20..0x7E) sb.append(ch) else sb.append(' ')
                }
            }
            return sb.toString()
        }
    }
}

/**
 * Buffered output stream tracking exact 64-bit byte offsets without 32-bit overflow.
 */
private class CountingBufferedOutputStream(
    target: OutputStream,
    bufferSize: Int,
) : Closeable {
    private val buffered = BufferedOutputStream(target, bufferSize)
    private val xrefBuf = ByteArray(20)

    var bytesWritten: Long = 0L
        private set

    init {
        // Template: "0000000000 00000 n \n" (strictly 20 bytes per ISO 32000-1 §7.5.4)
        val template = "0000000000 00000 n \n".toByteArray(StandardCharsets.ISO_8859_1)
        System.arraycopy(template, 0, xrefBuf, 0, 20)
    }

    fun write(b: Int) {
        buffered.write(b)
        bytesWritten++
    }

    fun write(bytes: ByteArray) {
        buffered.write(bytes)
        bytesWritten += bytes.size.toLong()
    }

    fun writeAscii(text: String) {
        val len = text.length
        for (i in 0 until len) {
            buffered.write(text[i].code and 0xFF)
        }
        bytesWritten += len.toLong()
    }

    /** Zero-allocation 20-byte xref table entry emitter. */
    fun writeXrefEntry(offset: Long) {
        var v = offset
        for (i in 9 downTo 0) {
            xrefBuf[i] = ('0'.code + (v % 10L).toInt()).toByte()
            v /= 10L
        }
        buffered.write(xrefBuf, 0, 20)
        bytesWritten += 20L
    }

    fun flush() {
        buffered.flush()
    }

    override fun close() {
        buffered.close()
    }
}

/** Primitive growable `Long` array avoiding boxed `Long` allocations for 5,000+ page xref tables. */
private class LongList(initialCapacity: Int) {
    private var data = LongArray(initialCapacity.coerceAtLeast(16))
    var size: Int = 0
        private set

    fun add(value: Long) {
        if (size == data.size) {
            data = data.copyOf(data.size * 2)
        }
        data[size++] = value
    }

    operator fun get(index: Int): Long = data[index]

    operator fun set(index: Int, value: Long) {
        data[index] = value
    }
}

/** Primitive growable `Int` array for `/Pages` tree node IDs. */
private class IntList(initialCapacity: Int) {
    private var data = IntArray(initialCapacity.coerceAtLeast(16))
    var size: Int = 0
        private set

    fun add(value: Int) {
        if (size == data.size) {
            data = data.copyOf(data.size * 2)
        }
        data[size++] = value
    }

    operator fun get(index: Int): Int = data[index]
}
