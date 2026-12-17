package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.cv.ContentIsolationEngine
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Dev tool (opt-in): runs the native Isolate Content engine over every `*__warp1024.png` that
 * [PcStudyDump] wrote to `YAPS_STUDY_DIR/study/` and saves `*__iso.png` (255 = remove) next to it,
 * for scoring against the user's hand-edited masks and visual review.
 */
class PcIsolateStudy {
    @Test
    fun isolateEveryStudyPage() {
        val dir = System.getenv("YAPS_STUDY_DIR").orEmpty()
        assumeTrue("Set YAPS_STUDY_DIR", dir.isNotBlank())
        check(NativeCvBridge.ensureInitialized())
        val engine = ContentIsolationEngine()
        val pages = File(dir, "study").listFiles { f -> f.name.endsWith("__warp1024.png") }.orEmpty().sorted()
        var totalMs = 0L
        var found = 0
        for (f in pages) {
            val img = ImageIO.read(f)
            val px = img.getRGB(0, 0, img.width, img.height, null, 0, img.width)
            val bmp = Bitmap.createBitmap(px, img.width, img.height, Bitmap.Config.ARGB_8888)
            val t = System.nanoTime()
            val r = engine.isolateContent(bmp, maskMaxDim = 512)
            totalMs += (System.nanoTime() - t) / 1_000_000
            if (r.found) found++
            val m = r.maskBitmap
            val out = BufferedImage(m.width, m.height, BufferedImage.TYPE_BYTE_GRAY)
            for (y in 0 until m.height) for (x in 0 until m.width) {
                val a = (m.getPixel(x, y) ushr 24) and 0xFF
                out.raster.setSample(x, y, 0, a)
            }
            ImageIO.write(out, "png", File(f.path.replace("__warp1024.png", "__iso.png")))
            bmp.recycle(); m.recycle()
        }
        println("isolate: ${pages.size} pages, found=$found, ${totalMs / pages.size.coerceAtLeast(1)} ms/page")
    }
}
