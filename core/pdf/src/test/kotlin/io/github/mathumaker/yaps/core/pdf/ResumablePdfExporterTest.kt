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
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.ExportCodec
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportSettings
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.PageSizeMode
import io.github.mathumaker.yaps.core.model.ProcessedRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.apache.pdfbox.Loader
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class ResumablePdfExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun export1200Pages_simulatedCrashAtPage600_resumesWithoutReencodingAndParsesAll1200PagesInPdfBox() = runTest {
        val totalPages = 1200
        val crashAfterPage = 600
        val pages = List(totalPages) { index ->
            PageEntry(
                pageId = "page_${(index + 1).toString().padStart(4, '0')}",
                order = index,
                sourceFile = "src_${index + 1}.jpg",
                sourceWidth = 1600,
                sourceHeight = 2200,
                sourceSizeBytes = 240_000L,
            )
        }

        val cacheDir = tempFolder.newFolder("export_cache_1200")
        val checkpointDir = tempFolder.newFolder("checkpoints_1200")
        val outputPdf = File(tempFolder.root, "book_1200_pages.pdf")
        val checkpointStore = FileExportCheckpointStore(checkpointDir)
        val settings = ExportSettings(
            profile = ExportProfile.MEDIUM,
            dpi = 200,
            quality = 78,
            codec = ExportCodec.STANDARD_JPEG,
            pageSizeMode = PageSizeMode.A4,
        )

        // Small valid JPEG reused across pages so encoding 1,200 pages finishes in ~1-2 seconds on JVM!
        val sampleJpeg = JvmAwtTestBridge.createSolidJpeg(32, 44, grayscale = false, r = 235, g = 240, b = 245)
        val encodeCounts = ConcurrentHashMap<String, AtomicInteger>()
        val crashArmed = AtomicBoolean(true)

        val encoder = PdfPageEncoder { page, exportSettings ->
            val pageNum = page.order + 1
            if (crashArmed.get() && pageNum == crashAfterPage + 1) {
                throw IOException("Simulated process crash right after page $crashAfterPage!")
            }
            encodeCounts.computeIfAbsent(page.pageId) { AtomicInteger(0) }.incrementAndGet()
            val dims = PdfPageSizing.computePagePoints(32, 44, exportSettings.dpi, exportSettings.pageSizeMode)
            PdfPagePayload.JpegPage(
                jpegBytes = sampleJpeg,
                pixelWidth = 32,
                pixelHeight = 44,
                colorSpace = PdfColorSpace.DeviceRGB,
                pageWidthPt = dims.widthPt,
                pageHeightPt = dims.heightPt,
            )
        }

        val exporter = ResumablePdfExporter.create(
            pageEncoder = encoder,
            checkpointStore = checkpointStore,
            ioDispatcher = Dispatchers.IO,
        )
        val request = ExportRequest(
            exportId = "exp_1200_crash_test",
            pages = pages,
            settings = settings,
            cacheDir = cacheDir,
            outputFile = outputPdf,
            documentTitle = "YAPS 1200-Page Crash Recovery Test",
            checkpointIntervalPages = 20,
        )

        // --- RUN 1: Crash after page 600 ---
        var caughtCrash: IOException? = null
        try {
            exporter.export(request).collect()
        } catch (ioe: IOException) {
            caughtCrash = ioe
        }
        assertThat(caughtCrash).isNotNull()
        assertThat(caughtCrash!!.message).contains("Simulated process crash")
        assertThat(outputPdf.exists()).isFalse()

        // Verify checkpoint persisted pages 1..600!
        val savedCheckpoint = checkpointStore.loadCheckpoint(request.exportId)
        assertThat(savedCheckpoint).isNotNull()
        assertThat(savedCheckpoint!!.completedPageIds).hasSize(crashAfterPage)
        assertThat(savedCheckpoint.completedPageIds.first()).isEqualTo("page_0001")
        assertThat(savedCheckpoint.completedPageIds.last()).isEqualTo("page_0600")

        // Verify pages 1..600 encoded once, 601..1200 not encoded yet.
        for (i in 0 until crashAfterPage) {
            assertThat(encodeCounts[pages[i].pageId]?.get()).isEqualTo(1)
        }
        for (i in crashAfterPage until totalPages) {
            assertThat(encodeCounts[pages[i].pageId]?.get() ?: 0).isEqualTo(0)
        }

        // --- RUN 2: Resume after restart (disarm crash) ---
        crashArmed.set(false)
        val resumedEvents = exporter.export(request).toList()

        // Must emit RESUMING_CHECKPOINT and finish COMPLETED with 600 cache hits!
        assertThat(resumedEvents.any { it.phase == ExportPhase.RESUMING_CHECKPOINT }).isTrue()
        val finalProgress = resumedEvents.last()
        assertThat(finalProgress.phase).isEqualTo(ExportPhase.COMPLETED)
        assertThat(finalProgress.completedPages).isEqualTo(totalPages)
        assertThat(finalProgress.totalPages).isEqualTo(totalPages)
        assertThat(finalProgress.resumedFromCacheCount).isEqualTo(crashAfterPage)
        assertThat(finalProgress.outputFile).isEqualTo(outputPdf)

        // CRITICAL: Pages 1..600 were NEVER re-encoded (count stayed exactly 1), and 601..1200 encoded once!
        for (page in pages) {
            assertThat(encodeCounts[page.pageId]?.get()).isEqualTo(1)
        }

        // Checkpoint must be cleared after successful export.
        assertThat(checkpointStore.loadCheckpoint(request.exportId)).isNull()

        // CRITICAL: Apache PDFBox 3.0.4 must parse all 1,200 pages with zero syntax/xref errors!
        assertThat(outputPdf.isFile).isTrue()
        Loader.loadPDF(outputPdf).use { doc ->
            assertThat(doc.numberOfPages).isEqualTo(totalPages)
            assertThat(doc.documentInformation.title).isEqualTo("YAPS 1200-Page Crash Recovery Test")
            for (sampleIdx in listOf(0, 599, 600, 1199)) {
                val box = doc.getPage(sampleIdx).mediaBox
                assertThat(box.width).isWithin(0.05f).of(PdfPageSizing.A4_WIDTH_PT)
                assertThat(box.height).isWithin(0.05f).of(PdfPageSizing.A4_HEIGHT_PT)
            }
        }
    }

    @Test
    fun pageStreamSerializer_roundTripsAllFivePayloads_andDetectsCorruption() = runTest {
        val dir = tempFolder.newFolder("serializer_test")
        val jpeg = JvmAwtTestBridge.createSolidJpeg(24, 32, grayscale = false, r = 100, g = 150, b = 200)
        val fg = JvmAwtTestBridge.createSolidJpeg(24, 32, grayscale = false, r = 200, g = 50, b = 50)
        val flate = ByteArray(16 * 12 * 3) { (it * 7 and 0xFF).toByte() }
        val g4 = CcittG4TestEncoder.encode(BooleanArray(32 * 24) { it % 11 == 0 }, 32, 24)

        val payloads = listOf(
            "p_jpeg" to PdfPagePayload.JpegPage(jpeg, 24, 32, PdfColorSpace.DeviceRGB, 595.28f, 841.89f),
            "p_flate" to PdfPagePayload.FlateLosslessPage(flate, 16, 12, 3, 612f, 792f),
            "p_g4" to PdfPagePayload.CcittG4BilevelPage(g4, 32, 24, 595.28f, 841.89f),
            "p_mrc2" to PdfPagePayload.Mrc2LayerPage(jpeg, 24, 32, g4, 32, 24, 595.28f, 841.89f),
            "p_mrc3" to PdfPagePayload.Mrc3LayerPage(jpeg, 24, 32, fg, 24, 32, g4, 32, 24, 595.28f, 841.89f),
        )

        for ((id, payload) in payloads) {
            val file = PageStreamSerializer.cacheFileFor(dir, id)
            PageStreamSerializer.writeAtomic(file, payload, pipelineHash = "pipe_$id", configHash = "cfg_1")
            assertThat(PageStreamSerializer.hasValidCache(file, "pipe_$id", "cfg_1")).isTrue()
            assertThat(PageStreamSerializer.hasValidCache(file, "wrong_pipe", "cfg_1")).isFalse()
            assertThat(PageStreamSerializer.hasValidCache(file, "pipe_$id", "wrong_cfg")).isFalse()
            assertThat(PageStreamSerializer.read(file)).isEqualTo(payload)
        }

        // Flip a byte inside a cached file and confirm CRC-32 catches the corruption!
        val corruptFile = PageStreamSerializer.cacheFileFor(dir, "p_mrc3")
        val raw = corruptFile.readBytes()
        raw[raw.size / 2] = (raw[raw.size / 2].toInt() xor 0xFF).toByte()
        corruptFile.writeBytes(raw)

        assertThat(PageStreamSerializer.hasValidCache(corruptFile, "pipe_p_mrc3", "cfg_1")).isFalse()
        assertThat(PageStreamSerializer.readOrNull(corruptFile)).isNull()
    }

    @Test
    fun export_supportsCooperativeCancellation_andResumesCleanly() = runTest {
        val totalPages = 80
        val cancelAfter = 30
        val pages = List(totalPages) { i ->
            PageEntry(pageId = "cancel_p_$i", order = i, sourceFile = "s_$i.jpg")
        }
        val cacheDir = tempFolder.newFolder("cancel_cache")
        val checkpointStore = FileExportCheckpointStore(tempFolder.newFolder("cancel_cp"))
        val outputPdf = File(tempFolder.root, "cancelled_then_resumed.pdf")
        val jpeg = JvmAwtTestBridge.createSolidJpeg(24, 32, grayscale = false, r = 192, g = 192, b = 192)
        val encodeCounts = ConcurrentHashMap<String, AtomicInteger>()

        val exporter = ResumablePdfExporter.create(
            pageEncoder = { page, _ ->
                encodeCounts.computeIfAbsent(page.pageId) { AtomicInteger(0) }.incrementAndGet()
                PdfPagePayload.JpegPage(jpeg, 24, 32, PdfColorSpace.DeviceRGB, 595.28f, 841.89f)
            },
            checkpointStore = checkpointStore,
            ioDispatcher = Dispatchers.IO,
        )
        val request = ExportRequest(
            exportId = "exp_cancel_resume",
            pages = pages,
            settings = ExportSettings.forProfile(ExportProfile.MEDIUM),
            cacheDir = cacheDir,
            outputFile = outputPdf,
            checkpointIntervalPages = 10,
        )

        var sawCancellation = false
        val job = launch {
            try {
                exporter.export(request)
                    .onEach { progress ->
                        if (progress.phase == ExportPhase.ENCODING_PAGES && progress.completedPages >= cancelAfter) {
                            throw CancellationException("User tapped Cancel")
                        }
                    }
                    .collect()
            } catch (_: CancellationException) {
                sawCancellation = true
            }
        }
        job.join()
        assertThat(sawCancellation).isTrue()
        assertThat(outputPdf.exists()).isFalse()

        val encodedBeforeCancel = encodeCounts.values.sumOf { it.get() }
        assertThat(encodedBeforeCancel).isAtLeast(cancelAfter)

        // Resume and complete all 80 pages without re-encoding already-cached pages.
        val resumeResult = exporter.export(request).toList().last()
        assertThat(resumeResult.phase).isEqualTo(ExportPhase.COMPLETED)
        assertThat(resumeResult.resumedFromCacheCount).isAtLeast(cancelAfter)
        for (page in pages) {
            assertThat(encodeCounts[page.pageId]?.get()).isEqualTo(1)
        }

        Loader.loadPDF(outputPdf).use { doc ->
            assertThat(doc.numberOfPages).isEqualTo(totalPages)
        }
    }

    @Test
    fun export_concurrentEncoding_keepsPageOrderProgressOrderAndConcurrencyCap() = runTest {
        val totalPages = 40
        val concurrency = 3
        val pages = List(totalPages) { i ->
            PageEntry(pageId = "conc_p_$i", order = i, sourceFile = "s_$i.jpg")
        }
        val settings = ExportSettings.forProfile(ExportProfile.MEDIUM)
        val configHash = settings.configHash()
        val cacheDir = tempFolder.newFolder("conc_cache")
        val outputPdf = File(tempFolder.root, "concurrent.pdf")
        // Page i is a (16 + i) px wide JPEG so the assembled PDF proves every page landed in order.
        val jpegs = List(totalPages) { i ->
            JvmAwtTestBridge.createSolidJpeg(16 + i, 20, grayscale = false, r = 200, g = 210, b = 220)
        }
        fun payloadFor(i: Int) = PdfPagePayload.JpegPage(jpegs[i], 16 + i, 20, PdfColorSpace.DeviceRGB, 595.28f, 841.89f)

        // Pre-seed every 5th page into the cache so cache hits interleave with in-flight encodes.
        for (i in pages.indices step 5) {
            PageStreamSerializer.writeAtomic(
                targetFile = PageStreamSerializer.cacheFileFor(cacheDir, pages[i].pageId),
                payload = payloadFor(i),
                pipelineHash = pages[i].computePipelineHash(),
                configHash = configHash,
            )
        }

        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)
        val encodeCounts = ConcurrentHashMap<String, AtomicInteger>()
        val exporter = ResumablePdfExporter.create(
            pageEncoder = { page, _ ->
                val now = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                encodeCounts.computeIfAbsent(page.pageId) { AtomicInteger(0) }.incrementAndGet()
                try {
                    // Uneven work so later pages can finish before earlier ones.
                    Thread.sleep(if (page.order % 3 == 0) 12L else 2L)
                    payloadFor(page.order)
                } finally {
                    inFlight.decrementAndGet()
                }
            },
            checkpointStore = FileExportCheckpointStore(tempFolder.newFolder("conc_cp")),
            ioDispatcher = Dispatchers.IO,
        )
        val progress = exporter.export(
            ExportRequest(
                exportId = "exp_concurrent",
                pages = pages,
                settings = settings,
                cacheDir = cacheDir,
                outputFile = outputPdf,
                encodeConcurrency = concurrency,
            ),
        ).toList()

        val encodingSteps = progress.filter { it.phase == ExportPhase.ENCODING_PAGES }
        assertThat(encodingSteps.map { it.completedPages }).isEqualTo((1..totalPages).toList())
        assertThat(encodingSteps.map { it.currentPageId }).isEqualTo(pages.map { it.pageId })
        assertThat(progress.last().phase).isEqualTo(ExportPhase.COMPLETED)
        assertThat(progress.last().resumedFromCacheCount).isEqualTo(totalPages / 5)
        assertThat(peakInFlight.get()).isAtMost(concurrency)
        assertThat(peakInFlight.get()).isGreaterThan(1)
        for ((i, page) in pages.withIndex()) {
            assertThat(encodeCounts[page.pageId]?.get() ?: 0).isEqualTo(if (i % 5 == 0) 0 else 1)
        }

        Loader.loadPDF(outputPdf).use { doc ->
            assertThat(doc.numberOfPages).isEqualTo(totalPages)
            for (i in 0 until totalPages) {
                val res = doc.getPage(i).resources
                val image = res.xObjectNames.map { res.getXObject(it) }
                    .filterIsInstance<org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject>()
                    .single()
                assertThat(image.width).isEqualTo(16 + i)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun livePdfSizeEstimator_stage1Fast_stage2StratifiedWithin5Percent_andExportReusesCache() = runTest {
        val estimator = LivePdfSizeEstimator()
        val settings = ExportSettings(
            profile = ExportProfile.MEDIUM,
            dpi = 200,
            quality = 78,
            codec = ExportCodec.STANDARD_JPEG,
            pageSizeMode = PageSizeMode.A4,
        )

        // Build 30 pages with varied realistic complexities (source sizes 120 KB .. 700 KB).
        val pages = List(30) { i ->
            val complexityWeight = 120_000L + (i * 20_000L)
            PageEntry(
                pageId = "est_p_${i.toString().padStart(2, '0')}",
                order = i,
                sourceFile = "src_$i.jpg",
                sourceWidth = 2000,
                sourceHeight = 3000,
                sourceSizeBytes = complexityWeight,
                filter = FilterConfig(filterId = DocumentFilterId.MAGIC_COLOR),
                processed = ProcessedRecord(
                    file = "proc_$i.jpg",
                    width = 2000,
                    height = 3000,
                    sizeBytes = complexityWeight,
                ),
            )
        }

        // Exact raw uncompressed baseline: 30 * 2000 * 3000 * 3 bytes = 540,000,000 bytes.
        val expectedRaw = 30L * 2000L * 3000L * 3L
        assertThat(estimator.computeRawUncompressedBytes(pages)).isEqualTo(expectedRaw)

        // Stage 1 must be instant (<5 ms) even for 500 pages!
        val fiveHundredPages = List(500) { i -> pages[i % pages.size].copy(pageId = "perf_$i", order = i) }
        // Warmup once for JIT, then measure.
        estimator.estimateInstant(fiveHundredPages, settings)
        val t0 = System.nanoTime()
        val stage1 = estimator.estimateInstant(pages, settings)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertThat(elapsedMs).isLessThan(5.0)
        assertThat(stage1.stage).isEqualTo(EstimateStage.INSTANT)
        assertThat(stage1.rawUncompressedBytes).isEqualTo(expectedRaw)
        assertThat(stage1.estimatedPdfBytes).isGreaterThan(0L)
        assertThat(stage1.savingsPercent).isGreaterThan(50f)

        // Synthetic encoder whose actual compressed JPEG size scales smoothly with Stage 1 complexity
        // (with a realistic 1.35x document-specific factor that Stage 2 must calibrate out!).
        val encodeCounts = ConcurrentHashMap<String, AtomicInteger>()
        val encoder = PdfPageEncoder { page, cfg ->
            encodeCounts.computeIfAbsent(page.pageId) { AtomicInteger(0) }.incrementAndGet()
            val targetPayloadSize = (estimator.predictSinglePageBytes(page, cfg) * 1.35).toInt().coerceAtLeast(2048)
            // Build valid JPEG header + padded COM/bytes or deterministic JPEG-sized payload for size testing.
            val realJpeg = createPaddedJpeg(targetPayloadSize)
            PdfPagePayload.JpegPage(
                jpegBytes = realJpeg,
                pixelWidth = 2000,
                pixelHeight = 3000,
                colorSpace = PdfColorSpace.DeviceRGB,
                pageWidthPt = PdfPageSizing.A4_WIDTH_PT,
                pageHeightPt = PdfPageSizing.A4_HEIGHT_PT,
            )
        }

        val cacheDir = tempFolder.newFolder("estimator_shared_cache")

        // Verify reactive observeEstimate emits INSTANT then CALIBRATED after debounce.
        val pagesFlow = MutableStateFlow(pages)
        val settingsFlow = MutableStateFlow(settings)
        val emissions = estimator.observeEstimate(
            pagesFlow = pagesFlow,
            settingsFlow = settingsFlow,
            cacheDir = cacheDir,
            encoder = encoder,
            debounceMs = 20L, // shortened for fast unit test execution; default is 200ms
            ioDispatcher = Dispatchers.IO,
        ).take(2).toList()

        assertThat(emissions[0].stage).isEqualTo(EstimateStage.INSTANT)
        val calibrated = emissions[1]
        assertThat(calibrated.stage).isEqualTo(EstimateStage.CALIBRATED)
        assertThat(calibrated.sampledPageCount).isEqualTo(3)
        assertThat(calibrated.cachedSamplePageIds).hasSize(3)
        // Must pick min (page 0), median (page 15), and max (page 29) complexity pages!
        assertThat(calibrated.cachedSamplePageIds).containsExactly("est_p_00", "est_p_15", "est_p_29")
        assertThat(encodeCounts.values.sumOf { it.get() }).isEqualTo(3)

        // Now run actual ResumablePdfExporter using the SAME cacheDir:
        // 1) It must immediately reuse all 3 Stage-2 cached pages (3 cache hits -> only 27 new encodes!).
        // 2) Calibrated Stage-2 estimate must be within ±5% of the REAL final PDF size on disk!
        val outputPdf = File(tempFolder.root, "calibrated_actual.pdf")
        val exporter = ResumablePdfExporter.create(
            pageEncoder = encoder,
            checkpointStore = FileExportCheckpointStore(tempFolder.newFolder("est_cp")),
            ioDispatcher = Dispatchers.IO,
        )
        val exportDone = exporter.export(
            ExportRequest(
                exportId = "exp_verify_est",
                pages = pages,
                settings = settings,
                cacheDir = cacheDir,
                outputFile = outputPdf,
            ),
        ).toList().last()

        assertThat(exportDone.resumedFromCacheCount).isEqualTo(3)
        // Every page across Stage 2 + Export was encoded EXACTLY ONCE!
        for (page in pages) {
            assertThat(encodeCounts[page.pageId]?.get()).isEqualTo(1)
        }

        val actualPdfBytes = outputPdf.length()
        val relativeError = abs(calibrated.estimatedPdfBytes - actualPdfBytes).toDouble() / actualPdfBytes.toDouble()
        assertThat(relativeError).isLessThan(0.05) // Strictly within ±5%!
    }

    /** Creates a valid JFIF JPEG padded with valid JPEG COM (0xFFFE) segments to hit [targetBytes]. */
    private fun createPaddedJpeg(targetBytes: Int): ByteArray {
        val base = JvmAwtTestBridge.createSolidJpeg(32, 48, grayscale = false, r = 210, g = 220, b = 230)
        if (base.size >= targetBytes) return base
        val out = ByteArrayOutputStream(targetBytes)
        // Write SOI (0xFFD8)
        out.write(base, 0, 2)
        var remaining = targetBytes - base.size
        while (remaining > 4) {
            val chunkData = minOf(remaining - 4, 65000)
            val segLen = chunkData + 2
            out.write(0xFF)
            out.write(0xFE) // COM marker
            out.write((segLen ushr 8) and 0xFF)
            out.write(segLen and 0xFF)
            out.write(ByteArray(chunkData) { 0x20 })
            remaining -= (chunkData + 4)
        }
        // Write remainder of original valid JPEG
        out.write(base, 2, base.size - 2)
        return out.toByteArray()
    }
}
