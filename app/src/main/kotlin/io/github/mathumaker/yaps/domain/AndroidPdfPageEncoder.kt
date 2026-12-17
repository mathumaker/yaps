package io.github.mathumaker.yaps.domain

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.cv.MrcCodecEngine
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.ExportCodec
import io.github.mathumaker.yaps.core.model.ExportSettings
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.pdf.PdfColorSpace
import io.github.mathumaker.yaps.core.pdf.PdfPageEncoder
import io.github.mathumaker.yaps.core.pdf.PdfPagePayload
import io.github.mathumaker.yaps.core.pdf.PdfPageSizing
import io.github.mathumaker.yaps.core.pdf.StreamingPdfWriter
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Wires `:core:storage` + `:core:native-cv` into `:core:pdf`'s [PdfPageEncoder] contract.
 * Renders directly in memory from source images (falling back to existing `processed/` only if
 * `source/` was cleared) at the exact target DPI without mutating `processed/` or `project.json`,
 * and encodes via Flate/Predictor-15, CCITT G4, 2/3-Layer MRC, or JPEG DCTDecode.
 */
@Singleton
class AndroidPdfPageEncoder @Inject constructor(
    private val projectRepository: ProjectRepository,
    private val orchestrator: PagePipelineOrchestrator,
    private val mrcCodecEngine: MrcCodecEngine,
) {
    fun encoderForProject(projectId: String): PdfPageEncoder = PdfPageEncoder { page, settings ->
        encodePageForProject(projectId, page, settings)
    }

    suspend fun encodePageForProject(
        projectId: String,
        page: PageEntry,
        settings: ExportSettings,
    ): PdfPagePayload = withContext(Dispatchers.Default) {
        val targetMaxDim = when {
            settings.dpi <= 0 -> 3600
            else -> ((settings.dpi / 300f) * 3508f).roundToInt().coerceIn(800, 3600)
        }
        val bitmap = orchestrator.renderBitmapFromSourceForExport(
            projectId = projectId,
            page = page,
            maxOutputDim = max(targetMaxDim, if (settings.dpi <= 0) 3508 else targetMaxDim),
        )
            ?: projectRepository.resolveReadableFile(projectId, page.sourceFile)?.let {
                BitmapDecodeUtils.decodeSubsampled(it, maxDim = targetMaxDim)
            }
            ?: error("Unable to render or decode bitmap for page ${page.pageId}")

        try {
            val pageDims = PdfPageSizing.computePagePoints(
                pixelWidth = bitmap.width,
                pixelHeight = bitmap.height,
                dpi = settings.dpi,
                pageSizeMode = settings.pageSizeMode,
            )

            val isMono = page.filter.filterId == DocumentFilterId.SOFT_GRAYSCALE ||
                page.filter.filterId == DocumentFilterId.SMOOTH_BW ||
                page.filter.filterId == DocumentFilterId.ARCHIVAL_1BIT_BW

            when (settings.codec) {
                ExportCodec.LOSSLESS_FLATE -> {
                    val components = if (isMono) 1 else 3
                    val raw = if (isMono) {
                        BitmapDecodeUtils.extractGrayBytes(bitmap)
                    } else {
                        BitmapDecodeUtils.extractRgbBytes(bitmap)
                    }
                    val precompressed = StreamingPdfWriter.encodeFlatePaeth(
                        rgbOrGrayBytes = raw,
                        pixelWidth = bitmap.width,
                        pixelHeight = bitmap.height,
                        components = components,
                        compressionLevel = 5,
                    )
                    PdfPagePayload.FlateLosslessPage(
                        rgbOrGrayBytes = ByteArray(0),
                        pixelWidth = bitmap.width,
                        pixelHeight = bitmap.height,
                        components = components,
                        pageWidthPt = pageDims.widthPt,
                        pageHeightPt = pageDims.heightPt,
                        precompressedFlateBytes = precompressed,
                    )
                }

                ExportCodec.BW_CCITT_G4 -> {
                    val packed = BitmapDecodeUtils.pack1BitBilevelMask(bitmap)
                    val g4 = mrcCodecEngine.encodeCcittGroup4(
                        packed1BitMask = packed,
                        width = bitmap.width,
                        height = bitmap.height,
                        emitEofb = true,
                    )
                    PdfPagePayload.CcittG4BilevelPage(
                        g4Bytes = g4,
                        pixelWidth = bitmap.width,
                        pixelHeight = bitmap.height,
                        pageWidthPt = pageDims.widthPt,
                        pageHeightPt = pageDims.heightPt,
                    )
                }

                ExportCodec.SMART_MRC_3LAYER -> {
                    if (page.filter.filterId == DocumentFilterId.ARCHIVAL_1BIT_BW) {
                        val packed = BitmapDecodeUtils.pack1BitBilevelMask(bitmap)
                        val g4 = mrcCodecEngine.encodeCcittGroup4(packed, bitmap.width, bitmap.height, true)
                        PdfPagePayload.CcittG4BilevelPage(
                            g4Bytes = g4,
                            pixelWidth = bitmap.width,
                            pixelHeight = bitmap.height,
                            pageWidthPt = pageDims.widthPt,
                            pageHeightPt = pageDims.heightPt,
                        )
                    } else {
                        val seg = mrcCodecEngine.segmentMrc3Layer(bitmap, downsampleFactor = 3, emitEofb = true)
                        try {
                            val bgQ = (settings.quality - 18).coerceIn(38, 72)
                            val bgBytes = BitmapDecodeUtils.compressJpegToBytes(seg.backgroundBitmap, bgQ)
                            if (seg.isMonochromeInk || seg.foregroundBitmap == null) {
                                PdfPagePayload.Mrc2LayerPage(
                                    bgJpegBytes = bgBytes,
                                    bgWidth = seg.backgroundBitmap.width,
                                    bgHeight = seg.backgroundBitmap.height,
                                    maskG4Bytes = seg.ccittG4MaskStream,
                                    maskWidth = seg.maskWidth,
                                    maskHeight = seg.maskHeight,
                                    pageWidthPt = pageDims.widthPt,
                                    pageHeightPt = pageDims.heightPt,
                                )
                            } else {
                                val fgQ = (settings.quality - 12).coerceIn(45, 78)
                                val fgBytes = BitmapDecodeUtils.compressJpegToBytes(seg.foregroundBitmap!!, fgQ)
                                PdfPagePayload.Mrc3LayerPage(
                                    bgJpegBytes = bgBytes,
                                    bgWidth = seg.backgroundBitmap.width,
                                    bgHeight = seg.backgroundBitmap.height,
                                    fgJpegBytes = fgBytes,
                                    fgWidth = seg.foregroundBitmap!!.width,
                                    fgHeight = seg.foregroundBitmap!!.height,
                                    maskG4Bytes = seg.ccittG4MaskStream,
                                    maskWidth = seg.maskWidth,
                                    maskHeight = seg.maskHeight,
                                    pageWidthPt = pageDims.widthPt,
                                    pageHeightPt = pageDims.heightPt,
                                )
                            }
                        } finally {
                            seg.recycleBitmaps()
                        }
                    }
                }

                ExportCodec.STANDARD_JPEG, ExportCodec.HIGH_EFFICIENCY_JPEG -> {
                    val effectiveQ = if (settings.codec == ExportCodec.HIGH_EFFICIENCY_JPEG) {
                        // Slightly tuned psychovisual sweet spot
                        max(35, settings.quality)
                    } else {
                        settings.quality.coerceIn(15, 98)
                    }
                    val jpeg = BitmapDecodeUtils.compressJpegToBytes(bitmap, effectiveQ)
                    PdfPagePayload.JpegPage(
                        jpegBytes = jpeg,
                        pixelWidth = bitmap.width,
                        pixelHeight = bitmap.height,
                        colorSpace = PdfColorSpace.DeviceRGB,
                        pageWidthPt = pageDims.widthPt,
                        pageHeightPt = pageDims.heightPt,
                    )
                }
            }
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
}
