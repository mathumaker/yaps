package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.cv.DocumentFilterEngine
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Dev tool (opt-in): for every page whose `<scan>__<pageId>` contains one of the comma-separated
 * `YAPS_STUDY_PAGES` substrings, renders the warped page at 1600 px and the page's filter with
 * Deshadow ON and OFF, side by side, into `YAPS_STUDY_DIR/deshadow/<tag>/`. `YAPS_STUDY_TAG`
 * names the run (e.g. before / after) so builds can be compared.
 */
class PcDeshadowStudy {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun renderDeshadowOnStudyPages() = runBlocking {
        val dir = System.getenv("YAPS_STUDY_DIR").orEmpty()
        val wanted = System.getenv("YAPS_STUDY_PAGES").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        assumeTrue("Set YAPS_STUDY_DIR and YAPS_STUDY_PAGES", dir.isNotBlank() && wanted.isNotEmpty())
        val tag = System.getenv("YAPS_STUDY_TAG").orEmpty().ifBlank { "run" }
        val root = File(dir)
        val scans = File(root, "scans").listFiles { f -> File(f, "project.json").isFile }.orEmpty()
        val byId = scans.associateBy { json.decodeFromString(ProjectManifest.serializer(), File(it, "project.json").readText()).projectId }
        val out = File(root, "deshadow/$tag").apply { mkdirs() }
        val filters = DocumentFilterEngine()
        var ms = 0L
        var n = 0
        DesktopPipeline(File(root, "pc_app"), { byId[it] }).use { pipeline ->
            for ((projectId, scanDir) in byId) {
                val manifest = pipeline.repository.loadManifest(projectId) ?: continue
                for (page in manifest.activePages()) {
                    val base = "${scanDir.name}__${page.pageId}"
                    if (wanted.none { base.contains(it) }) continue
                    val warp = pipeline.orchestrator.renderWarpedCroppedBitmap(projectId, page, maxDim = 1600) ?: continue
                    val filterId = if (page.filter.filterId == DocumentFilterId.DEEP_DESHADOW) DocumentFilterId.MAGIC_COLOR else page.filter.filterId
                    val off = filters.applyFilter(warp, page.filter.copy(filterId = filterId, deshadowEnabled = false))
                    val t = System.nanoTime()
                    val on = filters.applyFilter(warp, page.filter.copy(filterId = filterId, deshadowEnabled = true))
                    ms += (System.nanoTime() - t) / 1_000_000
                    n++
                    ImageIO.write(sideBySide(warp, off, on), "jpg", File(out, "$base.jpg"))
                    ImageIO.write(toImage(on), "png", File(out, "${base}__on.png"))
                    warp.recycle(); off.recycle(); on.recycle()
                }
            }
        }
        println("deshadow[$tag]: $n pages, ${if (n > 0) ms / n else 0} ms/page")
    }

    private fun toImage(b: Bitmap): BufferedImage {
        val img = BufferedImage(b.width, b.height, BufferedImage.TYPE_INT_RGB)
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        img.setRGB(0, 0, b.width, b.height, px, 0, b.width)
        return img
    }

    private fun sideBySide(vararg bs: Bitmap): BufferedImage {
        val w = bs.sumOf { it.width }
        val h = bs.maxOf { it.height }
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        var x0 = 0
        for (b in bs) {
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            img.setRGB(x0, 0, b.width, b.height, px, 0, b.width)
            x0 += b.width
        }
        return img
    }
}
