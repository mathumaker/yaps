package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs

/**
 * PC vs phone-engine pixel parity on real scans.
 *
 * `YAPS_PARITY_DIR` holds `scans/<scan>/` (staged bench scans) and `parity_dump/` (lossless
 * reference renders from the emulator, `PcParityDumpInstrumentedTest`). The PC renders the same
 * pages through PagePipelineOrchestrator's real export path and compares every pixel; diff
 * heatmaps and 1:1 side-by-side crops of the worst area go to `parity_report/` for inspection.
 */
class PcParityTest {
    private val json = Json { ignoreUnknownKeys = true }

    data class Diff(val name: String, val max: Int, val mean: Double, val changed: Long, val over1: Double, val over4: Double, val over16: Double)

    @Test
    fun pcRendersMatchTheEmulatorReference() = runBlocking {
        val dir = System.getenv("YAPS_PARITY_DIR").orEmpty()
        assumeTrue("Set YAPS_PARITY_DIR", dir.isNotBlank())
        val root = File(dir)
        val scans = File(root, "scans").listFiles { f -> File(f, "project.json").isFile }.orEmpty()
        val byId = scans.associateBy { json.decodeFromString(ProjectManifest.serializer(), File(it, "project.json").readText()).projectId }
        val report = File(root, "parity_report").apply { deleteRecursively(); mkdirs() }
        val results = mutableListOf<Diff>()

        DesktopPipeline(File(root, "pc_app"), { byId[it] }).use { pipeline ->
            for ((projectId, scanDir) in byId) {
                val manifest = pipeline.repository.loadManifest(projectId)!!
                for (page in manifest.activePages()) {
                    val base = "${scanDir.name}__${page.pageId}"
                    val refWarp = File(root, "parity_dump/${base}__warp.png").takeIf { it.isFile } ?: continue
                    val refFinal = File(root, "parity_dump/${base}__final.png")

                    var t = System.currentTimeMillis()
                    val warp = pipeline.orchestrator.renderWarpedCroppedBitmap(projectId, page, maxDim = 3508)!!
                    val warpMs = System.currentTimeMillis() - t
                    results += compare("$base warp", ImageIO.read(refWarp), warp, report)
                    warp.recycle()

                    t = System.currentTimeMillis()
                    val fin = pipeline.orchestrator.renderBitmapFromSourceForExport(projectId, page, maxOutputDim = 3508)!!
                    val finMs = System.currentTimeMillis() - t
                    results += compare("$base final", ImageIO.read(refFinal), fin, report)
                    fin.recycle()
                    println("timing $base warp=${warpMs}ms full=${finMs}ms")
                }
            }
        }

        println("%-58s %4s %10s %8s %9s %9s %9s".format("render", "max", "mean", "px!=", ">1 LSB", ">4", ">16"))
        for (d in results) {
            println("%-58s %4d %10.7f %8d %8.4f%% %8.4f%% %8.4f%%".format(d.name, d.max, d.mean, d.changed, d.over1 * 100, d.over4 * 100, d.over16 * 100))
        }
        File(report, "summary.txt").writeText(results.joinToString("\n") { it.toString() })
        assertThat(results).isNotEmpty()
        // Measured 2026-12-11 (MinGW g++ -O3 -ffp-contract=off vs emulator x86 clang): warps are
        // bit-exact; final pages differ in <= 22 pixels per 3508 px page, by 1 LSB (libm rounding).
        for (d in results) {
            if (d.name.endsWith("warp")) assertThat(d.max).isEqualTo(0)
            assertThat(d.max).isAtMost(1)
            assertThat(d.over1).isEqualTo(0.0)
        }
    }

    private fun compare(name: String, ref: BufferedImage, pc: Bitmap, report: File): Diff {
        assertThat(pc.width to pc.height).isEqualTo(ref.width to ref.height)
        val w = pc.width
        val h = pc.height
        val a = ref.getRGB(0, 0, w, h, null, 0, w)
        val b = IntArray(w * h).also { pc.getPixels(it, 0, w, 0, 0, w, h) }
        var max = 0
        var sum = 0L
        var o0 = 0L
        var o1 = 0L
        var o4 = 0L
        var o16 = 0L
        val per = IntArray(w * h)
        for (i in a.indices) {
            var m = 0
            for (s in intArrayOf(16, 8, 0)) {
                val d = abs(((a[i] shr s) and 0xFF) - ((b[i] shr s) and 0xFF))
                sum += d
                if (d > m) m = d
            }
            per[i] = m
            if (m > max) max = m
            if (m > 0) o0++
            if (m > 1) o1++
            if (m > 4) o4++
            if (m > 16) o16++
        }
        val n = w.toDouble() * h
        val diff = Diff(name, max, sum / (n * 3), o0, o1 / n, o4 / n, o16 / n)
        if (max > 1) writeEvidence(name.replace(' ', '_'), a, b, per, w, h, report)
        return diff
    }

    /** Amplified heatmap (1/4 size) + 1:1 side-by-side crop (reference | PC) around the densest diffs. */
    private fun writeEvidence(name: String, a: IntArray, b: IntArray, per: IntArray, w: Int, h: Int, report: File) {
        val hw = w / 4
        val hh = h / 4
        val heat = BufferedImage(hw, hh, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until hh) for (x in 0 until hw) {
            var m = 0
            for (dy in 0 until 4) for (dx in 0 until 4) m = maxOf(m, per[(y * 4 + dy) * w + x * 4 + dx])
            val v = (m * 16).coerceAtMost(255)
            heat.setRGB(x, y, (v shl 16) or (v / 3 shl 8) or (if (m > 0) 40 else 0))
        }
        ImageIO.write(heat, "png", File(report, "${name}_heat.png"))
        // Densest 400x300 window of >4 LSB pixels.
        val cw = minOf(400, w)
        val ch = minOf(300, h)
        var best = -1
        var bx = 0
        var by = 0
        for (y in 0..h - ch step 50) for (x in 0..w - cw step 50) {
            var c = 0
            for (yy in y until y + ch step 4) for (xx in x until x + cw step 4) if (per[yy * w + xx] > 4) c++
            if (c > best) { best = c; bx = x; by = y }
        }
        val side = BufferedImage(cw * 2 + 8, ch, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until ch) for (x in 0 until cw) {
            side.setRGB(x, y, a[(by + y) * w + bx + x])
            side.setRGB(cw + 8 + x, y, b[(by + y) * w + bx + x])
        }
        ImageIO.write(side, "png", File(report, "${name}_crop_${bx}_${by}.png"))
    }
}
