package io.github.mathumaker.yaps

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.cv.DocumentFilterEngine
import io.github.mathumaker.yaps.core.cv.FingerRemovalEngine
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import kotlinx.serialization.json.Json
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Reference renders for the PC parity check (desktop/engine `PcParityTest`).
 *
 * For the scans staged under `<externalFiles>/yaps_export_bench/` it renders the first pages of
 * each scan exactly like `PagePipelineOrchestrator.renderBitmapFromSourceForExport` (ROI decode ->
 * warp incl. text-unskew / mesh -> finger inpaint -> filter, 3508 px) and writes lossless PNGs of
 * the warp and of the final page to `yaps_export_bench/parity_dump/`.
 */
@RunWith(AndroidJUnit4::class)
class PcParityDumpInstrumentedTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val warpEngine = PerspectiveWarpEngine()
    private val fingerEngine = FingerRemovalEngine()
    private val filterEngine = DocumentFilterEngine()

    @Test
    fun dumpReferenceRenders() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertThat(NativeCvBridge.ensureInitialized()).isTrue()
        val root = File(context.getExternalFilesDir(null), "yaps_export_bench")
        val scans = root.listFiles { f -> File(f, "project.json").isFile }?.sortedBy { it.name }.orEmpty()
        Assume.assumeTrue("No staged scans under $root", scans.isNotEmpty())
        val out = File(root, "parity_dump").apply { deleteRecursively(); mkdirs() }
        var written = 0
        for (scanDir in scans) {
            val manifest = json.decodeFromString(ProjectManifest.serializer(), File(scanDir, "project.json").readText())
            for (page in manifest.activePages().take(PAGES_PER_SCAN)) {
                val warped = renderWarped(scanDir, page, MAX_DIM) ?: continue
                save(warped, File(out, "${scanDir.name}__${page.pageId}__warp.png"))
                var refined = warped
                val maskRel = page.refine.maskFile
                if (page.refine.enabled && maskRel != null) {
                    BitmapDecodeUtils.loadAlphaMaskPng(File(scanDir, maskRel))?.let { mask ->
                        refined = fingerEngine.inpaintFingers(warped, mask, page.refine.method)
                        mask.recycle()
                    }
                }
                val filtered = filterEngine.applyFilter(refined, page.filter)
                save(filtered, File(out, "${scanDir.name}__${page.pageId}__final.png"))
                written++
                if (filtered !== refined) filtered.recycle()
                if (refined !== warped) refined.recycle()
                warped.recycle()
            }
        }
        assertThat(written).isGreaterThan(0)
    }

    /** Mirror of PagePipelineOrchestrator.renderWarpedCroppedBitmap. */
    private fun renderWarped(scanDir: File, page: PageEntry, maxDim: Int): Bitmap? {
        val src = File(scanDir, page.sourceFile).takeIf { it.isFile } ?: return null
        val mesh = page.crop.dewarpMesh?.takeIf { it.isValid() }
        if (mesh != null) {
            val (roi, adjusted) = BitmapDecodeUtils.decodeRegionForMesh(src, mesh, maxDim) ?: return null
            return warpEngine.warpDocumentWithMesh(roi, adjusted, maxDim).also { roi.recycle() }
        }
        val (roi, remapped) = BitmapDecodeUtils.decodeRegionForQuad(src, page.crop.resolvedActiveQuad(), maxDim)
            ?: return null
        val unskew = page.crop.textUnskew.takeIf {
            !page.crop.manualEdited &&
                page.crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID &&
                it.reliable && it.homography3x3.size == 9
        }
        return warpEngine.warpDocument(
            source = roi,
            quad = remapped,
            rotationDegrees = page.rotationDegrees,
            intrinsics = page.cameraIntrinsics,
            textUnskew = unskew,
            maxOutputDim = maxDim,
        ).also { roi.recycle() }
    }

    private fun save(bmp: Bitmap, file: File) {
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val PAGES_PER_SCAN = 4
        const val MAX_DIM = 3508
    }
}
