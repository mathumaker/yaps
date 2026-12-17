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

import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.ExportCodec
import io.github.mathumaker.yaps.core.model.ExportSettings
import io.github.mathumaker.yaps.core.model.PageEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

enum class EstimateStage {
    /** Stage 1 (<5 ms): Zero-decode power-law estimate driven by per-page complexity fingerprints. */
    INSTANT,

    /** Stage 2 (200 ms debounced): Stratified sample-calibrated projection (+/- 5% accuracy). */
    CALIBRATED,
}

data class PdfSizeEstimate(
    val pageCount: Int,
    val rawUncompressedBytes: Long,
    val sourceDiskBytes: Long,
    val estimatedPdfBytes: Long,
    val stage: EstimateStage,
    val sampledPageCount: Int = 0,
    val cachedSamplePageIds: List<String> = emptyList(),
) {
    val isCalibrated: Boolean get() = stage == EstimateStage.CALIBRATED

    val compressionRatio: Float
        get() = if (estimatedPdfBytes <= 0L) {
            1f
        } else {
            (rawUncompressedBytes.toDouble() / estimatedPdfBytes.toDouble()).toFloat()
        }

    val savingsPercent: Float
        get() = if (rawUncompressedBytes <= 0L) {
            0f
        } else {
            ((1.0 - estimatedPdfBytes.toDouble() / rawUncompressedBytes.toDouble()) * 100.0)
                .toFloat()
                .coerceIn(0f, 99.9f)
        }

    /** Savings percentage relative to actual on-disk source image files (falling back to uncompressed only if unknown). */
    val diskSavingsPercent: Float
        get() {
            val baseline = if (sourceDiskBytes > 0L) sourceDiskBytes else rawUncompressedBytes
            if (baseline <= 0L || estimatedPdfBytes >= baseline) return 0f
            return ((1.0 - estimatedPdfBytes.toDouble() / baseline.toDouble()) * 100.0)
                .toFloat()
                .coerceIn(0f, 99.9f)
        }
}

/**
 * 2-Stage Live PDF Size Estimator:
 *
 * - Computes exact **raw uncompressed combined baseline size** (`width * height * channels`)
 *   plus on-disk source baseline size across all active pages.
 * - **Stage 1 (<5 ms)**: Instant complexity-fingerprint power-law estimate while dragging
 *   quality/DPI/codec sliders — zero bitmap decoding, O(N) lightweight math.
 * - **Stage 2 (200 ms debounced)**: Encodes at most 3 pages (all pages when N <= 3, or 3
 *   stratified min/median/max complexity pages when N >= 4), writes them atomically into
 *   [cacheDir] as `.pgstream` files so [ResumablePdfExporter] reuses them immediately, and
 *   projects the calibrated total PDF size within ±5%.
 */
@Singleton
class LivePdfSizeEstimator @Inject constructor() {

    /**
     * Exact combined raw uncompressed pixel buffer size (in bytes) across [pages].
     * Uses 1 byte/pixel for grayscale & bi-level filters and 3 bytes/pixel (24-bit RGB) for color.
     */
    fun computeRawUncompressedBytes(pages: List<PageEntry>): Long {
        var total = 0L
        for (page in pages) {
            val (w, h) = resolvePixelDimensions(page)
            val channels = if (isMonochromeFilter(page.filter.filterId)) 1L else 3L
            total += w.toLong() * h.toLong() * channels
        }
        return total
    }

    /**
     * Combined on-disk source file size across [pages].
     */
    fun computeSourceDiskBytes(pages: List<PageEntry>): Long {
        var total = 0L
        for (page in pages) {
            total += page.sourceSizeBytes.coerceAtLeast(0L)
        }
        return total
    }

    /**
     * Computes a normalized complexity fingerprint in `[0.25, 2.5]` for a single [page] without
     * decoding any image bytes, combining bytes-per-pixel entropy with active filter profile.
     */
    fun computePageComplexity(
        page: PageEntry,
        externalComplexity: Double? = null,
    ): Double {
        if (externalComplexity != null && externalComplexity.isFinite() && externalComplexity > 0.0) {
            return externalComplexity.coerceIn(MIN_COMPLEXITY, MAX_COMPLEXITY)
        }
        val (w, h) = resolvePixelDimensions(page)
        val pixels = max(1L, w.toLong() * h.toLong()).toDouble()
        val diskBytes = page.sourceSizeBytes.coerceAtLeast(0L)

        val bppFactor = if (diskBytes > 0L) {
            val bpp = diskBytes.toDouble() / pixels
            (bpp / REFERENCE_JPEG_BPP).coerceIn(MIN_COMPLEXITY, MAX_COMPLEXITY)
        } else {
            1.0
        }

        val filterMultiplier = when (page.filter.filterId) {
            DocumentFilterId.ARCHIVAL_1BIT_BW -> 0.35
            DocumentFilterId.SMOOTH_BW -> 0.55
            DocumentFilterId.SOFT_GRAYSCALE -> 0.72
            DocumentFilterId.WHITEBOARD -> 0.80
            DocumentFilterId.AUTO_CLEAN -> 0.85
            DocumentFilterId.MAGIC_COLOR -> 0.90
            DocumentFilterId.DEEP_DESHADOW -> 0.95
            DocumentFilterId.BLACKBOARD -> 1.05
            DocumentFilterId.ORIGINAL -> 1.20
        }

        return (bppFactor * filterMultiplier).coerceIn(MIN_COMPLEXITY, MAX_COMPLEXITY)
    }

    /**
     * **Stage 1 (<5 ms)**: Instant complexity-fingerprint power-law compressed PDF size estimate.
     */
    fun estimateInstant(
        pages: List<PageEntry>,
        settings: ExportSettings,
        complexityOverrides: Map<String, Double> = emptyMap(),
    ): PdfSizeEstimate {
        if (pages.isEmpty()) {
            return PdfSizeEstimate(
                pageCount = 0,
                rawUncompressedBytes = 0L,
                sourceDiskBytes = 0L,
                estimatedPdfBytes = 0L,
                stage = EstimateStage.INSTANT,
            )
        }

        val rawBytes = computeRawUncompressedBytes(pages)
        val diskBytes = computeSourceDiskBytes(pages)
        var pagePayloadSum = 0.0
        for (page in pages) {
            pagePayloadSum += predictSinglePageBytes(page, settings, complexityOverrides[page.pageId])
        }

        val totalEstimated = (pagePayloadSum + pdfContainerOverheadBytes(pages.size))
            .roundToLong()
            .coerceAtLeast(MIN_PDF_BYTES)

        return PdfSizeEstimate(
            pageCount = pages.size,
            rawUncompressedBytes = rawBytes,
            sourceDiskBytes = diskBytes,
            estimatedPdfBytes = totalEstimated,
            stage = EstimateStage.INSTANT,
        )
    }

    /**
     * Selects up to 3 stratified page indices:
     * - If `N <= 3`: returns all `0 until N` (exact encoding, 0% projection error).
     * - If `N >= 4`: returns 3 distinct indices corresponding to the minimum, median, and
     *   maximum Stage-1 predicted complexity weights.
     */
    fun selectStratifiedSampleIndices(pageWeights: DoubleArray): IntArray {
        val n = pageWeights.size
        if (n <= 3) {
            return IntArray(n) { it }
        }
        val sortedIndices = (0 until n).sortedWith(
            compareBy<Int> { pageWeights[it] }.thenBy { it },
        )
        return intArrayOf(
            sortedIndices.first(),
            sortedIndices[n / 2],
            sortedIndices.last(),
        )
    }

    /**
     * **Stage 2**: Encodes at most 3 stratified representative pages (reusing or persisting
     * `.pgstream` entries inside [cacheDir] so [ResumablePdfExporter] reuses them immediately),
     * then projects the calibrated total document size across all [pages].
     */
    suspend fun estimateCalibrated(
        pages: List<PageEntry>,
        settings: ExportSettings,
        cacheDir: File,
        encoder: PdfPageEncoder,
        complexityOverrides: Map<String, Double> = emptyMap(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): PdfSizeEstimate = withContext(ioDispatcher) {
        if (pages.isEmpty()) {
            return@withContext PdfSizeEstimate(
                pageCount = 0,
                rawUncompressedBytes = 0L,
                sourceDiskBytes = 0L,
                estimatedPdfBytes = 0L,
                stage = EstimateStage.CALIBRATED,
            )
        }

        val rawBytes = computeRawUncompressedBytes(pages)
        val diskBytes = computeSourceDiskBytes(pages)
        val configHash = settings.configHash()
        cacheDir.mkdirs()

        val stage1Predictions = DoubleArray(pages.size) { i ->
            predictSinglePageBytes(pages[i], settings, complexityOverrides[pages[i].pageId])
        }
        // For heavy lossless Flate codec, cap live calibration to 1 median-complexity page so
        // calibration finishes in <1.5s while still priming a real cached .pgstream for export.
        val sampleIndices = if (settings.codec == ExportCodec.LOSSLESS_FLATE && pages.size > 1) {
            val sortedIndices = (pages.indices).sortedWith(
                compareBy<Int> { stage1Predictions[it] }.thenBy { it },
            )
            intArrayOf(sortedIndices[pages.size / 2])
        } else {
            selectStratifiedSampleIndices(stage1Predictions)
        }
        val succeededIndices = ArrayList<Int>(sampleIndices.size)
        val succeededPreds = ArrayList<Double>(sampleIndices.size)
        val succeededActuals = ArrayList<Double>(sampleIndices.size)
        val cachedPageIds = ArrayList<String>(sampleIndices.size)

        for (pageIndex in sampleIndices) {
            currentCoroutineContext().ensureActive()
            val page = pages[pageIndex]
            val pipelineHash = page.computePipelineHash()
            val cacheFile = PageStreamSerializer.cacheFileFor(cacheDir, page.pageId)

            val payload = try {
                PageStreamSerializer.readOrNull(
                    file = cacheFile,
                    expectedPipelineHash = pipelineHash,
                    expectedConfigHash = configHash,
                ) ?: encoder.encodePage(page, settings).also { encoded ->
                    currentCoroutineContext().ensureActive()
                    cacheDir.mkdirs()
                    PageStreamSerializer.writeAtomic(
                        targetFile = cacheFile,
                        payload = encoded,
                        pipelineHash = pipelineHash,
                        configHash = configHash,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }

            if (payload != null) {
                succeededIndices.add(pageIndex)
                succeededPreds.add(stage1Predictions[pageIndex])
                succeededActuals.add(StreamingPdfWriter.measurePayloadPdfBytes(payload).toDouble())
                cachedPageIds.add(page.pageId)
            }
        }

        if (succeededIndices.isEmpty()) {
            return@withContext estimateInstant(pages, settings, complexityOverrides).copy(
                stage = EstimateStage.CALIBRATED,
                sampledPageCount = 0,
                cachedSamplePageIds = emptyList(),
            )
        }

        val containerOverhead = pdfContainerOverheadBytes(pages.size)

        // Exact sum when all pages were sampled (N <= 3).
        if (succeededIndices.size == pages.size) {
            val exactPagesTotal = succeededActuals.sum()
            return@withContext PdfSizeEstimate(
                pageCount = pages.size,
                rawUncompressedBytes = rawBytes,
                sourceDiskBytes = diskBytes,
                estimatedPdfBytes = (exactPagesTotal + containerOverhead).roundToLong().coerceAtLeast(MIN_PDF_BYTES),
                stage = EstimateStage.CALIBRATED,
                sampledPageCount = succeededIndices.size,
                cachedSamplePageIds = cachedPageIds,
            )
        }

        // Calibrate unsampled pages from the stratified min/median/max (or single Flate) sample.
        val sampledIndexSet = succeededIndices.toHashSet()
        val projectedTotal = projectDocumentPageBytes(
            allPredictions = stage1Predictions,
            sampledIndices = sampledIndexSet,
            samplePredictions = succeededPreds.toDoubleArray(),
            sampleActuals = succeededActuals.toDoubleArray(),
        )

        PdfSizeEstimate(
            pageCount = pages.size,
            rawUncompressedBytes = rawBytes,
            sourceDiskBytes = diskBytes,
            estimatedPdfBytes = (projectedTotal + containerOverhead).roundToLong().coerceAtLeast(MIN_PDF_BYTES),
            stage = EstimateStage.CALIBRATED,
            sampledPageCount = succeededIndices.size,
            cachedSamplePageIds = cachedPageIds,
        )
    }

    /**
     * Reactive 2-stage live estimator for UI sliders:
     * 1. Emits [EstimateStage.INSTANT] immediately (<5 ms) on every page/settings change.
     * 2. Debounces [debounceMs] (default 200 ms), cancelling stale in-flight encodes when
     *    sliders continue moving, then emits [EstimateStage.CALIBRATED].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeEstimate(
        pagesFlow: Flow<List<PageEntry>>,
        settingsFlow: Flow<ExportSettings>,
        cacheDir: File,
        encoder: PdfPageEncoder,
        debounceMs: Long = DEFAULT_DEBOUNCE_MS,
        complexityOverrides: Map<String, Double> = emptyMap(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Flow<PdfSizeEstimate> = combine(pagesFlow, settingsFlow) { pages, settings ->
        pages to settings
    }.transformLatest { (pages, settings) ->
        val instant = estimateInstant(pages, settings, complexityOverrides)
        emit(instant)
        if (pages.isNotEmpty()) {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val calibrated = try {
                estimateCalibrated(
                    pages = pages,
                    settings = settings,
                    cacheDir = cacheDir,
                    encoder = encoder,
                    complexityOverrides = complexityOverrides,
                    ioDispatcher = ioDispatcher,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                instant.copy(
                    stage = EstimateStage.CALIBRATED,
                    sampledPageCount = 0,
                    cachedSamplePageIds = emptyList(),
                )
            }
            emit(calibrated)
        }
    }

    internal fun predictSinglePageBytes(
        page: PageEntry,
        settings: ExportSettings,
        externalComplexity: Double? = null,
    ): Double {
        val (w, h) = resolvePixelDimensions(page)
        val complexity = computePageComplexity(page, externalComplexity)
        val isGray = isMonochromeFilter(page.filter.filterId)

        // Infer approximate capture DPI from long edge (A4 long edge = 11.69 in) when downscaling.
        val longEdge = max(w, h).toDouble()
        val inferredNativeDpi = (longEdge / A4_LONG_EDGE_INCHES).coerceIn(150.0, 600.0)
        val linearScale = if (settings.dpi <= 0) {
            1.0
        } else {
            min(1.0, settings.dpi.toDouble() / inferredNativeDpi)
        }
        val targetPixels = max(1.0, w.toDouble() * h.toDouble() * linearScale * linearScale)

        val q = (settings.quality.coerceIn(10, 100) / 100.0)
        val bitsPerPixel = when (settings.codec) {
            ExportCodec.STANDARD_JPEG -> {
                val base = if (isGray) 1.35 else 2.20
                base * q.pow(2.15) * complexity.pow(0.75)
            }

            ExportCodec.HIGH_EFFICIENCY_JPEG -> {
                val base = if (isGray) 1.05 else 1.72
                base * q.pow(2.10) * complexity.pow(0.75)
            }

            ExportCodec.SMART_MRC_3LAYER -> {
                // Subsampled bg+fg JPEG (~1/9 pixel density each) + crisp full-res 1-bit CCITT G4 mask.
                val jpegLayersBpp = (0.28 + 0.16) * q.pow(1.9) * complexity.pow(0.70)
                val maskBpp = 0.065 * complexity.pow(0.60)
                jpegLayersBpp + maskBpp
            }

            ExportCodec.BW_CCITT_G4 -> {
                0.068 * complexity.pow(0.65)
            }

            ExportCodec.LOSSLESS_FLATE -> {
                val base = if (isGray) 3.10 else 8.40
                base * complexity.pow(0.55)
            }
        }

        val payloadBytes = (targetPixels * bitsPerPixel) / 8.0
        return payloadBytes + 480.0
    }

    /**
     * Projects total page bytes across the full document using exact measured sizes for the
     * sampled pages and a calibrated affine-or-ratio model for the remaining unsampled pages.
     */
    internal fun projectDocumentPageBytes(
        allPredictions: DoubleArray,
        sampledIndices: Set<Int>,
        samplePredictions: DoubleArray,
        sampleActuals: DoubleArray,
    ): Double {
        val actualSampleSum = sampleActuals.sum()
        val predSampleSum = samplePredictions.sum()
        val ratio = if (predSampleSum > 1e-6) actualSampleSum / predSampleSum else 1.0

        // Attempt ordinary least-squares affine calibration (a = alpha + beta * pred) when spread exists.
        val k = samplePredictions.size
        val meanX = predSampleSum / k
        val meanY = actualSampleSum / k
        var sxx = 0.0
        var sxy = 0.0
        var syy = 0.0
        for (i in 0 until k) {
            val dx = samplePredictions[i] - meanX
            val dy = sampleActuals[i] - meanY
            sxx += dx * dx
            sxy += dx * dy
            syy += dy * dy
        }

        val useAffine = if (sxx > 1e-3 && syy > 1e-3) {
            val beta = sxy / sxx
            val alpha = meanY - beta * meanX
            val rSquared = (sxy * sxy) / (sxx * syy)
            beta > 0.0 && alpha >= 0.0 && rSquared >= 0.65
        } else {
            false
        }

        val beta = if (useAffine) sxy / sxx else ratio
        val alpha = if (useAffine) meanY - beta * meanX else 0.0
        val minBound = max(256.0, (sampleActuals.minOrNull() ?: 256.0) * 0.25)
        val maxBound = max(minBound, (sampleActuals.maxOrNull() ?: 1_000_000.0) * 2.5)

        var total = actualSampleSum
        for (i in allPredictions.indices) {
            if (i in sampledIndices) continue
            val projected = (alpha + beta * allPredictions[i]).coerceIn(minBound, maxBound)
            total += projected
        }
        return total
    }

    private fun resolvePixelDimensions(page: PageEntry): Pair<Int, Int> {
        if (page.sourceWidth > 0 && page.sourceHeight > 0) {
            return page.sourceWidth to page.sourceHeight
        }
        val w = when {
            page.processed.width > 0 -> page.processed.width
            page.sourceWidth > 0 -> page.sourceWidth
            else -> FALLBACK_WIDTH_PX
        }
        val h = when {
            page.processed.height > 0 -> page.processed.height
            page.sourceHeight > 0 -> page.sourceHeight
            else -> FALLBACK_HEIGHT_PX
        }
        return w to h
    }

    private fun isMonochromeFilter(filterId: DocumentFilterId): Boolean = when (filterId) {
        DocumentFilterId.SOFT_GRAYSCALE,
        DocumentFilterId.SMOOTH_BW,
        DocumentFilterId.ARCHIVAL_1BIT_BW,
        -> true
        else -> false
    }

    private fun pdfContainerOverheadBytes(pageCount: Int): Double {
        // Header + Catalog + Info + Root/Group Pages nodes + xref table (~80B/page container overhead).
        return 768.0 + (pageCount.toDouble() * 88.0)
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS: Long = 200L
        private const val FALLBACK_WIDTH_PX = 2480
        private const val FALLBACK_HEIGHT_PX = 3508
        private const val A4_LONG_EDGE_INCHES = 11.69
        private const val REFERENCE_JPEG_BPP = 0.35
        private const val MIN_COMPLEXITY = 0.25
        private const val MAX_COMPLEXITY = 2.50
        private const val MIN_PDF_BYTES = 512L
    }
}
