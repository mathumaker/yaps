package io.github.mathumaker.yaps.desktop.engine

import android.graphics.Bitmap
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The SIMD TurboJPEG encoder must write the exact bytes OpenCV imencode wrote before (same libjpeg
 * defaults), so switching encoders changes nothing in processed/ JPEGs or PDF layers.
 */
class PcJpegEncodeEquivalenceTest {
    @Test
    fun turboJpegBytesEqualOpenCvBytes() {
        val dir = System.getenv("YAPS_PARITY_DIR").orEmpty()
        assumeTrue("Set YAPS_PARITY_DIR", dir.isNotBlank())
        check(NativeCvBridge.ensureInitialized())
        assumeTrue("turbojpeg.dll not found", TurboJpeg.encodeAvailable)
        val json = Json { ignoreUnknownKeys = true }
        val scans = File(dir, "scans").listFiles { f -> File(f, "project.json").isFile }!!.sortedBy { it.name }
        var checked = 0
        for (scan in scans) {
            val pages = json.decodeFromString(ProjectManifest.serializer(), File(scan, "project.json").readText()).activePages()
            for (page in pages.take(3)) {
                val full = BitmapDecodeUtils.decodeSubsampled(File(scan, page.sourceFile), maxDim = 3600) ?: continue
                // Odd sizes exercise partial MCUs; small sizes match MRC layers.
                val odd = Bitmap.createScaledBitmap(full, full.width / 3 + 1, full.height / 3 + 3, true)
                for (bmp in listOf(full, odd)) {
                    for (q in listOf(38, 52, 58, 72, 88, 95)) {
                        val ref = ByteArrayOutputStream().also { ImageCodecs.encodeJpegOpenCv(bmp, q, it) }.toByteArray()
                        val simd = TurboJpeg.encode(bmp.buf(), bmp.width, bmp.height, bmp.rowBytes, q)
                        assertThat(simd).isEqualTo(ref)
                        checked++
                    }
                }
                odd.recycle()
                full.recycle()
            }
        }
        println("JPEG encode: $checked TurboJPEG streams byte-identical to OpenCV imencode")
        assertThat(checked).isGreaterThan(0)
    }
}
