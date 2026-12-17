package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.cv.MrcCodecEngine
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32

/**
 * Fingerprints every MRC output (packed mask, CCITT G4 stream, background, foreground, stats) for
 * all staged pages rendered at export size. `YAPS_MRC_RECORD=1` writes `mrc_ref.txt`; otherwise the
 * run must match it exactly (proves a scheduling change to segmentMrc3Layer is bit-identical).
 */
class PcMrcFingerprintTest {
    private fun crc(b: ByteArray) = CRC32().apply { update(b) }.value
    private fun crc(bmp: Bitmap?): Long {
        if (bmp == null) return -1
        val buf = ByteBuffer.allocate(bmp.byteCount)
        bmp.copyPixelsToBuffer(buf)
        return crc(buf.array())
    }

    @Test
    fun mrcOutputsMatchReference() = runBlocking {
        val dir = System.getenv("YAPS_PARITY_DIR").orEmpty()
        assumeTrue("Set YAPS_PARITY_DIR", dir.isNotBlank())
        check(NativeCvBridge.ensureInitialized())
        val json = Json { ignoreUnknownKeys = true }
        val scans = File(dir, "scans").listFiles { f -> File(f, "project.json").isFile }!!.sortedBy { it.name }
        val byId = scans.associateBy { json.decodeFromString(ProjectManifest.serializer(), File(it, "project.json").readText()).projectId }
        val mrc = MrcCodecEngine()
        val lines = mutableListOf<String>()
        var mrcMs = 0L
        DesktopPipeline(File(dir, "pc_app"), { byId[it] }).use { p ->
            for ((id, scanDir) in byId) {
                for (page in p.repository.loadManifest(id)!!.activePages()) {
                    val bmp = p.orchestrator.renderBitmapFromSourceForExport(id, page, maxOutputDim = 2339)!!
                    val t = System.currentTimeMillis()
                    val r = mrc.segmentMrc3Layer(bmp)
                    mrcMs += System.currentTimeMillis() - t
                    lines += "${scanDir.name}/${page.pageId} mask=${crc(r.packed1BitMask)} g4=${crc(r.ccittG4MaskStream)} " +
                        "bg=${crc(r.backgroundBitmap)} fg=${crc(r.foregroundBitmap)} mono=${r.isMonochromeInk} ink=${r.inkPixelCount} " +
                        "photo=${r.photoAreaPercent} meanInk=${r.meanInkRgb}"
                    r.recycleBitmaps()
                    bmp.recycle()
                }
            }
        }
        println("MRC segmentation total ${mrcMs} ms for ${lines.size} pages")
        val ref = File(dir, "mrc_ref.txt")
        if (System.getenv("YAPS_MRC_RECORD") == "1") {
            ref.writeText(lines.joinToString("\n"))
            println("recorded ${lines.size} MRC fingerprints")
        } else {
            assertThat(lines).containsExactlyElementsIn(ref.readLines()).inOrder()
        }
    }
}
