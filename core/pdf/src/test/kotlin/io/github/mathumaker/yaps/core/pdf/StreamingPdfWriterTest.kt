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

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.PageSizeMode
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject
import org.apache.pdfbox.rendering.PDFRenderer
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.math.abs

class StreamingPdfWriterTest {

    @Test
    fun jpegPage_rgbAndGrayscale_validatesWithPdfBoxAndExactMediaBox() {
        val rgbJpeg = JvmAwtTestBridge.createSolidJpeg(120, 160, grayscale = false, r = 40, g = 120, b = 210)
        val grayJpeg = JvmAwtTestBridge.createSolidJpeg(100, 140, grayscale = true, r = 90, g = 90, b = 90)

        val a4 = PdfPageSizing.computePagePoints(120, 160, dpi = 200, pageSizeMode = PageSizeMode.A4)
        val letter = PdfPageSizing.computePagePoints(100, 140, dpi = 200, pageSizeMode = PageSizeMode.US_LETTER)

        val baos = ByteArrayOutputStream()
        val result = StreamingPdfWriter(baos, title = "JPEG Test (RGB & Gray)").use { writer ->
            writer.addPage(
                PdfPagePayload.JpegPage(
                    jpegBytes = rgbJpeg,
                    pixelWidth = 120,
                    pixelHeight = 160,
                    colorSpace = PdfColorSpace.DeviceRGB,
                    pageWidthPt = a4.widthPt,
                    pageHeightPt = a4.heightPt,
                ),
            )
            writer.addPage(
                PdfPagePayload.JpegPage(
                    jpegBytes = grayJpeg,
                    pixelWidth = 100,
                    pixelHeight = 140,
                    colorSpace = PdfColorSpace.DeviceGray,
                    pageWidthPt = letter.widthPt,
                    pageHeightPt = letter.heightPt,
                ),
            )
            writer.finish()
        }

        assertThat(result.pageCount).isEqualTo(2)
        assertThat(result.totalBytes).isEqualTo(baos.size().toLong())

        Loader.loadPDF(baos.toByteArray()).use { doc ->
            assertThat(doc.numberOfPages).isEqualTo(2)
            assertThat(doc.documentInformation.title).isEqualTo("JPEG Test (RGB & Gray)")

            val p0 = doc.getPage(0)
            assertThat(p0.mediaBox.width).isWithin(0.05f).of(PdfPageSizing.A4_WIDTH_PT)
            assertThat(p0.mediaBox.height).isWithin(0.05f).of(PdfPageSizing.A4_HEIGHT_PT)
            val im0 = p0.resources.getXObject(COSName.getPDFName("Im0")) as PDImageXObject
            assertThat(im0.width).isEqualTo(120)
            assertThat(im0.height).isEqualTo(160)
            assertThat(JvmAwtTestBridge.decodeXObjectImage(im0).width).isEqualTo(120)

            val p1 = doc.getPage(1)
            assertThat(p1.mediaBox.width).isWithin(0.05f).of(PdfPageSizing.US_LETTER_WIDTH_PT)
            assertThat(p1.mediaBox.height).isWithin(0.05f).of(PdfPageSizing.US_LETTER_HEIGHT_PT)
            val im1 = p1.resources.getXObject(COSName.getPDFName("Im0")) as PDImageXObject
            assertThat(im1.width).isEqualTo(100)
            assertThat(im1.height).isEqualTo(140)
            assertThat(JvmAwtTestBridge.decodeXObjectImage(im1).height).isEqualTo(140)

            assertThat(JvmAwtTestBridge.renderPdfPage(doc, 0, 72f).width).isGreaterThan(0)
            assertThat(JvmAwtTestBridge.renderPdfPage(doc, 1, 72f).width).isGreaterThan(0)
        }
    }

    @Test
    fun flateLosslessPage_rgbAndGrayscale_paethPredictor15_recoversExactPixelsInPdfBox() {
        val w = 64
        val h = 48
        val rgbBytes = ByteArray(w * h * 3)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = (y * w + x) * 3
                rgbBytes[idx] = ((x * 4 + y) and 0xFF).toByte()
                rgbBytes[idx + 1] = ((y * 5 + (x xor y)) and 0xFF).toByte()
                rgbBytes[idx + 2] = (if ((x / 8 + y / 8) % 2 == 0) 220 else 35).toByte()
            }
        }
        val grayBytes = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                grayBytes[y * w + x] = ((x * 3 + y * 5) and 0xFF).toByte()
            }
        }

        val baos = ByteArrayOutputStream()
        StreamingPdfWriter(baos).use { writer ->
            writer.addPage(
                PdfPagePayload.FlateLosslessPage(
                    rgbOrGrayBytes = rgbBytes,
                    pixelWidth = w,
                    pixelHeight = h,
                    components = 3,
                    pageWidthPt = 320f,
                    pageHeightPt = 240f,
                ),
            )
            writer.addPage(
                PdfPagePayload.FlateLosslessPage(
                    rgbOrGrayBytes = grayBytes,
                    pixelWidth = w,
                    pixelHeight = h,
                    components = 1,
                    pageWidthPt = 320f,
                    pageHeightPt = 240f,
                ),
            )
            writer.finish()
        }

        Loader.loadPDF(baos.toByteArray()).use { doc ->
            assertThat(doc.numberOfPages).isEqualTo(2)

            // Verify RGB lossless exact byte-for-byte + pixel-for-pixel round-trip through PDFBox Predictor 15!
            val p0 = doc.getPage(0)
            assertThat(p0.mediaBox.width).isWithin(0.05f).of(320f)
            assertThat(p0.mediaBox.height).isWithin(0.05f).of(240f)
            val rgbXObj = p0.resources.getXObject(COSName.getPDFName("Im0")) as PDImageXObject
            val decodeParms = rgbXObj.cosObject.getCOSDictionary(COSName.DECODE_PARMS)
            assertThat(decodeParms.getInt(COSName.PREDICTOR)).isEqualTo(15)
            assertThat(decodeParms.getInt(COSName.COLORS)).isEqualTo(3)
            assertThat(decodeParms.getInt(COSName.COLUMNS)).isEqualTo(w)

            val decodedRgbStream = rgbXObj.createInputStream().use { it.readBytes() }
            assertThat(decodedRgbStream).isEqualTo(rgbBytes)

            val decodedRgbImg = JvmAwtTestBridge.decodeXObjectImage(rgbXObj)
            assertThat(decodedRgbImg.width).isEqualTo(w)
            assertThat(decodedRgbImg.height).isEqualTo(h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val idx = (y * w + x) * 3
                    assertThat(decodedRgbImg.red(x, y)).isEqualTo(rgbBytes[idx].toInt() and 0xFF)
                    assertThat(decodedRgbImg.green(x, y)).isEqualTo(rgbBytes[idx + 1].toInt() and 0xFF)
                    assertThat(decodedRgbImg.blue(x, y)).isEqualTo(rgbBytes[idx + 2].toInt() and 0xFF)
                }
            }

            // Verify Grayscale lossless exact byte-for-byte round-trip through PDFBox Predictor 15!
            val grayXObj = doc.getPage(1).resources.getXObject(COSName.getPDFName("Im0")) as PDImageXObject
            val decodedGrayStream = grayXObj.createInputStream().use { it.readBytes() }
            assertThat(decodedGrayStream).isEqualTo(grayBytes)
        }
    }

    @Test
    fun ccittG4BilevelPage_realGroup4Stream_decodesExactPixelsInPdfBox() {
        val w = 128
        val h = 96
        val bitmap = createBilevelPattern(w, h)
        val g4Bytes = CcittG4TestEncoder.encode(bitmap, w, h)

        val baos = ByteArrayOutputStream()
        StreamingPdfWriter(baos).use { writer ->
            writer.addPage(
                PdfPagePayload.CcittG4BilevelPage(
                    g4Bytes = g4Bytes,
                    pixelWidth = w,
                    pixelHeight = h,
                    pageWidthPt = PdfPageSizing.A4_WIDTH_PT,
                    pageHeightPt = PdfPageSizing.A4_HEIGHT_PT,
                ),
            )
            writer.finish()
        }

        Loader.loadPDF(baos.toByteArray()).use { doc ->
            assertThat(doc.numberOfPages).isEqualTo(1)
            val page = doc.getPage(0)
            assertThat(page.mediaBox.width).isWithin(0.05f).of(PdfPageSizing.A4_WIDTH_PT)
            assertThat(page.mediaBox.height).isWithin(0.05f).of(PdfPageSizing.A4_HEIGHT_PT)

            val xobj = page.resources.getXObject(COSName.getPDFName("Im0")) as PDImageXObject
            val parms = xobj.cosObject.getCOSDictionary(COSName.DECODE_PARMS)
            assertThat(parms.getInt(COSName.K)).isEqualTo(-1)
            assertThat(parms.getInt(COSName.COLUMNS)).isEqualTo(w)
            assertThat(parms.getInt(COSName.ROWS)).isEqualTo(h)
            assertThat(parms.getBoolean(COSName.getPDFName("EndOfBlock"), true)).isFalse()
            assertThat(parms.getBoolean(COSName.BLACK_IS_1, true)).isFalse()

            val decoded = JvmAwtTestBridge.decodeXObjectImage(xobj)
            assertThat(decoded.width).isEqualTo(w)
            assertThat(decoded.height).isEqualTo(h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val lum = decoded.blue(x, y)
                    val expectedBlack = bitmap[y * w + x]
                    if (expectedBlack) {
                        assertThat(lum).isEqualTo(0)
                    } else {
                        assertThat(lum).isEqualTo(255)
                    }
                }
            }
        }
    }

    @Test
    fun mrc2LayerPage_backgroundJpegPlusBlackStencilMask_rendersCleanlyInPdfBox() {
        val bgJpeg = JvmAwtTestBridge.createSolidJpeg(64, 48, grayscale = false, r = 240, g = 230, b = 180)
        val maskW = 192
        val maskH = 144
        val maskBits = BooleanArray(maskW * maskH) { idx ->
            val x = idx % maskW
            val y = idx / maskW
            x in 48 until 144 && y in 36 until 108
        }
        val maskG4 = CcittG4TestEncoder.encode(maskBits, maskW, maskH)

        val baos = ByteArrayOutputStream()
        StreamingPdfWriter(baos).use { writer ->
            writer.addPage(
                PdfPagePayload.Mrc2LayerPage(
                    bgJpegBytes = bgJpeg,
                    bgWidth = 64,
                    bgHeight = 48,
                    maskG4Bytes = maskG4,
                    maskWidth = maskW,
                    maskHeight = maskH,
                    pageWidthPt = 192f,
                    pageHeightPt = 144f,
                ),
            )
            writer.finish()
        }

        Loader.loadPDF(baos.toByteArray()).use { doc ->
            assertThat(doc.numberOfPages).isEqualTo(1)
            val page = doc.getPage(0)
            assertThat(page.mediaBox.width).isWithin(0.05f).of(192f)
            assertThat(page.mediaBox.height).isWithin(0.05f).of(144f)

            val maskObj = page.resources.getXObject(COSName.getPDFName("Mask")) as PDImageXObject
            assertThat(maskObj.isStencil).isTrue()
            assertThat(maskObj.cosObject.containsKey(COSName.COLORSPACE)).isFalse()

            val rendered = JvmAwtTestBridge.renderPdfPage(doc, 0, 72f)
            // Center pixel (inside black stencil) must be near pure black.
            assertThat(rendered.red(96, 72)).isLessThan(15)
            assertThat(rendered.green(96, 72)).isLessThan(15)
            assertThat(rendered.blue(96, 72)).isLessThan(15)

            // Corner pixel (outside mask) must show warm yellow background!
            assertThat(rendered.red(10, 10)).isGreaterThan(210)
            assertThat(rendered.green(10, 10)).isGreaterThan(200)
            assertThat(rendered.blue(10, 10)).isGreaterThan(150)
        }
    }

    @Test
    fun mrc3LayerPage_explicitMaskReference_iso32000_rendersCleanlyInPdfBox() {
        val bgJpeg = JvmAwtTestBridge.createSolidJpeg(64, 48, grayscale = false, r = 245, g = 240, b = 210)
        val fgJpeg = JvmAwtTestBridge.createSolidJpeg(64, 48, grayscale = false, r = 20, g = 60, b = 220)
        val maskW = 192
        val maskH = 144
        val maskBits = BooleanArray(maskW * maskH) { idx ->
            val x = idx % maskW
            val y = idx / maskW
            x in 48 until 144 && y in 36 until 108
        }
        val maskG4 = CcittG4TestEncoder.encode(maskBits, maskW, maskH)

        val baos = ByteArrayOutputStream()
        StreamingPdfWriter(baos).use { writer ->
            writer.addPage(
                PdfPagePayload.Mrc3LayerPage(
                    bgJpegBytes = bgJpeg,
                    bgWidth = 64,
                    bgHeight = 48,
                    fgJpegBytes = fgJpeg,
                    fgWidth = 64,
                    fgHeight = 48,
                    maskG4Bytes = maskG4,
                    maskWidth = maskW,
                    maskHeight = maskH,
                    pageWidthPt = 192f,
                    pageHeightPt = 144f,
                ),
            )
            writer.finish()
        }

        Loader.loadPDF(baos.toByteArray()).use { doc ->
            assertThat(doc.numberOfPages).isEqualTo(1)
            val page = doc.getPage(0)
            val fgObj = page.resources.getXObject(COSName.getPDFName("Fg")) as PDImageXObject
            assertThat(fgObj.cosObject.containsKey(COSName.MASK)).isTrue()
            val maskStream = fgObj.cosObject.getCOSStream(COSName.MASK)
            assertThat(maskStream).isNotNull()
            assertThat(maskStream.getBoolean(COSName.IMAGE_MASK, false)).isTrue()
            assertThat(maskStream.getInt(COSName.WIDTH)).isEqualTo(maskW)
            assertThat(maskStream.getInt(COSName.HEIGHT)).isEqualTo(maskH)

            val rendered = JvmAwtTestBridge.renderPdfPage(doc, 0, 72f)
            // Center pixel (where mask == 0 / black) must show vivid blue foreground!
            assertThat(rendered.blue(96, 72)).isGreaterThan(180)
            assertThat(rendered.red(96, 72)).isLessThan(50)

            // Corner pixel (where mask == 1 / white) must show cream background!
            assertThat(rendered.red(10, 10)).isGreaterThan(215)
            assertThat(rendered.green(10, 10)).isGreaterThan(210)
        }
    }

    @Test
    fun allFiveModesCombined_inSingleMultiPagePdf_validatesCleanlyWithPdfBox() {
        val jpeg = JvmAwtTestBridge.createSolidJpeg(80, 100, grayscale = false, r = 180, g = 210, b = 240)
        val fgJpeg = JvmAwtTestBridge.createSolidJpeg(80, 100, grayscale = false, r = 180, g = 20, b = 40)
        val flateRaw = ByteArray(40 * 50 * 3) { (it * 13 and 0xFF).toByte() }
        val g4 = CcittG4TestEncoder.encode(createBilevelPattern(80, 100), 80, 100)

        val baos = ByteArrayOutputStream()
        val result = StreamingPdfWriter(baos, title = "All 5 PDF Modes").use { writer ->
            writer.addPage(PdfPagePayload.JpegPage(jpeg, 80, 100, PdfColorSpace.DeviceRGB, 595.28f, 841.89f))
            writer.addPage(PdfPagePayload.FlateLosslessPage(flateRaw, 40, 50, 3, 612f, 792f))
            writer.addPage(PdfPagePayload.CcittG4BilevelPage(g4, 80, 100, 841.89f, 595.28f))
            writer.addPage(PdfPagePayload.Mrc2LayerPage(jpeg, 80, 100, g4, 80, 100, 792f, 612f))
            writer.addPage(PdfPagePayload.Mrc3LayerPage(jpeg, 80, 100, fgJpeg, 80, 100, g4, 80, 100, 400f, 500f))
            writer.finish()
        }

        assertThat(result.pageCount).isEqualTo(5)
        Loader.loadPDF(baos.toByteArray()).use { doc ->
            assertThat(doc.numberOfPages).isEqualTo(5)
            val expectedBoxes = listOf(
                595.28f to 841.89f,
                612f to 792f,
                841.89f to 595.28f,
                792f to 612f,
                400f to 500f,
            )
            expectedBoxes.forEachIndexed { idx, (ew, eh) ->
                val box = doc.getPage(idx).mediaBox
                assertThat(abs(box.width - ew)).isLessThan(0.05f)
                assertThat(abs(box.height - eh)).isLessThan(0.05f)
                assertThat(JvmAwtTestBridge.renderPdfPage(doc, idx, 36f).width).isGreaterThan(0)
            }
        }
    }

    @Test
    fun pdfPageSizing_computesExactPointsForAllModesAndOrientations() {
        val a4Portrait = PdfPageSizing.computePagePoints(2480, 3508, 300, PageSizeMode.A4)
        assertThat(a4Portrait).isEqualTo(PdfPageDimensions(595.28f, 841.89f))

        val a4Landscape = PdfPageSizing.computePagePoints(3508, 2480, 300, PageSizeMode.A4)
        assertThat(a4Landscape).isEqualTo(PdfPageDimensions(841.89f, 595.28f))

        val letterPortrait = PdfPageSizing.computePagePoints(1700, 2200, 200, PageSizeMode.US_LETTER)
        assertThat(letterPortrait).isEqualTo(PdfPageDimensions(612f, 792f))

        val letterLandscape = PdfPageSizing.computePagePoints(2200, 1700, 200, PageSizeMode.US_LETTER)
        assertThat(letterLandscape).isEqualTo(PdfPageDimensions(792f, 612f))

        val auto200 = PdfPageSizing.computePagePoints(2000, 3000, 200, PageSizeMode.AUTO_FIT)
        assertThat(auto200.widthPt).isWithin(0.01f).of(720f)
        assertThat(auto200.heightPt).isWithin(0.01f).of(1080f)

        val autoNative = PdfPageSizing.computePagePoints(2480, 3508, 0, PageSizeMode.AUTO_FIT)
        assertThat(autoNative.widthPt).isWithin(0.2f).of(595.2f)
        assertThat(autoNative.heightPt).isWithin(0.2f).of(841.92f)
    }

    private fun createBilevelPattern(w: Int, h: Int): BooleanArray {
        return BooleanArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            (y in 12 until 28 && x in 10 until (w - 14)) ||
                (y in 44 until 60 && x in 20 until (w - 20) && (x / 8) % 2 == 0) ||
                (y in 70 until 84 && x in 16 until 64)
        }
    }
}

/**
 * Runtime reflection bridge to JDK desktop `java.awt.image.BufferedImage` and `javax.imageio.ImageIO`,
 * which are present on the JVM test runtime classpath but hidden by `android.jar` at Android library
 * unit-test compile time.
 */
internal object JvmAwtTestBridge {

    fun createSolidJpeg(
        width: Int,
        height: Int,
        grayscale: Boolean,
        r: Int,
        g: Int,
        b: Int,
    ): ByteArray {
        val biClass = Class.forName("java.awt.image.BufferedImage")
        val type = if (grayscale) {
            biClass.getField("TYPE_BYTE_GRAY").getInt(null)
        } else {
            biClass.getField("TYPE_INT_RGB").getInt(null)
        }
        val img = biClass.getConstructor(Int::class.java, Int::class.java, Int::class.java)
            .newInstance(width, height, type)
        val setRgb = biClass.getMethod("setRGB", Int::class.java, Int::class.java, Int::class.java)
        val argb = (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
        for (y in 0 until height) {
            for (x in 0 until width) {
                setRgb.invoke(img, x, y, argb)
            }
        }
        val baos = ByteArrayOutputStream()
        val renderedImageClass = Class.forName("java.awt.image.RenderedImage")
        val imageIoClass = Class.forName("javax.imageio.ImageIO")
        val writeMethod = imageIoClass.getMethod(
            "write",
            renderedImageClass,
            String::class.java,
            OutputStream::class.java,
        )
        val ok = writeMethod.invoke(null, img, "jpg", baos) as Boolean
        check(ok) { "ImageIO failed to encode JPEG" }
        return baos.toByteArray()
    }

    fun renderPdfPage(doc: PDDocument, pageIndex: Int, dpi: Float = 72f): RenderedBitmap {
        val renderer = PDFRenderer(doc)
        val renderMethod = PDFRenderer::class.java.getMethod(
            "renderImageWithDPI",
            Int::class.java,
            Float::class.java,
        )
        val bufferedImg = renderMethod.invoke(renderer, pageIndex, dpi)!!
        return RenderedBitmap(bufferedImg)
    }

    fun decodeXObjectImage(xobj: PDImageXObject): RenderedBitmap {
        val getImageMethod = PDImageXObject::class.java.getMethod("getImage")
        val bufferedImg = getImageMethod.invoke(xobj)!!
        return RenderedBitmap(bufferedImg)
    }

    class RenderedBitmap(private val bufferedImg: Any) {
        private val clazz = bufferedImg.javaClass
        val width: Int = clazz.getMethod("getWidth").invoke(bufferedImg) as Int
        val height: Int = clazz.getMethod("getHeight").invoke(bufferedImg) as Int
        private val getRgbMethod = clazz.getMethod("getRGB", Int::class.java, Int::class.java)

        fun getRgb(x: Int, y: Int): Int = getRgbMethod.invoke(bufferedImg, x, y) as Int
        fun red(x: Int, y: Int): Int = (getRgb(x, y) ushr 16) and 0xFF
        fun green(x: Int, y: Int): Int = (getRgb(x, y) ushr 8) and 0xFF
        fun blue(x: Int, y: Int): Int = getRgb(x, y) and 0xFF
    }
}

/**
 * Spec-compliant ITU-T T.6 (CCITT Group 4) bi-level encoder used exclusively in JVM unit tests
 * to generate genuine G4 streams validated by Apache PDFBox's `CCITTFaxFilter`.
 */
internal object CcittG4TestEncoder {

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var currentByte = 0
        private var bitCount = 0

        fun writeBits(code: Int, length: Int) {
            for (i in (length - 1) downTo 0) {
                currentByte = (currentByte shl 1) or ((code ushr i) and 1)
                bitCount++
                if (bitCount == 8) {
                    out.write(currentByte)
                    currentByte = 0
                    bitCount = 0
                }
            }
        }

        fun toByteArray(): ByteArray {
            if (bitCount > 0) {
                out.write(currentByte shl (8 - bitCount))
            }
            return out.toByteArray()
        }
    }

    private val WHITE_TERM = arrayOf(
        0x35 to 8, 0x07 to 6, 0x07 to 4, 0x08 to 4, 0x0B to 4, 0x0C to 4, 0x0E to 4, 0x0F to 4,
        0x13 to 5, 0x14 to 5, 0x07 to 5, 0x08 to 5, 0x08 to 6, 0x03 to 6, 0x34 to 6, 0x35 to 6,
        0x2A to 6, 0x2B to 6, 0x27 to 7, 0x0C to 7, 0x08 to 7, 0x17 to 7, 0x03 to 7, 0x04 to 7,
        0x28 to 7, 0x2B to 7, 0x13 to 7, 0x24 to 7, 0x18 to 7, 0x02 to 8, 0x03 to 8, 0x1A to 8,
        0x1B to 8, 0x12 to 8, 0x13 to 8, 0x14 to 8, 0x15 to 8, 0x16 to 8, 0x17 to 8, 0x28 to 8,
        0x29 to 8, 0x2A to 8, 0x2B to 8, 0x2C to 8, 0x2D to 8, 0x04 to 8, 0x05 to 8, 0x0A to 8,
        0x0B to 8, 0x52 to 8, 0x53 to 8, 0x54 to 8, 0x55 to 8, 0x24 to 8, 0x25 to 8, 0x58 to 8,
        0x59 to 8, 0x5A to 8, 0x5B to 8, 0x4A to 8, 0x4B to 8, 0x32 to 8, 0x33 to 8, 0x34 to 8,
    )

    private val WHITE_MAKEUP = arrayOf(
        0x1B to 5, 0x12 to 5, 0x17 to 6, 0x37 to 7, 0x36 to 8, 0x37 to 8, 0x64 to 8, 0x65 to 8,
        0x68 to 8, 0x67 to 8, 0xCC to 9, 0xCD to 9, 0xD2 to 9, 0xD3 to 9, 0xD4 to 9, 0xD5 to 9,
        0xD6 to 9, 0xD7 to 9, 0xD8 to 9, 0xD9 to 9, 0xDA to 9, 0xDB to 9, 0x98 to 9, 0x99 to 9,
        0x9A to 9, 0x18 to 6, 0x9B to 9,
    )

    private val BLACK_TERM = arrayOf(
        0x37 to 10, 0x02 to 3, 0x03 to 2, 0x02 to 2, 0x03 to 3, 0x03 to 4, 0x02 to 4, 0x03 to 5,
        0x05 to 6, 0x04 to 6, 0x04 to 7, 0x05 to 7, 0x07 to 7, 0x04 to 8, 0x07 to 8, 0x18 to 9,
        0x17 to 10, 0x18 to 10, 0x08 to 10, 0x67 to 11, 0x68 to 11, 0x6C to 11, 0x37 to 11, 0x28 to 11,
        0x17 to 11, 0x18 to 11, 0xCA to 12, 0xCB to 12, 0xCC to 12, 0xCD to 12, 0x68 to 12, 0x69 to 12,
        0x6A to 12, 0x6B to 12, 0xD2 to 12, 0xD3 to 12, 0xD4 to 12, 0xD5 to 12, 0xD6 to 12, 0xD7 to 12,
        0x6C to 12, 0x6D to 12, 0xDA to 12, 0xDB to 12, 0x54 to 12, 0x55 to 12, 0x56 to 12, 0x57 to 12,
        0x64 to 12, 0x65 to 12, 0x52 to 12, 0x53 to 12, 0x24 to 12, 0x37 to 12, 0x38 to 12, 0x27 to 12,
        0x28 to 12, 0x58 to 12, 0x59 to 12, 0x2B to 12, 0x2C to 12, 0x5A to 12, 0x66 to 12, 0x67 to 12,
    )

    private val BLACK_MAKEUP = arrayOf(
        0x0F to 10, 0xC8 to 12, 0xC9 to 12, 0x5B to 12, 0x33 to 12, 0x34 to 12, 0x35 to 12, 0x6C to 13,
        0x6D to 13, 0x4A to 13, 0x4B to 13, 0x4C to 13, 0x4D to 13, 0x72 to 13, 0x73 to 13, 0x74 to 13,
        0x75 to 13, 0x76 to 13, 0x77 to 13, 0x52 to 13, 0x53 to 13, 0x54 to 13, 0x55 to 13, 0x5A to 13,
        0x5B to 13, 0x64 to 13, 0x65 to 13,
    )

    fun encode(blackPixels: BooleanArray, width: Int, height: Int): ByteArray {
        val bw = BitWriter()
        var refLine = BooleanArray(width)

        for (y in 0 until height) {
            val curLine = BooleanArray(width) { x -> blackPixels[y * width + x] }
            var a0 = -1
            var a0Color = false

            while (a0 < width) {
                val a1 = findNextChange(curLine, width, a0, a0Color)
                val b1 = findB1(refLine, width, a0, a0Color)
                val b2 = if (b1 < width) findNextChange(refLine, width, b1, refLine[b1]) else width

                if (b2 < a1) {
                    bw.writeBits(0b0001, 4)
                    a0 = b2
                } else {
                    val diff = a1 - b1
                    if (diff in -3..3) {
                        when (diff) {
                            0 -> bw.writeBits(0b1, 1)
                            1 -> bw.writeBits(0b011, 3)
                            2 -> bw.writeBits(0b000011, 6)
                            3 -> bw.writeBits(0b0000011, 7)
                            -1 -> bw.writeBits(0b010, 3)
                            -2 -> bw.writeBits(0b000010, 6)
                            -3 -> bw.writeBits(0b0000010, 7)
                        }
                        a0 = a1
                        a0Color = !a0Color
                    } else {
                        val a0Start = if (a0 < 0) 0 else a0
                        val a2 = if (a1 < width) findNextChange(curLine, width, a1, !a0Color) else width
                        bw.writeBits(0b001, 3)
                        writeRun(bw, a1 - a0Start, isBlack = a0Color)
                        writeRun(bw, a2 - a1, isBlack = !a0Color)
                        a0 = a2
                    }
                }
            }
            refLine = curLine
        }
        return bw.toByteArray()
    }

    private fun findNextChange(line: BooleanArray, width: Int, pos: Int, currentColor: Boolean): Int {
        var i = if (pos < 0) 0 else pos + 1
        while (i < width && line[i] == currentColor) i++
        return i
    }

    private fun findB1(refLine: BooleanArray, width: Int, a0: Int, a0Color: Boolean): Int {
        val targetColor = !a0Color
        var i = if (a0 < 0) 0 else a0 + 1
        if (a0 >= 0 && i < width && refLine[i] == targetColor) {
            while (i < width && refLine[i] == targetColor) i++
        }
        while (i < width && refLine[i] != targetColor) i++
        return i
    }

    private fun writeRun(bw: BitWriter, runLength: Int, isBlack: Boolean) {
        var rem = runLength
        val makeup = if (isBlack) BLACK_MAKEUP else WHITE_MAKEUP
        val term = if (isBlack) BLACK_TERM else WHITE_TERM
        while (rem >= 64) {
            val idx = ((rem / 64) - 1).coerceAtMost(makeup.size - 1)
            val (code, len) = makeup[idx]
            bw.writeBits(code, len)
            rem -= (idx + 1) * 64
        }
        val (code, len) = term[rem]
        bw.writeBits(code, len)
    }
}
