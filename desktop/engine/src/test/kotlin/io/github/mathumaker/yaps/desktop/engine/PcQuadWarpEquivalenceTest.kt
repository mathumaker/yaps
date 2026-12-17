package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32
import kotlin.random.Random

/** QuadWarpGpu must reproduce PerspectiveWarpEngine's OpenCV quad pass bit for bit. */
class PcQuadWarpEquivalenceTest {
    private fun crc(bmp: Bitmap): Long {
        val buf = ByteBuffer.allocate(bmp.byteCount)
        bmp.copyPixelsToBuffer(buf)
        return CRC32().apply { update(buf.array(), 0, buf.position()) }.value
    }

    /** OpenCV GaussianBlur (8UC4, BORDER_REPLICATE) == integer formula with the DLL's fixed-point kernel. */
    @Test
    fun gaussianKernelAndRoundingMatchOpenCv() {
        OpenCVLoader.initLocal()
        assumeTrue(NativeCvBridge.ensureInitialized())
        val rnd = Random(7)
        val w = 41
        val h = 23
        val px = ByteArray(w * h * 4) { rnd.nextInt(256).toByte() }
        val src = Mat(h, w, CvType.CV_8UC4).apply { put(0, 0, px) }
        val dst = Mat()
        val out = ByteArray(w * h * 4)
        var checked = 0
        var sigma = 0.4
        while (sigma <= 2.2 + 1e-9) {
            Imgproc.GaussianBlur(src, dst, Size(0.0, 0.0), sigma, sigma, Core.BORDER_REPLICATE)
            dst.get(0, 0, out)
            val n = Math.rint(sigma * 3 * 2 + 1).toInt() or 1
            val k = QuadWarpGpu.gaussKernel(n, sigma)
            val r = n / 2
            val tmp = IntArray(w * h * 4)
            for (y in 0 until h) for (x in 0 until w) for (c in 0 until 4) {
                var s = 0
                for (i in 0 until n) s += k[i] * (px[(y * w + (x + i - r).coerceIn(0, w - 1)) * 4 + c].toInt() and 0xFF)
                tmp[(y * w + x) * 4 + c] = s
            }
            for (y in 0 until h) for (x in 0 until w) for (c in 0 until 4) {
                var s = 0L
                for (j in 0 until n) s += k[j].toLong() * tmp[((y + j - r).coerceIn(0, h - 1) * w + x) * 4 + c]
                val v = ((s + 32768) shr 16).coerceAtMost(255).toInt()
                val o = out[(y * w + x) * 4 + c].toInt() and 0xFF
                if (v != o) throw AssertionError("sigma=$sigma n=$n kernel=${k.toList()} at ($x,$y,$c): mine $v opencv $o")
            }
            checked++
            sigma += 0.0005
        }
        println("Gaussian: $checked sigmas identical to OpenCV")
        src.release(); dst.release()
    }

    @Test
    fun gpuQuadWarpMatchesOpenCv() {
        val dir = System.getenv("YAPS_PARITY_DIR").orEmpty()
        assumeTrue("Set YAPS_PARITY_DIR", dir.isNotBlank())
        OpenCVLoader.initLocal()
        assumeTrue(NativeCvBridge.ensureInitialized() && QuadWarpGpu.available)
        val engine = PerspectiveWarpEngine()
        val json = Json { ignoreUnknownKeys = true }
        val scans = File(dir, "scans").listFiles { f -> File(f, "project.json").isFile }!!.sortedBy { it.name }
        var checked = 0
        val diffs = mutableListOf<String>()
        for (scan in scans) {
            val pages = json.decodeFromString(ProjectManifest.serializer(), File(scan, "project.json").readText()).activePages()
            for (page in pages.take(4)) {
                val quads = listOf(page.crop.resolvedActiveQuad(), NormalizedQuad.FULL_FRAME)
                for (quad in quads) for (dim in listOf(3600, 2339, 1800, 1200, 900)) {
                    val (roi, q) = BitmapDecodeUtils.decodeRegionForQuad(File(scan, page.sourceFile), quad, dim) ?: continue
                    val unskew = page.crop.textUnskew.takeIf {
                        !page.crop.manualEdited && page.crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID &&
                            it.reliable && it.homography3x3.size == 9
                    }
                    for (rot in listOf(0, 90, 180, 270)) {
                        PerspectiveWarpEngine.desktopQuadWarpHook = null
                        val ref = engine.warpDocument(roi, q, rot, page.cameraIntrinsics, unskew, dim)
                        PerspectiveWarpEngine.desktopQuadWarpHook = QuadWarpGpu
                        val gpu = engine.warpDocument(roi, q, rot, page.cameraIntrinsics, unskew, dim)
                        if (ref.width != gpu.width || ref.height != gpu.height || crc(ref) != crc(gpu)) {
                            diffs += "${scan.name}/${page.pageId} dim=$dim rot=$rot ${ref.width}x${ref.height}"
                        }
                        checked++
                        ref.recycle(); gpu.recycle()
                    }
                    roi.recycle()
                }
            }
        }
        println("quad warp: $checked GPU warps compared, ${diffs.size} differ")
        diffs.take(20).forEach { println("  DIFF $it") }
        assertThat(diffs).isEmpty()
    }
}
