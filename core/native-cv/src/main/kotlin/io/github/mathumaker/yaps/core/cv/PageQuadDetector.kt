/*
 * YAPS — Text-Suppressed, Region-Verified Page Quad Detector (Apache-2.0)
 *
 * Why this exists:
 *   The legacy 3-stream boxer ran edge/line extraction on the RAW image, so every printed text
 *   row, table rule and illustration frame produced long straight "edges". Its scorer rewarded
 *   raw gradient energy, so on real book photos the #1 box was regularly a text line, an inner
 *   picture frame, or a frame-glued desk box (top-1 mean IoU 0.68 vs the user's own crops on 40
 *   hand-corrected pages).
 *
 * Pipeline (all at <= 512 px work resolution):
 *   1. Text suppression: morphological CLOSE on Lab-L with a ~2.2% elliptical kernel erases dark
 *      1-6 px glyph strokes while keeping page/desk/shadow boundaries intact.
 *   2. Line hypotheses: Canny + HoughLinesP on the text-suppressed L, merged into infinite lines,
 *      split into two orthogonal families (dominant orientation mod 90 deg), plus weak frame rails.
 *   3. Gutter (book spine) lines: directional CLOSE along each family's line direction removes
 *      text (short across that direction) but keeps long thin creases; the family with the lower
 *      valley energy is the cross-text one, and its valley map V supplies spine lines + support.
 *   4. Line-quad scoring: every side is sampled 32x; a sample is supported when the text-suppressed
 *      Lab colour differs across it (step) or it lies on a spine valley. Quads also earn a
 *      paper-margin term (bright low-chroma ring just inside) and an inside-brighter polarity term.
 *   5. Region proposals: bright low-chroma "paper" mask cut by the text-free edge map; connected
 *      components -> convex hull (bridges finger notches) -> 4-gon by greedy min-area vertex
 *      collapse. Ranked by hull area, centrality, solidity and frame contact.
 *   6. Fusion: each of the top-3 regions picks the best-supported line quad that agrees with it
 *      (IoU >= 0.75) for exact straight edges, else keeps its hull quad; the strongest pure line
 *      quads fill any remaining slots.
 *
 * Offline result on the same 40 pages: top-1 mean IoU 0.86 (30/40 >= 0.80), best-of-4 0.91.
 */
package io.github.mathumaker.yaps.core.cv

import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class PageQuadDetector {

    data class Detection(
        val quad: NormalizedQuad,
        /** Unified 0..1 confidence (monotone with the internal ranking). */
        val confidence: Float,
        /** True when the quad came from a paper-region proposal (vs a pure line hypothesis). */
        val fromRegion: Boolean,
    )

    private class Line(
        val a: Double,
        val b: Double,
        val c: Double,
        /** Normal angle in [0, PI). */
        val th: Double,
        var len: Double,
        val rail: Boolean,
    )

    private class LineQuad(
        val q: DoubleArray, // 8 doubles, TL TR BR BL in work pixels
        val s: Double,
        val paper: Double,
        val area: Double,
        val finalScore: Double,
        val nOuts: Int,
    )

    private class Planes(
        val w: Int,
        val h: Int,
        val fL: FloatArray,
        val fA: FloatArray,
        val fB: FloatArray,
        val lv: FloatArray,
        val v: FloatArray,
    )

    /**
     * Detects up to [maxResults] page quads in [rgba] (CV_8UC4 RGBA, any resolution, raw sensor
     * orientation). Returns an empty list when nothing plausible is found.
     */
    fun detect(rgba: Mat, maxResults: Int = 4): List<Detection> {
        val prep = prepare(rgba) ?: return emptyList()
        prep.use { p ->
            // 5. Region proposals (independent of line families)
            val regions = regionProposals(p.fL, p.fA, p.fB, p.edges, p.otsu, p.w, p.h)
            // 3 + 4. Line quads (needs dominant orientation & gutter map)
            val lineQuads = lineQuads(p.l, p.lines, p.fL, p.fA, p.fB, p.lv, p.otsu, p.w, p.h)
            // 6. Fusion
            return fuse(regions, lineQuads, p.w, p.h, maxResults)
        }
    }

    /** Text-free boundary analysis for the crop editor's magnetic edge snapper. */
    class SnapAnalysis(
        /** Per input segment: true when it sits on a real (non-text) boundary or a book spine. */
        val keep: BooleanArray,
        val fieldWidth: Int,
        val fieldHeight: Int,
        /** Interleaved [gx, gy] of the text-suppressed luminance, scaled like the native field. */
        val gradientField: FloatArray,
    )

    /**
     * Scores packed snap segments `[x1, y1, x2, y2, nx, ny, strength] * n` (normalized coords) on
     * the text-suppressed image and builds a text-free gradient field of max dimension [fieldMaxDim].
     */
    fun analyzeSnapTargets(rgba: Mat, packedSegments: FloatArray, fieldMaxDim: Int): SnapAnalysis? {
        val prep = prepare(rgba) ?: return null
        prep.use { p ->
            val real = p.lines.filter { !it.rail }
            val v = if (real.isEmpty()) FloatArray(p.w * p.h) else gutter(p.l, dominantAngle(real), p.w, p.h).v
            val planes = Planes(p.w, p.h, p.fL, p.fA, p.fB, p.lv, v)
            val n = packedSegments.size / 7
            val keep = BooleanArray(n)
            val d = D_OFF * max(p.w, p.h)
            val stats = DoubleArray(4)
            for (i in 0 until n) {
                val x1 = packedSegments[i * 7] * (p.w - 1.0)
                val y1 = packedSegments[i * 7 + 1] * (p.h - 1.0)
                val x2 = packedSegments[i * 7 + 2] * (p.w - 1.0)
                val y2 = packedSegments[i * 7 + 3] * (p.h - 1.0)
                // any reference point off the line works: the step test is symmetric
                val len = hypot(x2 - x1, y2 - y1).coerceAtLeast(1e-6)
                val cx = (x1 + x2) / 2 - (y2 - y1) / len
                val cy = (y1 + y2) / 2 + (x2 - x1) / len
                sideSupport(planes, x1, y1, x2, y2, cx, cy, d, 255.0, stats)
                val inside = 1.0 - stats[1]
                keep[i] = inside > 0 && stats[0] / inside >= SNAP_KEEP_SUPPORT
            }
            // text-free gradient field (same scaling as the native field: Scharr/16, /64, clamp)
            val fs = fieldMaxDim.coerceAtLeast(64).toDouble() / max(p.w, p.h)
            val fw = max(16, (p.w * fs).roundToInt())
            val fh = max(16, (p.h * fs).roundToInt())
            val small = Mat()
            val f32 = Mat()
            val gx = Mat()
            val gy = Mat()
            try {
                Imgproc.resize(p.lc, small, Size(fw.toDouble(), fh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                small.convertTo(f32, CvType.CV_32F)
                Imgproc.GaussianBlur(f32, f32, Size(3.0, 3.0), 0.0)
                Imgproc.Scharr(f32, gx, CvType.CV_32F, 1, 0)
                Imgproc.Scharr(f32, gy, CvType.CV_32F, 0, 1)
                Imgproc.GaussianBlur(gx, gx, Size(3.0, 3.0), 0.0)
                Imgproc.GaussianBlur(gy, gy, Size(3.0, 3.0), 0.0)
                val ax = FloatArray(fw * fh)
                val ay = FloatArray(fw * fh)
                gx.get(0, 0, ax)
                gy.get(0, 0, ay)
                val field = FloatArray(fw * fh * 2)
                val scale = 1.0f / 16f / 64f
                for (i in 0 until fw * fh) {
                    field[i * 2] = (ax[i] * scale).coerceIn(-1f, 1f)
                    field[i * 2 + 1] = (ay[i] * scale).coerceIn(-1f, 1f)
                }
                return SnapAnalysis(keep, fw, fh, field)
            } finally {
                small.release(); f32.release(); gx.release(); gy.release()
            }
        }
    }

    private class Prepared(
        val w: Int,
        val h: Int,
        val l: Mat,
        val lc: Mat,
        val edges: Mat,
        val fL: FloatArray,
        val fA: FloatArray,
        val fB: FloatArray,
        val lv: FloatArray,
        val otsu: Double,
        val lines: MutableList<Line>,
        private val owned: List<Mat>,
    ) : AutoCloseable {
        override fun close() {
            for (m in owned) m.release()
        }
    }

    /** Downscale, Lab, text suppression, planes and text-free line hypotheses. */
    private fun prepare(rgba: Mat): Prepared? {
        val maxDim = max(rgba.cols(), rgba.rows())
        if (maxDim < 32) return null
        val s = WORK.toDouble() / maxDim
        val w = max(32, (rgba.cols() * s).roundToInt())
        val h = max(32, (rgba.rows() * s).roundToInt())

        val small = Mat()
        val rgb = Mat()
        val lab = Mat()
        val chans = mutableListOf<Mat>()
        val lc = Mat()
        val am = Mat()
        val bm = Mat()
        val lvU8 = Mat()
        val edges = Mat()
        val kText = ellipse(max(5, (CLOSE_FRAC * WORK).roundToInt() or 1))
        val k5 = ellipse(5)
        var ok = false
        try {
            Imgproc.resize(rgba, small, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            when (small.channels()) {
                4 -> Imgproc.cvtColor(small, rgb, Imgproc.COLOR_RGBA2RGB)
                3 -> small.copyTo(rgb)
                else -> return null
            }
            Imgproc.cvtColor(rgb, lab, Imgproc.COLOR_RGB2Lab)
            Core.split(lab, chans)
            val l = chans[0]

            // 1. Text suppression
            morph(l, lc, Imgproc.MORPH_CLOSE, kText)
            Imgproc.medianBlur(chans[1], am, 5)
            Imgproc.medianBlur(chans[2], bm, 5)
            morph(l, lvU8, Imgproc.MORPH_CLOSE, k5)

            val fL = boxBlurToFloat(lc, 5)
            val fA = boxBlurToFloat(am, 5)
            val fB = boxBlurToFloat(bm, 5)
            val lv = boxBlurToFloat(lvU8, 3)
            val otsu = otsuThreshold(lc)

            // 2. Lines on text-free luminance
            val lines = detectLines(lc, edges, w, h)
            ok = true
            return Prepared(w, h, l, lc, edges, fL, fA, fB, lv, otsu, lines, listOf(l, lc, edges))
        } finally {
            small.release(); rgb.release(); lab.release()
            am.release(); bm.release(); lvU8.release(); kText.release(); k5.release()
            for (i in 1 until chans.size) chans[i].release()
            if (!ok) {
                if (chans.isNotEmpty()) chans[0].release()
                lc.release(); edges.release()
            }
        }
    }

    private fun dominantAngle(real: List<Line>): Double {
        var c4 = 0.0
        var s4 = 0.0
        for (ln in real) {
            c4 += ln.len * cos(4 * ln.th)
            s4 += ln.len * sin(4 * ln.th)
        }
        return posMod(atan2(s4, c4) / 4, PI / 2)
    }

    // ---------------------------------------------------------------------------------------
    // Lines
    // ---------------------------------------------------------------------------------------

    private fun detectLines(lc: Mat, edgesOut: Mat, w: Int, h: Int): MutableList<Line> {
        val g = Mat()
        val gx = Mat()
        val gy = Mat()
        val mag = Mat()
        val segs = Mat()
        try {
            Imgproc.GaussianBlur(lc, g, Size(5.0, 5.0), 0.0)
            Imgproc.Scharr(g, gx, CvType.CV_32F, 1, 0)
            Imgproc.Scharr(g, gy, CvType.CV_32F, 0, 1)
            Core.magnitude(gx, gy, mag)
            val magArr = FloatArray(w * h)
            mag.get(0, 0, magArr)
            val p92 = percentile(magArr, 0.92)
            val hi = max(30.0, p92 / 16.0)
            Imgproc.Canny(g, edgesOut, hi * 0.4, hi)
            Imgproc.HoughLinesP(
                edgesOut, segs, 1.0, PI / 180.0, 25,
                0.08 * min(w, h), 0.025 * max(w, h),
            )
            val raw = mutableListOf<Line>()
            val row = IntArray(4)
            for (r in 0 until segs.rows()) {
                segs.get(r, 0, row)
                lineFromPts(row[0].toDouble(), row[1].toDouble(), row[2].toDouble(), row[3].toDouble(), false)
                    ?.let(raw::add)
            }
            raw.sortByDescending { it.len }
            val merged = mergeLines(raw, w, h, 2.5, 0.012)
            // weak frame rails
            merged.add(lineFromPts(0.0, 1.0, w.toDouble(), 1.0, true, 0.0)!!)
            merged.add(lineFromPts(0.0, h - 2.0, w.toDouble(), h - 2.0, true, 0.0)!!)
            merged.add(lineFromPts(1.0, 0.0, 1.0, h.toDouble(), true, 0.0)!!)
            merged.add(lineFromPts(w - 2.0, 0.0, w - 2.0, h.toDouble(), true, 0.0)!!)
            return merged
        } finally {
            g.release(); gx.release(); gy.release(); mag.release(); segs.release()
        }
    }

    private fun mergeLines(sorted: List<Line>, w: Int, h: Int, angTolDeg: Double, rhoFrac: Double): MutableList<Line> {
        val merged = mutableListOf<Line>()
        val cx = w / 2.0
        val cy = h / 2.0
        val angTol = Math.toRadians(angTolDeg)
        for (l in sorted) {
            var hit: Line? = null
            for (m in merged) {
                var dth = abs(l.th - m.th)
                dth = min(dth, PI - dth)
                if (dth < angTol) {
                    val d1 = l.a * cx + l.b * cy + l.c
                    var d2 = m.a * cx + m.b * cy + m.c
                    if (l.a * m.a + l.b * m.b < 0) d2 = -d2
                    if (abs(d1 - d2) < rhoFrac * max(w, h)) {
                        hit = m
                        break
                    }
                }
            }
            if (hit != null) hit.len += l.len else merged.add(l)
        }
        return merged
    }

    // ---------------------------------------------------------------------------------------
    // Gutter valley map (directional closing)
    // ---------------------------------------------------------------------------------------

    private class Gutter(val v: FloatArray, val lines: List<Line>)

    private fun gutter(l: Mat, dom: Double, w: Int, h: Int): Gutter {
        val lf = Mat()
        val big = ellipse(13)
        val vals = arrayOfNulls<Mat>(2)
        val lds = arrayOfNulls<Mat>(2)
        try {
            Imgproc.GaussianBlur(l, lf, Size(3.0, 3.0), 0.0)
            val energies = DoubleArray(2)
            for (f in 0..1) {
                val nang = dom + f * PI / 2
                val lang = nang + PI / 2
                val ker = lineKernel(GUT_LEN * max(w, h), lang)
                val ld = Mat()
                val bg = Mat()
                morph(lf, ld, Imgproc.MORPH_CLOSE, ker)
                morph(ld, bg, Imgproc.MORPH_CLOSE, big)
                val v = Mat()
                Core.subtract(bg, ld, v) // saturating u8
                vals[f] = v
                lds[f] = ld
                val t = Mat()
                Imgproc.threshold(v, t, GUT_T, 255.0, Imgproc.THRESH_BINARY)
                energies[f] = Core.countNonZero(t).toDouble() / (w * h)
                t.release(); bg.release(); ker.release()
            }
            val fsel = if (energies[0] <= energies[1]) 0 else 1
            val vMat = vals[fsel]!!
            val nang = dom + fsel * PI / 2
            val nMod = posMod(nang, PI)
            val merged = extractGutterLines(vMat, GUT_T, nMod, w, h)
            if (merged.isNotEmpty()) {
                return Gutter(toFloat(vMat), merged.take(6))
            }

            // Fallback ONLY when standard narrow gutter found 0 lines (soft wide book spine troughs):
            // 1D perpendicular morphological closing on already text-erased `ld`.
            val ldSel = lds[fsel]!!
            val pker = lineKernel(WIDE_GUT_LEN * max(w, h), nang)
            val bgWide = Mat()
            val vWide = Mat()
            val vComb = Mat(h, w, CvType.CV_8UC1)
            try {
                morph(ldSel, bgWide, Imgproc.MORPH_CLOSE, pker)
                Core.subtract(bgWide, ldSel, vWide)
                val n = w * h
                val vBytes = ByteArray(n)
                val wBytes = ByteArray(n)
                vMat.get(0, 0, vBytes)
                vWide.get(0, 0, wBytes)
                val combBytes = ByteArray(n)
                val combFloat = FloatArray(n)
                for (i in 0 until n) {
                    val a = vBytes[i].toInt() and 0xFF
                    val b = ((wBytes[i].toInt() and 0xFF) * WIDE_GUT_WEIGHT).toInt()
                    val m = max(a, b)
                    combBytes[i] = m.toByte()
                    combFloat[i] = m.toFloat()
                }
                vComb.put(0, 0, combBytes)
                val wideMerged = extractGutterLines(vComb, WIDE_GUT_T, nMod, w, h)
                return Gutter(combFloat, wideMerged.take(4))
            } finally {
                pker.release(); bgWide.release(); vWide.release(); vComb.release()
            }
        } finally {
            lf.release(); big.release()
            for (m in vals) m?.release()
            for (m in lds) m?.release()
        }
    }

    private fun extractGutterLines(vMat: Mat, thresh: Double, nMod: Double, w: Int, h: Int): List<Line> {
        val bw = Mat()
        val segs = Mat()
        try {
            Imgproc.threshold(vMat, bw, thresh, 255.0, Imgproc.THRESH_BINARY)
            Imgproc.HoughLinesP(bw, segs, 1.0, PI / 180.0, 30, 0.18 * min(w, h), 0.03 * max(w, h))
            val out = mutableListOf<Line>()
            val row = IntArray(4)
            for (r in 0 until segs.rows()) {
                segs.get(r, 0, row)
                val ln = lineFromPts(row[0].toDouble(), row[1].toDouble(), row[2].toDouble(), row[3].toDouble(), false)
                    ?: continue
                var dth = abs(ln.th - nMod)
                dth = min(dth, PI - dth)
                if (dth > Math.toRadians(12.0)) continue
                ln.len *= 0.8
                out.add(ln)
            }
            out.sortByDescending { it.len }
            return mergeLines(out, w, h, 3.0, 0.012)
        } finally {
            bw.release(); segs.release()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Line quads
    // ---------------------------------------------------------------------------------------

    private fun lineQuads(
        l: Mat,
        lines: MutableList<Line>,
        fL: FloatArray,
        fA: FloatArray,
        fB: FloatArray,
        lv: FloatArray,
        otsu: Double,
        w: Int,
        h: Int,
    ): List<LineQuad> {
        val real = lines.filter { !it.rail }.toMutableList()
        if (real.isEmpty()) return emptyList()
        val dom = dominantAngle(real)
        val tol = Math.toRadians(28.0)
        fun fam(th: Double): Int {
            val d = posMod(th - dom, PI)
            val d0 = min(d, PI - d)
            val d1 = abs(d - PI / 2)
            if (d0 < tol && d0 <= d1) return 0
            if (d1 < tol) return 1
            return -1
        }
        val gut = gutter(l, dom, w, h)
        real.addAll(gut.lines)
        val famA = real.filter { fam(it.th) == 0 }.sortedByDescending { it.len }.take(TOP_N).toMutableList()
        val famB = real.filter { fam(it.th) == 1 }.sortedByDescending { it.len }.take(TOP_N).toMutableList()
        for (ln in lines) {
            if (!ln.rail) continue
            when (fam(ln.th)) {
                0 -> famA.add(ln)
                1 -> famB.add(ln)
            }
        }
        val planes = Planes(w, h, fL, fA, fB, lv, gut.v)
        val paperL = max(otsu, 100.0)
        val d = D_OFF * max(w, h)
        val imgA = (w * h).toDouble()
        val out = ArrayList<LineQuad>()
        val q = DoubleArray(8)
        val sideStats = DoubleArray(4)
        val sups = DoubleArray(4)
        val outs = DoubleArray(4)
        val sideCache = HashMap<Long, DoubleArray>()
        for (i in famA.indices) for (j in i + 1 until famA.size) {
            for (k in famB.indices) for (m in k + 1 until famB.size) {
                val l1 = famA[i]; val l2 = famA[j]; val l3 = famB[k]; val l4 = famB[m]
                if (!intersect(l1, l3, q, 0)) continue
                if (!intersect(l3, l2, q, 2)) continue
                if (!intersect(l2, l4, q, 4)) continue
                if (!intersect(l4, l1, q, 6)) continue
                var inBounds = true
                for (p in 0 until 4) {
                    val x = q[p * 2]; val y = q[p * 2 + 1]
                    if (x < -0.04 * w || x > 1.04 * w || y < -0.04 * h || y > 1.04 * h) { inBounds = false; break }
                }
                if (!inBounds) continue
                for (p in 0 until 4) {
                    q[p * 2] = q[p * 2].coerceIn(0.0, w - 1.0)
                    q[p * 2 + 1] = q[p * 2 + 1].coerceIn(0.0, h - 1.0)
                }
                val area = abs(shoelace(q)) / imgA
                if (area < 0.08 || area > 0.995) continue
                if (!quadOk(q)) continue
                val cx = (q[0] + q[2] + q[4] + q[6]) / 4
                val cy = (q[1] + q[3] + q[5] + q[7]) / 4
                var polSum = 0.0
                var paperSum = 0.0
                // Side e runs q[e] -> q[e+1]; it lies on sideLine[e] and is bounded by two end lines.
                // Side statistics are cached: many quads share the exact same clipped side.
                val sideLine = intArrayOf(BOFF + k, OFF_A + j, BOFF + m, OFF_A + i)
                val endA = intArrayOf(OFF_A + i, BOFF + k, OFF_A + j, BOFF + m)
                val endB = intArrayOf(OFF_A + j, BOFF + m, OFF_A + i, BOFF + k)
                val sideObj = arrayOf(l3, l2, l4, l1)
                for (e in 0 until 4) {
                    val e2 = (e + 1) % 4
                    val ln = sideObj[e]
                    val sign = if (ln.a * cx + ln.b * cy + ln.c > 0) 1 else 0
                    val key = (((sideLine[e].toLong() * 512 + min(endA[e], endB[e])) * 512 + max(endA[e], endB[e])) * 2 + sign)
                    val cached = sideCache[key]
                    val stats = if (cached != null) {
                        cached
                    } else {
                        sideSupport(planes, q[e * 2], q[e * 2 + 1], q[e2 * 2], q[e2 * 2 + 1], cx, cy, d, paperL, sideStats)
                        sideStats.copyOf().also { sideCache[key] = it }
                    }
                    sups[e] = stats[0]
                    outs[e] = stats[1]
                    polSum += stats[2]
                    paperSum += stats[3]
                }
                val oq = orderQuad(q)
                var effSum = 0.0
                var effMin = Double.MAX_VALUE
                var nOuts = 0
                for (e in 0 until 4) {
                    val isRailSide = outs[e] > 0.5
                    if (isRailSide) nOuts++
                    val eff = if (isRailSide) RAIL_EFF else sups[e]
                    effSum += eff
                    effMin = min(effMin, eff)
                }
                val sScore = 0.5 * (effSum / 4) + 0.5 * effMin
                val paper = paperSum / 4
                val pol = polSum / 4
                val fin = sScore + PAPER_W * paper + POL_W * pol + AREA_W * sqrt(area)
                out.add(LineQuad(oq, sScore, paper, area, fin, nOuts))
            }
        }
        out.sortByDescending { it.finalScore }
        return out
    }

    /** Writes [supportFrac, outsideFrac, polarityFrac, paperRingFrac] into [res]. */
    private fun sideSupport(
        p: Planes,
        x0: Double, y0: Double, x1: Double, y1: Double,
        cx: Double, cy: Double,
        d: Double,
        paperL: Double,
        res: DoubleArray,
    ) {
        val dx = x1 - x0
        val dy = y1 - y0
        val len = hypot(dx, dy).coerceAtLeast(1e-9)
        var nx = -dy / len
        var ny = dx / len
        val mx = (x0 + x1) / 2
        val my = (y0 + y1) / 2
        if ((cx - mx) * nx + (cy - my) * ny < 0) { nx = -nx; ny = -ny }
        val n = SIDE_SAMPLES
        var sup = 0.0
        var outside = 0.0
        var pol = 0.0
        var paper = 0.0
        for (si in 0 until n) {
            val t = 0.06 + 0.88 * si / (n - 1)
            val px = x0 + dx * t
            val py = y0 + dy * t
            // step: text-suppressed Lab difference across the side at two offsets
            var best = 0.0
            for (mult in OFFSETS) {
                val dd = d * mult
                val ix = px + nx * dd; val iy = py + ny * dd
                val ox = px - nx * dd; val oy = py - ny * dd
                val dL = bil(p.fL, p, ix, iy) - bil(p.fL, p, ox, oy)
                val dA = bil(p.fA, p, ix, iy) - bil(p.fA, p, ox, oy)
                val dB = bil(p.fB, p, ix, iy) - bil(p.fB, p, ox, oy)
                val dE = sqrt(dL * dL + 1.5 * (dA * dA + dB * dB))
                if (dE > best) best = dE
            }
            val step = best > STEP_T
            var vv = 0.0
            for (o in -2..2) {
                val v = bil(p.v, p, px + nx * o, py + ny * o)
                if (v > vv) vv = v
            }
            val valley = vv > VALLEY_T
            val ox = px - nx * d
            val oy = py - ny * d
            val isOut = ox < 0 || ox > p.w - 1 || oy < 0 || oy > p.h - 1
            if (isOut) {
                outside += 1
                pol += 1
            } else {
                if (step || valley) sup += 1
                val lin = bil(p.lv, p, px + nx * d, py + ny * d)
                val lout = bil(p.lv, p, ox, oy)
                if (lin - lout > 4.0 || valley) pol += 1
            }
            val rx = px + nx * 2.5 * d
            val ry = py + ny * 2.5 * d
            val rl = bil(p.fL, p, rx, ry)
            val chroma = hypot(bil(p.fA, p, rx, ry) - 128.0, bil(p.fB, p, rx, ry) - 128.0)
            if (rl >= paperL && chroma < PAPER_C_RING) paper += 1
        }
        res[0] = sup / n
        res[1] = outside / n
        res[2] = pol / n
        res[3] = paper / n
    }

    // ---------------------------------------------------------------------------------------
    // Region proposals
    // ---------------------------------------------------------------------------------------

    private class Region(val q: DoubleArray, val score: Double)

    private fun regionProposals(
        fL: FloatArray,
        fA: FloatArray,
        fB: FloatArray,
        edges: Mat,
        otsu: Double,
        w: Int,
        h: Int,
    ): List<Region> {
        val n = w * h
        val paperT = max(otsu, 90.0)
        val paperMask = ByteArray(n)
        for (i in 0 until n) {
            val chroma = hypot(fA[i] - 128.0, fB[i] - 128.0)
            if (fL[i] >= paperT && chroma < PAPER_C_REGION) paperMask[i] = 1
        }
        val seg = Mat(h, w, CvType.CV_8UC1)
        val cut = Mat()
        val k3 = Mat.ones(3, 3, CvType.CV_8U)
        val labels = Mat()
        val stats = Mat()
        val cents = Mat()
        try {
            Imgproc.dilate(edges, cut, k3)
            val cutArr = ByteArray(n)
            cut.get(0, 0, cutArr)
            for (i in 0 until n) if (cutArr[i].toInt() != 0) paperMask[i] = 0
            seg.put(0, 0, paperMask)
            morph(seg, seg, Imgproc.MORPH_OPEN, k3)
            val nLab = Imgproc.connectedComponentsWithStats(seg, labels, stats, cents, 4, CvType.CV_32S)
            if (nLab <= 1) return emptyList()
            val lab = IntArray(n)
            labels.get(0, 0, lab)
            val st = IntArray(5)
            val ct = DoubleArray(2)
            val keep = BooleanArray(nLab)
            val counts = IntArray(nLab)
            for (kk in 1 until nLab) {
                stats.get(kk, 0, st)
                if (st[Imgproc.CC_STAT_AREA] >= MIN_COMP * n) keep[kk] = true
            }
            // collect pixel coordinates per kept component
            for (i in 0 until n) { val v = lab[i]; if (v > 0 && keep[v]) counts[v]++ }
            val pts = arrayOfNulls<IntArray>(nLab)
            for (kk in 1 until nLab) if (keep[kk]) pts[kk] = IntArray(counts[kk] * 2)
            val fill = IntArray(nLab)
            for (y in 0 until h) {
                val base = y * w
                for (x in 0 until w) {
                    val v = lab[base + x]
                    if (v > 0 && keep[v]) {
                        val arr = pts[v]!!
                        arr[fill[v]++] = x
                        arr[fill[v]++] = y
                    }
                }
            }
            val out = mutableListOf<Region>()
            for (kk in 1 until nLab) {
                if (!keep[kk]) continue
                stats.get(kk, 0, st)
                cents.get(kk, 0, ct)
                val arr = pts[kk]!!
                val cnt = arr.size / 2
                val mp = MatOfPoint()
                val pointArr = Array(cnt) { Point(arr[it * 2].toDouble(), arr[it * 2 + 1].toDouble()) }
                mp.fromArray(*pointArr)
                val hullIdx = MatOfInt()
                Imgproc.convexHull(mp, hullIdx)
                val idx = hullIdx.toArray()
                hullIdx.release(); mp.release()
                if (idx.size < 4) continue
                val hull = DoubleArray(idx.size * 2)
                for (t in idx.indices) {
                    hull[t * 2] = pointArr[idx[t]].x
                    hull[t * 2 + 1] = pointArr[idx[t]].y
                }
                val hullArea = abs(shoelace(hull)) / n
                val quad = hullToQuad(hull) ?: continue
                val area = st[Imgproc.CC_STAT_AREA].toDouble() / n
                val sol = area / max(hullArea, 1e-6)
                val x0 = st[Imgproc.CC_STAT_LEFT]
                val y0 = st[Imgproc.CC_STAT_TOP]
                val bw = st[Imgproc.CC_STAT_WIDTH]
                val bh = st[Imgproc.CC_STAT_HEIGHT]
                var touch = 0
                if (x0 <= 1) touch++
                if (y0 <= 1) touch++
                if (x0 + bw >= w - 1) touch++
                if (y0 + bh >= h - 1) touch++
                val cent = 1 - hypot(ct[0] / w - 0.5, ct[1] / h - 0.5) / 0.7071
                val score = sqrt(hullArea) + 0.25 * cent + 0.3 * min(1.0, sol) - 0.12 * touch
                out.add(Region(orderQuad(quad), score))
            }
            out.sortByDescending { it.score }
            return out
        } finally {
            seg.release(); cut.release(); k3.release(); labels.release(); stats.release(); cents.release()
        }
    }

    /** Greedy vertex collapse (minimum added/removed area) of a convex polygon down to 4 vertices. */
    private fun hullToQuad(hull: DoubleArray): DoubleArray? {
        val xs = ArrayList<Double>()
        val ys = ArrayList<Double>()
        for (i in 0 until hull.size / 2) { xs.add(hull[i * 2]); ys.add(hull[i * 2 + 1]) }
        if (xs.size < 4) return null
        while (xs.size > 4) {
            val n = xs.size
            var bestCost = Double.MAX_VALUE
            var bestI = -1
            var bestExt = false
            var bx = 0.0
            var by = 0.0
            for (i in 0 until n) {
                val i0 = (i - 1 + n) % n
                val i2 = (i + 1) % n
                val i3 = (i + 2) % n
                val p0x = xs[i0]; val p0y = ys[i0]
                val p1x = xs[i]; val p1y = ys[i]
                val p2x = xs[i2]; val p2y = ys[i2]
                val p3x = xs[i3]; val p3y = ys[i3]
                val d1x = p1x - p0x; val d1y = p1y - p0y
                val d2x = p2x - p3x; val d2y = p2y - p3y
                val den = d1x * d2y - d1y * d2x
                if (abs(den) < 1e-9) continue
                val t = ((p3x - p0x) * d2y - (p3y - p0y) * d2x) / den
                if (t < 1.0) continue
                val ix = p0x + d1x * t
                val iy = p0y + d1y * t
                val add = abs((ix - p1x) * (p2y - p1y) - (iy - p1y) * (p2x - p1x)) / 2
                if (add < bestCost) { bestCost = add; bestI = i; bestExt = true; bx = ix; by = iy }
                val rem = abs((p0x - p1x) * (p2y - p1y) - (p0y - p1y) * (p2x - p1x)) / 2
                if (rem < bestCost) { bestCost = rem; bestI = i; bestExt = false }
            }
            if (bestI < 0) return null
            if (bestExt) {
                val j = (bestI + 1) % xs.size
                xs[bestI] = bx; ys[bestI] = by
                xs.removeAt(j); ys.removeAt(j)
            } else {
                xs.removeAt(bestI); ys.removeAt(bestI)
            }
        }
        return doubleArrayOf(xs[0], ys[0], xs[1], ys[1], xs[2], ys[2], xs[3], ys[3])
    }

    // ---------------------------------------------------------------------------------------
    // Fusion
    // ---------------------------------------------------------------------------------------

    private fun fuse(regions: List<Region>, lineQuads: List<LineQuad>, w: Int, h: Int, maxResults: Int): List<Detection> {
        val topLq = lineQuads.take(TOP_K)
        val lqNorm = topLq.map { toNorm(it.q, w, h) }
        val out = mutableListOf<Detection>()
        for ((rIdx, r) in regions.take(3).withIndex()) {
            val rq = toNorm(r.q, w, h) ?: continue
            var bestSc = -1.0
            var bestIdx = -1
            for (i in topLq.indices) {
                val nq = lqNorm[i] ?: continue
                val iou = nq.iouWith(rq).toDouble()
                if (iou < 0.75) continue
                val sc = topLq[i].s + 0.3 * topLq[i].paper + 1.5 * iou
                if (sc > bestSc) { bestSc = sc; bestIdx = i }
            }
            val chosen: NormalizedQuad
            val conf: Float
            val chosenLq: LineQuad?
            if (bestIdx >= 0) {
                chosen = lqNorm[bestIdx]!!
                chosenLq = topLq[bestIdx]
                conf = (0.55 + 0.45 * chosenLq.s).toFloat()
            } else {
                chosen = rq
                chosenLq = null
                conf = 0.5f
            }

            // Smart Fusion for primary region:
            // (A) If regions[0] matched a rail-glued spread (nOuts >= 1), promote a clean 0-rail
            //     single-page split inside it to slot #0, keeping the spread as a secondary candidate.
            // (B) If regions[0] fell back to an unmatched fragmented hull (bestIdx < 0), promote
            //     topLq[0] ahead of it when topLq[0] cleanly encloses the fragment.
            if (rIdx == 0) {
                if (chosenLq != null && chosenLq.nOuts >= 1) {
                    val rqArea = rq.area().toDouble()
                    var bestSplitIdx = -1
                    var bestSplitScore = -1.0
                    val limit = min(SPLIT_SEARCH_TOP_N, topLq.size)
                    for (i in 0 until limit) {
                        val lq = topLq[i]
                        val nq = lqNorm[i] ?: continue
                        if (lq.nOuts > 0) continue
                        if (lq.s < max(SPLIT_MIN_SUPPORT, chosenLq.s + SPLIT_SUPPORT_MARGIN)) continue
                        if (lq.paper < SPLIT_MIN_PAPER) continue
                        if (lq.area < SPLIT_MIN_AREA_RATIO * rqArea) continue
                        if (intersectionOverSelf(nq, rq) < SPLIT_MIN_CONTAINMENT) continue
                        if (lq.finalScore > bestSplitScore) {
                            bestSplitScore = lq.finalScore
                            bestSplitIdx = i
                        }
                    }
                    if (bestSplitIdx >= 0) {
                        val splitQuad = lqNorm[bestSplitIdx]!!
                        val splitConf = (0.55 + 0.45 * topLq[bestSplitIdx].s).toFloat()
                        if (out.all { it.quad.iouWith(splitQuad) < 0.9f }) {
                            out.add(Detection(splitQuad, splitConf, fromRegion = false))
                        }
                    }
                } else if (chosenLq == null) {
                    val firstIdx = topLq.indices.firstOrNull { lqNorm[it] != null }
                    if (firstIdx != null) {
                        val cand0 = topLq[firstIdx]
                        val cand0Quad = lqNorm[firstIdx]!!
                        val rqArea = rq.area().toDouble()
                        if (cand0.s >= HULL_PROMOTE_MIN_SUPPORT &&
                            cand0.area > rqArea * HULL_PROMOTE_MIN_AREA_RATIO &&
                            intersectionOverSelf(rq, cand0Quad) >= HULL_PROMOTE_MIN_CONTAINMENT
                        ) {
                            val cand0Conf = (0.55 + 0.45 * cand0.s).toFloat()
                            if (out.all { it.quad.iouWith(cand0Quad) < 0.9f }) {
                                out.add(Detection(cand0Quad, cand0Conf, fromRegion = false))
                            }
                        }
                    }
                }
            }

            if (out.all { it.quad.iouWith(chosen) < 0.9f }) out.add(Detection(chosen, conf, fromRegion = true))
        }
        for (i in 0 until min(3, topLq.size)) {
            val nq = lqNorm[i] ?: continue
            if (out.all { it.quad.iouWith(nq) < 0.9f }) {
                out.add(Detection(nq, (0.4 + 0.4 * topLq[i].s).toFloat(), fromRegion = false))
            }
        }
        // keep confidences strictly descending in output order
        var prev = 1f
        return out.take(maxResults).map { d ->
            val c = min(d.confidence.coerceIn(0.05f, 0.99f), prev - 0.001f)
            prev = c
            d.copy(confidence = c)
        }
    }

    /** Fraction of [inner]'s area lying inside [outer]: `area(inner ∩ outer) / area(inner)`. */
    private fun intersectionOverSelf(inner: NormalizedQuad, outer: NormalizedQuad): Double {
        val aIn = inner.area().toDouble()
        val aOut = outer.area().toDouble()
        if (aIn <= 1e-7 || aOut <= 1e-7) return 0.0
        val iou = inner.iouWith(outer).toDouble()
        if (iou <= 0.0) return 0.0
        val inter = iou * (aIn + aOut) / (1.0 + iou)
        return (inter / aIn).coerceIn(0.0, 1.0)
    }

    private fun toNorm(q: DoubleArray, w: Int, h: Int): NormalizedQuad? {
        val quad = NormalizedQuad(
            NormalizedPoint((q[0] / w).toFloat(), (q[1] / h).toFloat()),
            NormalizedPoint((q[2] / w).toFloat(), (q[3] / h).toFloat()),
            NormalizedPoint((q[4] / w).toFloat(), (q[5] / h).toFloat()),
            NormalizedPoint((q[6] / w).toFloat(), (q[7] / h).toFloat()),
        ).clamped()
        return if (quad.isConvex() && quad.area() > 0.01f) quad else null
    }

    // ---------------------------------------------------------------------------------------
    // Geometry & image helpers
    // ---------------------------------------------------------------------------------------

    private fun lineFromPts(x1: Double, y1: Double, x2: Double, y2: Double, rail: Boolean, len: Double? = null): Line? {
        var a = y1 - y2
        var b = x2 - x1
        val n = hypot(a, b)
        if (n < 1e-9) return null
        a /= n; b /= n
        val c = -(a * x1 + b * y1)
        val th = posMod(atan2(b, a), PI)
        return Line(a, b, c, th, len ?: hypot(x2 - x1, y2 - y1), rail)
    }

    private fun intersect(l1: Line, l2: Line, out: DoubleArray, off: Int): Boolean {
        val d = l1.a * l2.b - l2.a * l1.b
        if (abs(d) < 1e-6) return false
        out[off] = (l1.b * l2.c - l2.b * l1.c) / d
        out[off + 1] = (l2.a * l1.c - l1.a * l2.c) / d
        return true
    }

    private fun shoelace(p: DoubleArray): Double {
        val n = p.size / 2
        var s = 0.0
        for (i in 0 until n) {
            val j = (i + 1) % n
            s += p[i * 2] * p[j * 2 + 1] - p[j * 2] * p[i * 2 + 1]
        }
        return s / 2
    }

    private fun quadOk(q: DoubleArray): Boolean {
        var pos = 0
        var neg = 0
        for (i in 0 until 4) {
            val a = i; val b = (i + 1) % 4; val c = (i + 2) % 4
            val cr = (q[b * 2] - q[a * 2]) * (q[c * 2 + 1] - q[b * 2 + 1]) - (q[b * 2 + 1] - q[a * 2 + 1]) * (q[c * 2] - q[b * 2])
            if (cr > 0) pos++ else if (cr < 0) neg++
        }
        if (!(pos == 4 || neg == 4)) return false
        for (i in 0 until 4) {
            val p = (i + 3) % 4; val n = (i + 1) % 4
            val v1x = q[p * 2] - q[i * 2]; val v1y = q[p * 2 + 1] - q[i * 2 + 1]
            val v2x = q[n * 2] - q[i * 2]; val v2y = q[n * 2 + 1] - q[i * 2 + 1]
            val l1 = hypot(v1x, v1y); val l2 = hypot(v2x, v2y)
            if (l1 < 1e-9 || l2 < 1e-9) return false
            val ang = Math.toDegrees(acos(((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1.0, 1.0)))
            if (ang < 55.0 || ang > 125.0) return false
        }
        return true
    }

    /** Orders 4 points as TL, TR, BR, BL (angle sort around centroid, start at min x+y). */
    private fun orderQuad(q: DoubleArray): DoubleArray {
        val cx = (q[0] + q[2] + q[4] + q[6]) / 4
        val cy = (q[1] + q[3] + q[5] + q[7]) / 4
        val idx = (0 until 4).sortedBy { atan2(q[it * 2 + 1] - cy, q[it * 2] - cx) }
        var start = 0
        var bestSum = Double.MAX_VALUE
        for (k in 0 until 4) {
            val s = q[idx[k] * 2] + q[idx[k] * 2 + 1]
            if (s < bestSum) { bestSum = s; start = k }
        }
        val out = DoubleArray(8)
        for (k in 0 until 4) {
            val src = idx[(start + k) % 4]
            out[k * 2] = q[src * 2]
            out[k * 2 + 1] = q[src * 2 + 1]
        }
        return out
    }

    private fun bil(img: FloatArray, p: Planes, xIn: Double, yIn: Double): Double {
        val x = xIn.coerceIn(0.0, p.w - 1.001)
        val y = yIn.coerceIn(0.0, p.h - 1.001)
        val x0 = x.toInt()
        val y0 = y.toInt()
        val fx = x - x0
        val fy = y - y0
        val i = y0 * p.w + x0
        return img[i] * (1 - fx) * (1 - fy) + img[i + 1] * fx * (1 - fy) +
            img[i + p.w] * (1 - fx) * fy + img[i + p.w + 1] * fx * fy
    }

    private fun lineKernel(length: Double, ang: Double): Mat {
        val k = length.toInt() or 1
        val r = k / 2
        val ker = Mat.zeros(k, k, CvType.CV_8U)
        val dx = cos(ang) * r
        val dy = sin(ang) * r
        Imgproc.line(
            ker,
            Point((r - dx).roundToInt().toDouble(), (r - dy).roundToInt().toDouble()),
            Point((r + dx).roundToInt().toDouble(), (r + dy).roundToInt().toDouble()),
            Scalar(1.0),
            1,
        )
        return ker
    }

    private fun ellipse(k: Int): Mat =
        Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(k.toDouble(), k.toDouble()))

    private fun morph(src: Mat, dst: Mat, op: Int, kernel: Mat) {
        Imgproc.morphologyEx(src, dst, op, kernel)
    }

    private fun boxBlurToFloat(src: Mat, k: Int): FloatArray {
        val f = Mat()
        val b = Mat()
        try {
            src.convertTo(f, CvType.CV_32F)
            Imgproc.blur(f, b, Size(k.toDouble(), k.toDouble()))
            val arr = FloatArray(src.rows() * src.cols())
            b.get(0, 0, arr)
            return arr
        } finally {
            f.release(); b.release()
        }
    }

    private fun toFloat(src: Mat): FloatArray {
        val f = Mat()
        try {
            src.convertTo(f, CvType.CV_32F)
            val arr = FloatArray(src.rows() * src.cols())
            f.get(0, 0, arr)
            return arr
        } finally {
            f.release()
        }
    }

    private fun otsuThreshold(u8: Mat): Double {
        val t = Mat()
        try {
            return Imgproc.threshold(u8, t, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
        } finally {
            t.release()
        }
    }

    /** numpy-style linear-interpolated percentile. */
    private fun percentile(values: FloatArray, q: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.copyOf()
        sorted.sort()
        val pos = q * (sorted.size - 1)
        val lo = pos.toInt()
        val hi = min(lo + 1, sorted.size - 1)
        val f = pos - lo
        return sorted[lo] * (1 - f) + sorted[hi] * f
    }

    private fun posMod(v: Double, m: Double): Double = ((v % m) + m) % m

    companion object {
        const val WORK = 512
        private const val OFF_A = 0
        private const val BOFF = 256
        private const val CLOSE_FRAC = 0.022
        private const val D_OFF = 0.012
        private const val STEP_T = 12.0
        private const val VALLEY_T = 8.0
        private const val TOP_N = 14
        private const val TOP_K = 60
        private const val AREA_W = 0.30
        private const val RAIL_EFF = 0.25
        private const val PAPER_W = 0.35
        private const val POL_W = 0.15
        private const val PAPER_C_RING = 22.0
        private const val PAPER_C_REGION = 24.0
        private const val GUT_LEN = 0.04
        private const val GUT_T = 10.0
        private const val WIDE_GUT_LEN = 0.056
        private const val WIDE_GUT_WEIGHT = 0.80
        private const val WIDE_GUT_T = 9.0
        private const val SPLIT_SEARCH_TOP_N = 15
        private const val SPLIT_MIN_SUPPORT = 0.54
        private const val SPLIT_SUPPORT_MARGIN = 0.03
        private const val SPLIT_MIN_PAPER = 0.55
        private const val SPLIT_MIN_AREA_RATIO = 0.58
        private const val SPLIT_MIN_CONTAINMENT = 0.88
        private const val HULL_PROMOTE_MIN_SUPPORT = 0.45
        private const val HULL_PROMOTE_MIN_AREA_RATIO = 1.05
        private const val HULL_PROMOTE_MIN_CONTAINMENT = 0.85
        private const val MIN_COMP = 0.04
        private const val SIDE_SAMPLES = 32
        private const val SNAP_KEEP_SUPPORT = 0.5
        private val OFFSETS = doubleArrayOf(1.0, 1.6)
    }
}
