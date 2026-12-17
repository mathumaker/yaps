package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.cv.DocumentFilterEngine
import io.github.mathumaker.yaps.core.cv.FingerRemovalEngine
import io.github.mathumaker.yaps.core.cv.MrcCodecEngine
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.management.ManagementFactory

/**
 * Where the CPU goes in a Smart-MRC export page (the Process-all path at 200 dpi):
 * serial pages, each stage timed by PROCESS CPU time (all native worker + driver threads) and wall.
 * `YAPS_BUDGET_SCAN` = a scan folder (project.json + source/ + masks), `YAPS_BUDGET_PAGES` = count.
 */
class PcCpuBudgetBench {
    private val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
    private val cpu = linkedMapOf<String, Long>()
    private val wall = linkedMapOf<String, Long>()
    private val calls = linkedMapOf<String, Int>()

    private inline fun <T> timed(name: String, block: () -> T): T {
        val c0 = os.processCpuTime
        val w0 = System.nanoTime()
        val r = block()
        cpu.merge(name, os.processCpuTime - c0, Long::plus)
        wall.merge(name, System.nanoTime() - w0, Long::plus)
        calls.merge(name, 1, Int::plus)
        return r
    }

    @Test
    fun cpuBudgetPerStage() {
        val scan = System.getenv("YAPS_BUDGET_SCAN").orEmpty()
        assumeTrue("Set YAPS_BUDGET_SCAN", scan.isNotBlank())
        check(NativeCvBridge.ensureInitialized())
        val dir = File(scan)
        val manifest = Json { ignoreUnknownKeys = true }
            .decodeFromString(ProjectManifest.serializer(), File(dir, "project.json").readText())
        val pages = manifest.activePages().take(System.getenv("YAPS_BUDGET_PAGES")?.toIntOrNull() ?: 30)
        val warpEngine = PerspectiveWarpEngine()
        val fingerEngine = FingerRemovalEngine()
        val filterEngine = DocumentFilterEngine()
        val mrc = MrcCodecEngine()
        val maxDim = 2339
        for ((i, page) in pages.withIndex()) {
            if (i == 1) { cpu.clear(); wall.clear(); calls.clear() } // page 0 = warm-up
            val src = File(dir, page.sourceFile)
            val mesh = page.crop.dewarpMesh?.takeIf { it.isValid() }
            val warped: Bitmap = if (mesh != null) {
                val (roi, adj) = timed("decode") { BitmapDecodeUtils.decodeRegionForMesh(src, mesh, maxDim)!! }
                timed("warpMesh") { warpEngine.warpDocumentWithMesh(roi, adj, maxDim) }.also { roi.recycle() }
            } else {
                val (roi, q) = timed("decode") { BitmapDecodeUtils.decodeRegionForQuad(src, page.crop.resolvedActiveQuad(), maxDim)!! }
                val unskew = page.crop.textUnskew.takeIf {
                    !page.crop.manualEdited && page.crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID &&
                        it.reliable && it.homography3x3.size == 9
                }
                timed("warpQuad") { warpEngine.warpDocument(roi, q, page.rotationDegrees, page.cameraIntrinsics, unskew, maxDim) }
                    .also { roi.recycle() }
            }
            var refined = warped
            val maskRel = page.refine.maskFile
            if (page.refine.enabled && maskRel != null) {
                timed("inpaint") {
                    BitmapDecodeUtils.loadAlphaMaskPng(File(dir, maskRel))?.let { m ->
                        refined = fingerEngine.inpaintFingers(warped, m, page.refine.method)
                        m.recycle()
                    }
                }
            }
            val filtered = timed("filter") { filterEngine.applyFilter(refined, page.filter) }
            val seg = timed("mrc") { mrc.segmentMrc3Layer(filtered, downsampleFactor = 3, emitEofb = true) }
            timed("layerJpeg") {
                BitmapDecodeUtils.compressJpegToBytes(seg.backgroundBitmap, 52)
                if (!seg.isMonochromeInk) seg.foregroundBitmap?.let { BitmapDecodeUtils.compressJpegToBytes(it, 58) }
            }
            seg.recycleBitmaps()
            if (filtered !== refined) filtered.recycle()
            if (refined !== warped) refined.recycle()
            warped.recycle()
        }
        val n = pages.size - 1
        println("CPU budget over $n pages (GPU=${System.getenv("YAPS_GPU")}), per page:")
        for ((k, c) in cpu) {
            val m = calls[k] ?: 1
            println("  %-10s cpu %6.1f ms   wall %6.1f ms  per page (%d calls: %.1f ms cpu each)".format(k, c / 1e6 / n, (wall[k] ?: 0) / 1e6 / n, m, c / 1e6 / m))
        }
        println("  TOTAL      cpu %6.1f ms   wall %6.1f ms".format(cpu.values.sum() / 1e6 / n, wall.values.sum() / 1e6 / n))
    }
}
