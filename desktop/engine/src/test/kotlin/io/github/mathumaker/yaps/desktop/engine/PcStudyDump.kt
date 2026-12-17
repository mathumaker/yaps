package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Dev tool (opt-in): renders the warped, cropped page exactly as the editor's Refine stage sees it
 * (the space the finger masks live in) for every page of every scan under `YAPS_STUDY_DIR/scans`,
 * next to a copy of its mask, into `YAPS_STUDY_DIR/study/`. Used to tune CV against the user's
 * real hand-edited masks. `YAPS_STUDY_DIM` = long side (default 1024, the detector's input).
 */
class PcStudyDump {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun dumpWarpedPagesAndMasks() = runBlocking {
        val dir = System.getenv("YAPS_STUDY_DIR").orEmpty()
        assumeTrue("Set YAPS_STUDY_DIR", dir.isNotBlank())
        val dim = System.getenv("YAPS_STUDY_DIM")?.toIntOrNull() ?: 1024
        val root = File(dir)
        val scans = File(root, "scans").listFiles { f -> File(f, "project.json").isFile }.orEmpty()
        val byId = scans.associateBy { json.decodeFromString(ProjectManifest.serializer(), File(it, "project.json").readText()).projectId }
        val out = File(root, "study").apply { mkdirs() }
        DesktopPipeline(File(root, "pc_app"), { byId[it] }).use { pipeline ->
            for ((projectId, scanDir) in byId) {
                val manifest = pipeline.repository.loadManifest(projectId) ?: continue
                for (page in manifest.activePages()) {
                    val base = "${scanDir.name}__${page.pageId}"
                    val target = File(out, "${base}__warp$dim.png")
                    if (!target.isFile) {
                        val warp = runCatching { pipeline.orchestrator.renderWarpedCroppedBitmap(projectId, page, maxDim = dim) }
                            .getOrNull() ?: continue
                        ImageIO.write(toImage(warp), "png", target)
                        warp.recycle()
                    }
                    page.refine.maskFile?.let { rel ->
                        val m = File(scanDir, rel)
                        if (m.isFile) m.copyTo(File(out, "${base}__mask${if (page.refine.maskManuallyEdited) "_manual" else "_auto"}.png"), overwrite = true)
                    }
                }
                println("study: ${scanDir.name} done")
            }
        }
    }

    private fun toImage(b: Bitmap): BufferedImage {
        val img = BufferedImage(b.width, b.height, BufferedImage.TYPE_INT_RGB)
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        img.setRGB(0, 0, b.width, b.height, px, 0, b.width)
        return img
    }
}
