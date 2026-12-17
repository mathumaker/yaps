package io.github.mathumaker.yaps

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.cv.DocumentBoxDetector
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.cv.SnapSegmentSource
import io.github.mathumaker.yaps.core.cv.SnapTargetField
import io.github.mathumaker.yaps.core.model.CropCandidate
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Wave 8 box-detection regression bench.
 *
 * 1. Synthetic scene (always runs): a text-dense page on a wooden-looking desk with a dark
 *    illustration and long ruled text lines. The #1 box must be the page, not a text line or
 *    the illustration.
 * 2. Real hand-corrected phone scans (runs when staged): `<externalFiles>/yaps_box_bench/bench.json`
 *    lists source JPEGs + the user's own final crop quads. Legacy vs [DocumentBoxDetector]
 *    primary path are scored by top-1 / best-of-4 IoU and written to `bench_result.json`.
 */
@RunWith(AndroidJUnit4::class)
class BoxDetectionBenchmarkInstrumentedTest {

    private lateinit var context: Context
    private val boxDetector = DocumentBoxDetector()

    @Serializable
    data class BenchEntry(val name: String, val file: String, val gt: List<List<Float>>)

    @Serializable
    data class BenchRow(
        val name: String,
        val legacyTop1: Float,
        val legacyBest4: Float,
        val newTop1: Float,
        val newBest4: Float,
        val refinedTop1: Float,
        val legacyMs: Long,
        val newMs: Long,
        val newQuads: List<List<Float>>,
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        assertThat(NativeCvBridge.ensureInitialized()).isTrue()
    }

    @Test
    fun syntheticTextDensePage_topCandidateIsThePageNotTextOrFigure() {
        val w = 1200
        val h = 900
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(112, 78, 52)) // brown desk
        val page = NormalizedQuad(
            NormalizedPoint(0.20f, 0.12f),
            NormalizedPoint(0.80f, 0.15f),
            NormalizedPoint(0.78f, 0.90f),
            NormalizedPoint(0.22f, 0.88f),
        )
        val paperPaint = Paint().apply { color = Color.rgb(236, 234, 226); isAntiAlias = true }
        c.drawPath(quadPath(page, w, h), paperPaint)
        // dense dark text rows (the legacy detector's favourite false edges)
        val ink = Paint().apply { color = Color.rgb(30, 30, 30); isAntiAlias = true }
        var y = 0.20f
        while (y < 0.82f) {
            var x = 0.27f
            while (x < 0.72f) {
                val wl = 0.012f + ((x * 997 + y * 131) % 0.03f)
                c.drawRect((x * w), (y * h), ((x + wl) * w), (y * h + 7), ink)
                x += wl + 0.008f
            }
            y += 0.022f
        }
        // dark illustration block inside the page
        val fig = Paint().apply { color = Color.rgb(70, 70, 75) }
        c.drawRect(0.36f * w, 0.30f * h, 0.62f * w, 0.52f * h, fig)
        try {
            val cands = boxDetector.detectCandidates(bmp, maxCandidates = 4)
            assertThat(cands).isNotEmpty()
            val top = cands.first()
            Log.i(TAG, "synthetic top1 IoU=${top.quad.iouWith(page)} quad=${top.quad}")
            assertThat(top.quad.iouWith(page)).isAtLeast(0.90f)
            for (cand in cands) {
                assertThat(cand.quad.isConvex()).isTrue()
            }
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun snapField_keepsPageBordersAndDropsTextRowSegments() {
        val w = 1200
        val h = 900
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(112, 78, 52))
        val page = NormalizedQuad(
            NormalizedPoint(0.15f, 0.10f),
            NormalizedPoint(0.85f, 0.10f),
            NormalizedPoint(0.85f, 0.92f),
            NormalizedPoint(0.15f, 0.92f),
        )
        c.drawPath(quadPath(page, w, h), Paint().apply { color = Color.rgb(236, 234, 226) })
        // long, continuous ruled text rows: exactly what used to become magnetic snap targets
        val ink = Paint().apply { color = Color.rgb(25, 25, 25) }
        var y = 0.20f
        while (y < 0.84f) {
            c.drawRect(0.22f * w, y * h, 0.78f * w, y * h + 3f, ink)
            y += 0.05f
        }
        try {
            val field = SnapTargetField.buildFromBitmap(bmp)
            val ed = field.segments.filter { it.source == SnapSegmentSource.EDLINES }
            val interior = ed.filter {
                val mx = (it.x1 + it.x2) / 2
                val my = (it.y1 + it.y2) / 2
                mx in 0.20f..0.80f && my in 0.17f..0.86f
            }
            val border = ed.filter {
                val mx = (it.x1 + it.x2) / 2
                val my = (it.y1 + it.y2) / 2
                kotlin.math.abs(mx - 0.15f) < 0.02f || kotlin.math.abs(mx - 0.85f) < 0.02f ||
                    kotlin.math.abs(my - 0.10f) < 0.02f || kotlin.math.abs(my - 0.92f) < 0.02f
            }
            Log.i(TAG, "snap EDLINES kept=${ed.size} interior=${interior.size} border=${border.size}")
            assertThat(interior).isEmpty()
            assertThat(border.size).isAtLeast(3)
            assertThat(field.gradientField).isNotNull()
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun realHandCorrectedScans_newDetectorBeatsLegacy() {
        val dir = File(context.getExternalFilesDir(null), "yaps_box_bench")
        val manifest = File(dir, "bench.json")
        Assume.assumeTrue("Box bench not staged at ${dir.absolutePath}", manifest.isFile)
        val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
        val entries = json.decodeFromString<List<BenchEntry>>(manifest.readText())
        assertThat(entries).isNotEmpty()

        val rows = mutableListOf<BenchRow>()
        for (e in entries) {
            val file = File(dir, e.file)
            val bmp = BitmapDecodeUtils.decodeSubsampled(file, maxDim = 1440) ?: continue
            try {
                val gt = NormalizedQuad(
                    NormalizedPoint(e.gt[0][0], e.gt[0][1]),
                    NormalizedPoint(e.gt[1][0], e.gt[1][1]),
                    NormalizedPoint(e.gt[2][0], e.gt[2][1]),
                    NormalizedPoint(e.gt[3][0], e.gt[3][1]),
                )
                val t0 = System.nanoTime()
                val legacy = boxDetector.detectCandidatesLegacy(bmp, 4)
                val t1 = System.nanoTime()
                val fresh = boxDetector.detectWithPageQuadDetector(bmp, 4)
                val t2 = System.nanoTime()
                val refined = boxDetector.detectWithPageQuadDetector(bmp, 4, refineEdges = true)
                fun top1(l: List<CropCandidate>) = l.firstOrNull()?.quad?.iouWith(gt) ?: 0f
                fun best4(l: List<CropCandidate>) = l.maxOfOrNull { it.quad.iouWith(gt) } ?: 0f
                rows += BenchRow(
                    name = e.name,
                    legacyTop1 = top1(legacy),
                    legacyBest4 = best4(legacy),
                    newTop1 = top1(fresh),
                    newBest4 = best4(fresh),
                    refinedTop1 = top1(refined),
                    legacyMs = (t1 - t0) / 1_000_000,
                    newMs = (t2 - t1) / 1_000_000,
                    newQuads = fresh.map { q -> q.quad.asList().flatMap { listOf(it.x, it.y) } },
                )
                Log.i(TAG, "${e.name}: legacy=${rows.last().legacyTop1} new=${rows.last().newTop1} refined=${rows.last().refinedTop1} ms=${rows.last().newMs}")
            } finally {
                bmp.recycle()
            }
        }
        File(dir, "bench_result.json").writeText(json.encodeToString(rows))
        val legacyMean = rows.map { it.legacyTop1 }.average()
        val newMean = rows.map { it.newTop1 }.average()
        val refinedMean = rows.map { it.refinedTop1 }.average()
        val summary = "BOX BENCH n=${rows.size} legacy top1=%.3f best4=%.3f | new top1=%.3f best4=%.3f | new+nativeRefine top1=%.3f | new median ms=%d".format(
            legacyMean,
            rows.map { it.legacyBest4 }.average(),
            newMean,
            rows.map { it.newBest4 }.average(),
            refinedMean,
            rows.map { it.newMs }.sorted()[rows.size / 2],
        )
        Log.i(TAG, summary)
        println(summary)
        assertThat(rows.size).isEqualTo(entries.size)
        assertThat(newMean).isGreaterThan(legacyMean)

        // Visual QA dump: production top-1 box (cyan) vs user crop (green), and native snap
        // EDLines kept (green) / dropped as text (red), as produced by the editor's snap field.
        val vizDir = File(dir, "viz").apply { mkdirs() }
        for (e in entries) {
            val bmp = BitmapDecodeUtils.decodeSubsampled(File(dir, e.file), maxDim = 720) ?: continue
            val out = bmp.copy(Bitmap.Config.ARGB_8888, true)
            try {
                val cw = out.width.toFloat()
                val ch = out.height.toFloat()
                val canvas = Canvas(out)
                val stroke = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 3f; isAntiAlias = true }
                val raw = NativeCvBridge.nativeExtractSnapLines(bmp, 512, 0.08f)
                val rgba = org.opencv.core.Mat()
                val analysis = try {
                    org.opencv.android.Utils.bitmapToMat(bmp, rgba)
                    io.github.mathumaker.yaps.core.cv.PageQuadDetector().analyzeSnapTargets(rgba, raw, 256)
                } finally {
                    rgba.release()
                }
                for (i in 0 until raw.size / 7) {
                    stroke.color = if (analysis?.keep?.get(i) == true) Color.GREEN else Color.RED
                    canvas.drawLine(raw[i * 7] * cw, raw[i * 7 + 1] * ch, raw[i * 7 + 2] * cw, raw[i * 7 + 3] * ch, stroke)
                }
                val top = boxDetector.detectCandidates(bmp, 4).firstOrNull()
                val gtQ = NormalizedQuad(
                    NormalizedPoint(e.gt[0][0], e.gt[0][1]), NormalizedPoint(e.gt[1][0], e.gt[1][1]),
                    NormalizedPoint(e.gt[2][0], e.gt[2][1]), NormalizedPoint(e.gt[3][0], e.gt[3][1]),
                )
                stroke.color = Color.rgb(0, 200, 0); stroke.strokeWidth = 2f
                canvas.drawPath(quadPath(gtQ, out.width, out.height), stroke)
                if (top != null) {
                    stroke.color = Color.CYAN; stroke.strokeWidth = 4f
                    canvas.drawPath(quadPath(top.quad, out.width, out.height), stroke)
                }
                BitmapDecodeUtils.compressJpegToFile(out, File(vizDir, "${e.name}.jpg"), 85)
            } finally {
                out.recycle()
                bmp.recycle()
            }
        }
    }

    private fun quadPath(q: NormalizedQuad, w: Int, h: Int): Path = Path().apply {
        val p = q.asList()
        moveTo(p[0].x * w, p[0].y * h)
        for (i in 1 until 4) lineTo(p[i].x * w, p[i].y * h)
        close()
    }

    companion object {
        private const val TAG = "YapsBoxBench"
    }
}
