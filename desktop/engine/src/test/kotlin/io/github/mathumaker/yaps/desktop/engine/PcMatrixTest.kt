package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.cv.DocumentFilterEngine
import io.github.mathumaker.yaps.core.cv.FingerRemovalEngine
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * The phone's 180-entry fingerprint matrix (ExportSpeedBenchmarkInstrumentedTest
 * #realScans_filterAndWarpMatrix_fingerprints) on the PC: every filter x Deshadow on/off x
 * default/tuned intensity-contrast-brightness, mesh + quad warps at 3600/1800/900, all inpaint
 * methods. Compared entry by entry with the emulator's `matrix_ref.json` in YAPS_PARITY_DIR.
 * Runs with the GPU tone pass when available (YAPS_GPU=0 forces the CPU).
 */
class PcMatrixTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val warpEngine = PerspectiveWarpEngine()
    private val fingerEngine = FingerRemovalEngine()
    private val filterEngine = DocumentFilterEngine()

    private fun pixelCrc(bmp: Bitmap): Long {
        val buf = ByteBuffer.allocate(bmp.byteCount)
        bmp.copyPixelsToBuffer(buf)
        return CRC32().apply { update(buf.array(), 0, buf.position()) }.value
    }

    @Test
    fun matrixMatchesThePhoneEngine() {
        val dir = System.getenv("YAPS_PARITY_DIR").orEmpty()
        assumeTrue("Set YAPS_PARITY_DIR", dir.isNotBlank() && File(dir, "matrix_ref.json").isFile)
        check(NativeCvBridge.ensureInitialized())
        val ref = json.parseToJsonElement(File(dir, "matrix_ref.json").readText()) as JsonObject
        val out = linkedMapOf<String, Long>()
        val scans = File(dir, "scans").listFiles { f -> File(f, "project.json").isFile }!!.sortedBy { it.name }
        val t0 = System.currentTimeMillis()
        for (scanDir in scans) {
            val pages = json.decodeFromString(ProjectManifest.serializer(), File(scanDir, "project.json").readText()).activePages()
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
                        BitmapDecodeUtils.loadAlphaMaskPng(File(scanDir, maskRel))?.let { mask ->
                            for (method in FingerRemovalMethod.entries) {
                                val inp = fingerEngine.inpaintFingers(warped, mask, method)
                                out["${scanDir.name}/${page.pageId}/inpaint$dim/${method.name}"] = pixelCrc(inp)
                                inp.recycle()
                            }
                            mask.recycle()
                        }
                    }
                    if (dim == 1800) {
                        for (filterId in DocumentFilterId.entries) {
                            for (deshadow in listOf(false, true)) {
                                for ((tag, cfg) in listOf(
                                    "base" to FilterConfig(filterId = filterId, deshadowEnabled = deshadow),
                                    "tuned" to FilterConfig(filterId = filterId, intensity = 0.7f, contrast = 0.3f, brightness = -0.2f, deshadowEnabled = deshadow),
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
        val missing = ref.keys - out.keys
        val differ = out.filter { (k, v) -> ref[k]?.jsonPrimitive?.long?.let { it != v } == true }.keys
        println("matrix: ${out.size} entries in ${System.currentTimeMillis() - t0} ms; differ=${differ.size} missing=${missing.size} (GPU=${System.getenv("YAPS_GPU")})")
        differ.forEach { println("  DIFF $it") }
        assertThat(missing).isEmpty()
        assertThat(differ).isEmpty()
    }

    private fun warpOnly(src: File, page: PageEntry, maxDim: Int): Bitmap? {
        val mesh = page.crop.dewarpMesh?.takeIf { it.isValid() }
        return if (mesh != null) {
            val (roi, adjusted) = BitmapDecodeUtils.decodeRegionForMesh(src, mesh, maxDim) ?: return null
            warpEngine.warpDocumentWithMesh(roi, adjusted, maxDim).also { roi.recycle() }
        } else {
            val (roi, remapped) = BitmapDecodeUtils.decodeRegionForQuad(src, page.crop.resolvedActiveQuad(), maxDim) ?: return null
            warpEngine.warpDocument(roi, remapped, page.rotationDegrees, page.cameraIntrinsics, null, maxDim).also { roi.recycle() }
        }
    }
}
