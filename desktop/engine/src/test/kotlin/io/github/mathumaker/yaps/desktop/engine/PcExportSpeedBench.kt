package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.cv.DocumentFilterEngine
import io.github.mathumaker.yaps.core.cv.FingerRemovalEngine
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

/**
 * The phone's `ExportSpeedBenchmarkInstrumentedTest#realScans_exportWallClock_serialVsConcurrentPages`
 * on the PC: same staged scans (YAPS_PARITY_DIR/scans), same per-page path (ROI decode -> warp ->
 * inpaint -> filter -> JPEG q88 at 3600 px), serial and N pages at a time, with summed stage times.
 * Phone reference (mid-range ARM64 phone, 15 pages, 2 at a time): 15.0 s.
 */
class PcExportSpeedBench {
    private val json = Json { ignoreUnknownKeys = true }
    private val warpEngine = PerspectiveWarpEngine()
    private val fingerEngine = FingerRemovalEngine()
    private val filterEngine = DocumentFilterEngine()
    private val stage = mapOf("decode" to AtomicLong(), "warp" to AtomicLong(), "inpaint" to AtomicLong(), "filter" to AtomicLong(), "jpeg" to AtomicLong())

    @Test
    fun exportWallClock_pcVsPhone() {
        val dir = System.getenv("YAPS_PARITY_DIR").orEmpty()
        assumeTrue("Set YAPS_PARITY_DIR", dir.isNotBlank())
        check(NativeCvBridge.ensureInitialized())
        val scans = File(dir, "scans").listFiles { f -> File(f, "project.json").isFile }!!.sortedBy { it.name }
        val jobs = scans.flatMap { s ->
            json.decodeFromString(ProjectManifest.serializer(), File(s, "project.json").readText()).activePages().map { s to it }
        }
        // Warm-up (JIT, OpenCV init, thread pools) on one page.
        renderPage(jobs.first().first, jobs.first().second)
        stage.values.forEach { it.set(0) }

        var t = System.currentTimeMillis()
        val serial = jobs.map { (d, p) -> renderPage(d, p) }
        val serialMs = System.currentTimeMillis() - t
        val serialStages = stage.mapValues { it.value.getAndSet(0) }
        println("PC serial: pages=${jobs.size} wall=${serialMs}ms stages=$serialStages")

        for (n in listOf(2, 3, 4, 6)) {
            t = System.currentTimeMillis()
            val conc = runBlocking {
                val gate = Semaphore(n)
                jobs.map { (d, p) -> async(Dispatchers.Default) { gate.withPermit { renderPage(d, p) } } }.awaitAll()
            }
            val ms = System.currentTimeMillis() - t
            check(conc == serial) { "concurrent JPEG bytes differ from serial" }
            println("PC concurrent$n: wall=${ms}ms stages=${stage.mapValues { it.value.getAndSet(0) }}")
        }
    }

    private fun renderPage(scanDir: File, page: PageEntry): Long {
        val src = File(scanDir, page.sourceFile)
        var t = System.currentTimeMillis()
        val mesh = page.crop.dewarpMesh?.takeIf { it.isValid() }
        val warped: Bitmap
        if (mesh != null) {
            val (roi, adj) = BitmapDecodeUtils.decodeRegionForMesh(src, mesh, 3600)!!
            stage["decode"]!!.addAndGet(System.currentTimeMillis() - t); t = System.currentTimeMillis()
            warped = warpEngine.warpDocumentWithMesh(roi, adj, 3600)
            roi.recycle()
        } else {
            val (roi, q) = BitmapDecodeUtils.decodeRegionForQuad(src, page.crop.resolvedActiveQuad(), 3600)!!
            stage["decode"]!!.addAndGet(System.currentTimeMillis() - t); t = System.currentTimeMillis()
            val unskew = page.crop.textUnskew.takeIf {
                !page.crop.manualEdited && page.crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID &&
                    it.reliable && it.homography3x3.size == 9
            }
            warped = warpEngine.warpDocument(roi, q, page.rotationDegrees, page.cameraIntrinsics, unskew, 3600)
            roi.recycle()
        }
        stage["warp"]!!.addAndGet(System.currentTimeMillis() - t); t = System.currentTimeMillis()
        var refined = warped
        val maskRel = page.refine.maskFile
        if (page.refine.enabled && maskRel != null) {
            BitmapDecodeUtils.loadAlphaMaskPng(File(scanDir, maskRel))?.let { m ->
                refined = fingerEngine.inpaintFingers(warped, m, page.refine.method)
                m.recycle()
            }
        }
        stage["inpaint"]!!.addAndGet(System.currentTimeMillis() - t); t = System.currentTimeMillis()
        val filtered = filterEngine.applyFilter(refined, page.filter)
        stage["filter"]!!.addAndGet(System.currentTimeMillis() - t); t = System.currentTimeMillis()
        val jpeg = BitmapDecodeUtils.compressJpegToBytes(filtered, 88)
        stage["jpeg"]!!.addAndGet(System.currentTimeMillis() - t)
        if (filtered !== refined) filtered.recycle()
        if (refined !== warped) refined.recycle()
        warped.recycle()
        return CRC32().apply { update(jpeg) }.value
    }
}
