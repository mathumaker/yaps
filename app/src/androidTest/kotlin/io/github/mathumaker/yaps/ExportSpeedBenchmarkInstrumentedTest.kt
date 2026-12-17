package io.github.mathumaker.yaps

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.cv.DocumentFilterEngine
import io.github.mathumaker.yaps.core.cv.FingerRemovalEngine
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32
import kotlin.math.max

/**
 * Export render-path speed bench (runs only when real scans are staged).
 *
 * Stage scan folders (`project.json`, `source/`, `processed/masks/`) under
 * `<externalFiles>/yaps_export_bench/<scanName>/`. For every active page this replays the exact
 * export render path (`PagePipelineOrchestrator.renderBitmapFromSourceForExport` +
 * `AndroidPdfPageEncoder` JPEG branch): ROI decode -> mesh/quad warp -> finger inpaint ->
 * filter -> JPEG, timing each stage and fingerprinting the pixels after every stage (CRC-32).
 *
 * Results go to `<externalFiles>/yaps_export_bench/result_<label>.json` (instrumentation arg
 * `benchLabel`, default `run`). Comparing two result files proves a speed change is bit-exact.
 */
@RunWith(AndroidJUnit4::class)
class ExportSpeedBenchmarkInstrumentedTest {

    private lateinit var context: Context
    private val warpEngine = PerspectiveWarpEngine()
    private val fingerEngine = FingerRemovalEngine()
    private val filterEngine = DocumentFilterEngine()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    @Serializable
    data class StageRow(
        val scan: String,
        val pageId: String,
        val width: Int,
        val height: Int,
        val decodeMs: Long,
        val warpMs: Long,
        val maskLoadMs: Long,
        val inpaintMs: Long,
        val filterMs: Long,
        val jpegMs: Long,
        val totalMs: Long,
        val warpCrc: Long,
        val inpaintCrc: Long,
        val filterCrc: Long,
        val jpegBytes: Int,
        val jpegCrc: Long,
    )

    @Serializable
    data class BenchResult(
        val label: String,
        val cpuCount: Int,
        val maxOutputDim: Int,
        val jpegQuality: Int,
        val rows: List<StageRow>,
        val sumTotalMs: Long,
        val sumByStage: Map<String, Long>,
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        assertThat(NativeCvBridge.ensureInitialized()).isTrue()
    }

    private fun pixelCrc(bmp: Bitmap): Long {
        val buf = ByteBuffer.allocate(bmp.byteCount)
        bmp.copyPixelsToBuffer(buf)
        val crc = CRC32()
        crc.update(buf.array(), 0, buf.position())
        return crc.value
    }

    private fun bytesCrc(bytes: ByteArray): Long = CRC32().apply { update(bytes) }.value

    @Test
    fun realScans_exportRenderStageTimings() {
        val root = File(context.getExternalFilesDir(null), "yaps_export_bench")
        val scans = root.listFiles { f -> File(f, "project.json").isFile }?.sortedBy { it.name }.orEmpty()
        Assume.assumeTrue("No staged scans under $root", scans.isNotEmpty())
        val args = InstrumentationRegistry.getArguments()
        val label = args.getString("benchLabel") ?: "run"
        // Export with dpi <= 0 renders at 3600 px (AndroidPdfPageEncoder), quality 88 HE-JPEG.
        val maxOutputDim = 3600
        val quality = 88

        val rows = ArrayList<StageRow>()
        for (scanDir in scans) {
            val manifest = json.decodeFromString<ProjectManifest>(File(scanDir, "project.json").readText())
            for (page in manifest.activePages()) {
                rows += renderPage(scanDir, page, maxOutputDim, quality) ?: continue
            }
        }
        assertThat(rows).isNotEmpty()

        val byStage = linkedMapOf(
            "decode" to rows.sumOf { it.decodeMs },
            "warp" to rows.sumOf { it.warpMs },
            "maskLoad" to rows.sumOf { it.maskLoadMs },
            "inpaint" to rows.sumOf { it.inpaintMs },
            "filter" to rows.sumOf { it.filterMs },
            "jpeg" to rows.sumOf { it.jpegMs },
        )
        val result = BenchResult(
            label = label,
            cpuCount = Runtime.getRuntime().availableProcessors(),
            maxOutputDim = maxOutputDim,
            jpegQuality = quality,
            rows = rows,
            sumTotalMs = rows.sumOf { it.totalMs },
            sumByStage = byStage,
        )
        File(root, "result_$label.json").writeText(json.encodeToString(result))
        Log.i(TAG, "label=$label pages=${rows.size} total=${result.sumTotalMs}ms stages=$byStage")
    }

    /**
     * Wall-clock for rendering every staged page serially vs. [PAGE_CONCURRENCY] pages at a time
     * (what `ResumablePdfExporter` does with `encodeConcurrency`). Both runs must produce identical
     * JPEG bytes per page. Writes `<externalFiles>/yaps_export_bench/wall_<label>.json`.
     */
    @Test
    fun realScans_exportWallClock_serialVsConcurrentPages() {
        val root = File(context.getExternalFilesDir(null), "yaps_export_bench")
        val scans = root.listFiles { f -> File(f, "project.json").isFile }?.sortedBy { it.name }.orEmpty()
        Assume.assumeTrue("No staged scans under $root", scans.isNotEmpty())
        val label = InstrumentationRegistry.getArguments().getString("benchLabel") ?: "run"
        val jobs = scans.flatMap { scanDir ->
            json.decodeFromString<ProjectManifest>(File(scanDir, "project.json").readText())
                .activePages().map { scanDir to it }
        }

        val t0 = SystemClock.elapsedRealtime()
        val serial = jobs.map { (dir, page) -> renderPage(dir, page, 3600, 88)?.jpegCrc }
        val serialMs = SystemClock.elapsedRealtime() - t0

        val t1 = SystemClock.elapsedRealtime()
        val concurrent = runBlocking {
            val gate = Semaphore(PAGE_CONCURRENCY)
            jobs.map { (dir, page) ->
                async(Dispatchers.Default) { gate.withPermit { renderPage(dir, page, 3600, 88)?.jpegCrc } }
            }.awaitAll()
        }
        val concurrentMs = SystemClock.elapsedRealtime() - t1

        assertThat(concurrent).isEqualTo(serial)
        val summary = "label=$label pages=${jobs.size} serialMs=$serialMs concurrent${PAGE_CONCURRENCY}Ms=$concurrentMs"
        File(root, "wall_$label.json").writeText(
            "{\"label\":\"$label\",\"pages\":${jobs.size},\"serialMs\":$serialMs,\"concurrentMs\":$concurrentMs}",
        )
        Log.i(TAG, summary)
    }

    /**
     * Pixel fingerprints for every filter (all 10 native ordinals, Deshadow on/off, intensity /
     * contrast / brightness variants) and for warps at preview sizes (bilinear + Gaussian-prefilter
     * downscale paths). Writes `<externalFiles>/yaps_export_bench/matrix_<label>.json`; two builds
     * are pixel-identical when their files are identical.
     */
    @Test
    fun realScans_filterAndWarpMatrix_fingerprints() {
        val root = File(context.getExternalFilesDir(null), "yaps_export_bench")
        val scans = root.listFiles { f -> File(f, "project.json").isFile }?.sortedBy { it.name }.orEmpty()
        Assume.assumeTrue("No staged scans under $root", scans.isNotEmpty())
        val label = InstrumentationRegistry.getArguments().getString("benchLabel") ?: "run"
        val out = linkedMapOf<String, Long>()
        for (scanDir in scans) {
            val pages = json.decodeFromString<ProjectManifest>(File(scanDir, "project.json").readText()).activePages()
            // One curved-mesh page and one quad page per scan keep the matrix quick.
            val picks = listOfNotNull(
                pages.firstOrNull { it.crop.dewarpMesh?.isValid() == true },
                pages.firstOrNull { it.crop.dewarpMesh?.isValid() != true },
            )
            for (page in picks) {
                val src = File(scanDir, page.sourceFile)
                for (dim in listOf(3600, 1800, 900)) {
                    val warped = warpOnly(src, page, dim) ?: continue
                    out["${scanDir.name}/${page.pageId}/warp$dim"] = pixelCrc(warped)
                    val maskRel = page.refine.maskFile
                    if (dim != 900 && maskRel != null) {
                        val mask = BitmapDecodeUtils.loadAlphaMaskPng(File(scanDir, maskRel))
                        if (mask != null) {
                            for (method in FingerRemovalMethod.entries) {
                                val t = SystemClock.elapsedRealtime()
                                val inpainted = fingerEngine.inpaintFingers(warped, mask, method)
                                Log.i(TAG, "inpaint ${page.pageId} $dim ${method.name} ${SystemClock.elapsedRealtime() - t}ms")
                                out["${scanDir.name}/${page.pageId}/inpaint$dim/${method.name}"] = pixelCrc(inpainted)
                                inpainted.recycle()
                            }
                            mask.recycle()
                        }
                    }
                    if (dim == 1800) {
                        for (filterId in DocumentFilterId.entries) {
                            for (deshadow in listOf(false, true)) {
                                for ((tag, cfg) in listOf(
                                    "base" to FilterConfig(filterId = filterId, deshadowEnabled = deshadow),
                                    "tuned" to FilterConfig(
                                        filterId = filterId,
                                        intensity = 0.7f,
                                        contrast = 0.3f,
                                        brightness = -0.2f,
                                        deshadowEnabled = deshadow,
                                    ),
                                )) {
                                    val f = filterEngine.applyFilter(warped, cfg)
                                    out["${scanDir.name}/${page.pageId}/${filterId.name}/ds=$deshadow/$tag"] = pixelCrc(f)
                                    f.recycle()
                                }
                            }
                        }
                    }
                    warped.recycle()
                }
            }
        }
        assertThat(out).isNotEmpty()
        File(root, "matrix_$label.json").writeText(
            out.entries.joinToString(",\n", "{\n", "\n}") { "\"${it.key}\": ${it.value}" },
        )
        Log.i(TAG, "matrix label=$label entries=${out.size}")
    }

    private fun warpOnly(src: File, page: PageEntry, maxDim: Int): Bitmap? {
        val mesh = page.crop.dewarpMesh?.takeIf { it.isValid() }
        return if (mesh != null) {
            val (roi, adjusted) = BitmapDecodeUtils.decodeRegionForMesh(src, mesh, maxDim) ?: return null
            warpEngine.warpDocumentWithMesh(roi, adjusted, maxDim).also { roi.recycle() }
        } else {
            val (roi, remapped) = BitmapDecodeUtils.decodeRegionForQuad(src, page.crop.resolvedActiveQuad(), maxDim)
                ?: return null
            warpEngine.warpDocument(
                source = roi,
                quad = remapped,
                rotationDegrees = page.rotationDegrees,
                intrinsics = page.cameraIntrinsics,
                maxOutputDim = maxDim,
            ).also { roi.recycle() }
        }
    }

    private fun renderPage(scanDir: File, page: PageEntry, maxDim: Int, quality: Int): StageRow? {
        val src = File(scanDir, page.sourceFile)
        if (!src.isFile) return null
        val t0 = SystemClock.elapsedRealtime()

        // --- Stage 1+2: ROI decode + warp (mirrors renderWarpedCroppedBitmap) ---
        var decodeMs: Long
        val warpMs: Long
        val warped: Bitmap
        val mesh = page.crop.dewarpMesh?.takeIf { it.isValid() }
        if (mesh != null) {
            val (roiBmp, adjusted) = BitmapDecodeUtils.decodeRegionForMesh(src, mesh, maxDim) ?: return null
            decodeMs = SystemClock.elapsedRealtime() - t0
            val tw = SystemClock.elapsedRealtime()
            warped = warpEngine.warpDocumentWithMesh(roiBmp, adjusted, maxDim)
            warpMs = SystemClock.elapsedRealtime() - tw
            roiBmp.recycle()
        } else {
            val (roiBmp, remapped) = BitmapDecodeUtils.decodeRegionForQuad(
                src,
                page.crop.resolvedActiveQuad(),
                maxDim,
            ) ?: return null
            decodeMs = SystemClock.elapsedRealtime() - t0
            val unskew = if (
                !page.crop.manualEdited &&
                page.crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID &&
                page.crop.textUnskew.reliable &&
                page.crop.textUnskew.homography3x3.size == 9
            ) {
                page.crop.textUnskew
            } else {
                null
            }
            val tw = SystemClock.elapsedRealtime()
            warped = warpEngine.warpDocument(
                source = roiBmp,
                quad = remapped,
                rotationDegrees = page.rotationDegrees,
                intrinsics = page.cameraIntrinsics,
                textUnskew = unskew,
                maxOutputDim = maxDim,
            )
            warpMs = SystemClock.elapsedRealtime() - tw
            roiBmp.recycle()
        }
        val warpCrc = pixelCrc(warped)

        // --- Stage 3: finger inpaint ---
        var refined = warped
        var maskLoadMs = 0L
        var inpaintMs = 0L
        val maskRel = page.refine.maskFile
        if (page.refine.enabled && maskRel != null) {
            val tm = SystemClock.elapsedRealtime()
            val maskBmp = BitmapDecodeUtils.loadAlphaMaskPng(File(scanDir, maskRel))
            maskLoadMs = SystemClock.elapsedRealtime() - tm
            if (maskBmp != null) {
                val ti = SystemClock.elapsedRealtime()
                refined = fingerEngine.inpaintFingers(warped, maskBmp, page.refine.method)
                inpaintMs = SystemClock.elapsedRealtime() - ti
                maskBmp.recycle()
            }
        }
        val inpaintCrc = pixelCrc(refined)

        // --- Stage 4: filter ---
        val tf = SystemClock.elapsedRealtime()
        val filtered = filterEngine.applyFilter(refined, page.filter)
        val filterMs = SystemClock.elapsedRealtime() - tf
        val filterCrc = pixelCrc(filtered)

        // --- Stage 5: JPEG (HIGH_EFFICIENCY_JPEG branch of AndroidPdfPageEncoder) ---
        val tj = SystemClock.elapsedRealtime()
        val jpeg = BitmapDecodeUtils.compressJpegToBytes(filtered, max(35, quality))
        val jpegMs = SystemClock.elapsedRealtime() - tj
        val totalMs = SystemClock.elapsedRealtime() - t0

        val row = StageRow(
            scan = scanDir.name,
            pageId = page.pageId,
            width = filtered.width,
            height = filtered.height,
            decodeMs = decodeMs,
            warpMs = warpMs,
            maskLoadMs = maskLoadMs,
            inpaintMs = inpaintMs,
            filterMs = filterMs,
            jpegMs = jpegMs,
            totalMs = totalMs,
            warpCrc = warpCrc,
            inpaintCrc = inpaintCrc,
            filterCrc = filterCrc,
            jpegBytes = jpeg.size,
            jpegCrc = bytesCrc(jpeg),
        )
        Log.i(TAG, "$row")
        if (filtered !== refined) filtered.recycle()
        if (refined !== warped) refined.recycle()
        warped.recycle()
        return row
    }

    private companion object {
        const val TAG = "ExportSpeedBench"
        const val PAGE_CONCURRENCY = 2
    }
}
