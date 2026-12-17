package io.github.mathumaker.yaps.core.model

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

@Serializable
data class NormalizedPoint(
    val x: Float,
    val y: Float,
) {
    fun clamped(): NormalizedPoint = NormalizedPoint(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    fun distanceTo(other: NormalizedPoint): Float = hypot(x - other.x, y - other.y)
}

@Serializable
data class NormalizedQuad(
    val topLeft: NormalizedPoint,
    val topRight: NormalizedPoint,
    val bottomRight: NormalizedPoint,
    val bottomLeft: NormalizedPoint,
) {
    fun asList(): List<NormalizedPoint> = listOf(topLeft, topRight, bottomRight, bottomLeft)

    fun clamped(): NormalizedQuad = NormalizedQuad(
        topLeft = topLeft.clamped(),
        topRight = topRight.clamped(),
        bottomRight = bottomRight.clamped(),
        bottomLeft = bottomLeft.clamped(),
    )

    fun area(): Float {
        val pts = asList()
        var sum = 0f
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            sum += a.x * b.y - b.x * a.y
        }
        return abs(sum) * 0.5f
    }

    fun isConvex(): Boolean {
        val pts = asList()
        var sign = 0f
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val c = pts[(i + 2) % 4]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (abs(cross) < 1e-6f) return false
            if (sign == 0f) {
                sign = cross
            } else if ((sign > 0f && cross < 0f) || (sign < 0f && cross > 0f)) {
                return false
            }
        }
        return true
    }

    fun edgeMidpoint(edgeIndex: Int): NormalizedPoint {
        val pts = asList()
        val a = pts[edgeIndex % 4]
        val b = pts[(edgeIndex + 1) % 4]
        return NormalizedPoint((a.x + b.x) * 0.5f, (a.y + b.y) * 0.5f)
    }

    fun withCorner(index: Int, point: NormalizedPoint): NormalizedQuad {
        val p = point.clamped()
        return when (index) {
            0 -> copy(topLeft = p)
            1 -> copy(topRight = p)
            2 -> copy(bottomRight = p)
            else -> copy(bottomLeft = p)
        }
    }

    fun canonicalOrdered(): NormalizedQuad {
        val pts = asList()
        val cx = pts.map { it.x }.average().toFloat()
        val cy = pts.map { it.y }.average().toFloat()
        val sorted = pts.sortedBy { atan2((it.y - cy).toDouble(), (it.x - cx).toDouble()) }
        // Start from point closest to top-left (min x + y)
        var startIdx = 0
        var bestSum = Float.MAX_VALUE
        for (i in sorted.indices) {
            val s = sorted[i].x + sorted[i].y
            if (s < bestSum) {
                bestSum = s
                startIdx = i
            }
        }
        val ordered = List(4) { sorted[(startIdx + it) % 4] }
        return NormalizedQuad(ordered[0], ordered[1], ordered[2], ordered[3])
    }

    /** Exact convex polygon IoU via Sutherland-Hodgman clipping + Shoelace area. */
    fun iouWith(other: NormalizedQuad): Float {
        val a1 = area()
        val a2 = other.area()
        if (a1 <= 1e-6f || a2 <= 1e-6f) return 0f
        val clipped = clipPolygon(asList(), other.asList())
        if (clipped.size < 3) return 0f
        val inter = polygonArea(clipped)
        val union = a1 + a2 - inter
        return if (union <= 1e-6f) 0f else (inter / union).coerceIn(0f, 1f)
    }

    fun maxCornerDistanceTo(other: NormalizedQuad): Float {
        val a = asList()
        val b = other.asList()
        var best = 0f
        for (i in 0 until 4) {
            best = max(best, a[i].distanceTo(b[i]))
        }
        return best
    }

    companion object {
        val FULL_FRAME = NormalizedQuad(
            topLeft = NormalizedPoint(0f, 0f),
            topRight = NormalizedPoint(1f, 0f),
            bottomRight = NormalizedPoint(1f, 1f),
            bottomLeft = NormalizedPoint(0f, 1f),
        )

        val DEFAULT_INSET = NormalizedQuad(
            topLeft = NormalizedPoint(0.06f, 0.06f),
            topRight = NormalizedPoint(0.94f, 0.06f),
            bottomRight = NormalizedPoint(0.94f, 0.94f),
            bottomLeft = NormalizedPoint(0.06f, 0.94f),
        )

        private fun polygonArea(pts: List<NormalizedPoint>): Float {
            var sum = 0f
            for (i in pts.indices) {
                val a = pts[i]
                val b = pts[(i + 1) % pts.size]
                sum += a.x * b.y - b.x * a.y
            }
            return abs(sum) * 0.5f
        }

        private fun clipPolygon(
            subject: List<NormalizedPoint>,
            clip: List<NormalizedPoint>,
        ): List<NormalizedPoint> {
            // Ensure clockwise orientation in screen coords (y down -> positive shoelace)
            val clipSigned = signedArea(clip)
            val clipOrdered = if (clipSigned >= 0f) clip else clip.reversed()
            var output = subject
            for (i in clipOrdered.indices) {
                val cp1 = clipOrdered[i]
                val cp2 = clipOrdered[(i + 1) % clipOrdered.size]
                val input = output
                output = mutableListOf()
                if (input.isEmpty()) break
                var s = input.last()
                for (e in input) {
                    val eInside = isInside(e, cp1, cp2)
                    val sInside = isInside(s, cp1, cp2)
                    if (eInside) {
                        if (!sInside) {
                            computeIntersection(s, e, cp1, cp2)?.let { output.add(it) }
                        }
                        output.add(e)
                    } else if (sInside) {
                        computeIntersection(s, e, cp1, cp2)?.let { output.add(it) }
                    }
                    s = e
                }
            }
            return output
        }

        private fun signedArea(pts: List<NormalizedPoint>): Float {
            var sum = 0f
            for (i in pts.indices) {
                val a = pts[i]
                val b = pts[(i + 1) % pts.size]
                sum += a.x * b.y - b.x * a.y
            }
            return sum * 0.5f
        }

        private fun isInside(p: NormalizedPoint, a: NormalizedPoint, b: NormalizedPoint): Boolean {
            return (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x) >= -1e-6f
        }

        private fun computeIntersection(
            p1: NormalizedPoint,
            p2: NormalizedPoint,
            p3: NormalizedPoint,
            p4: NormalizedPoint,
        ): NormalizedPoint? {
            val a1 = p2.y - p1.y
            val b1 = p1.x - p2.x
            val c1 = a1 * p1.x + b1 * p1.y
            val a2 = p4.y - p3.y
            val b2 = p3.x - p4.x
            val c2 = a2 * p3.x + b2 * p3.y
            val det = a1 * b2 - a2 * b1
            if (abs(det) < 1e-8f) return null
            return NormalizedPoint(
                x = (b2 * c1 - b1 * c2) / det,
                y = (a1 * c2 - a2 * c1) / det,
            )
        }
    }
}

@Serializable
enum class CandidateColorToken {
    CANDIDATE_CYAN,
    CANDIDATE_AMBER,
    CANDIDATE_ROSE,
    CANDIDATE_EMERALD,
    TEXT_UNSKEW_GRADIENT,
}

@Serializable
enum class CandidateSource {
    MULTI_CHANNEL_PRIMARY,
    EDLINES_STRUCTURAL,
    HIERARCHICAL_INNER,
    NEURAL_PRIMARY,
    TEXT_UNSKEW,
    FULL_FRAME,
}

@Serializable
data class CropCandidate(
    val id: String,
    val source: CandidateSource,
    val colorToken: CandidateColorToken,
    val confidence: Float,
    val quad: NormalizedQuad,
    val label: String = "",
)

@Serializable
enum class AsyncStageStatus {
    PENDING,
    RUNNING,
    READY,
    FAILED,
}

@Serializable
enum class TextUnskewMode {
    NONE,
    ROTATION_2D,
    HORIZONTAL_VP_ONLY,
    FULL_METRIC_HV,
    ABSTAIN_UNCERTAIN,
}

@Serializable
data class TextUnskewData(
    val status: AsyncStageStatus = AsyncStageStatus.PENDING,
    val reliable: Boolean = false,
    val confidence: Float = 0f,
    val detectedSkewDegrees: Float = 0f,
    val mode: TextUnskewMode = TextUnskewMode.NONE,
    val homography3x3: List<Float> = emptyList(),
    val quad: NormalizedQuad? = null,
    val abstainReason: String? = null,
)

@Serializable
enum class DewarpEngineMode(val displayName: String) {
    NONE("Flat"),
    CLASSICAL_SPLINE("Dewarp"),
    NEURAL_UVDOC("Dewarp+"),
}

/**
 * Active crop sub-rectangle inside a predicted curved page mesh S(u, v).
 * Sliding any crop edge adjusts (u0, v0, u1, v1) along the curved mesh — both inward (> 0 / < 1)
 * and outward (< 0 / > 1, up to [-0.35, 1.35] via C1 boundary tangent extrapolation) — so
 * text-line alignment stays locked whether trimming inward or expanding outward past Dewarp+.
 */
@Serializable
data class NormalizedUvRect(
    val u0: Float = 0f,
    val v0: Float = 0f,
    val u1: Float = 1f,
    val v1: Float = 1f,
) {
    fun clamped(): NormalizedUvRect {
        val cu0 = u0.coerceIn(MIN_UV, MAX_UV - MIN_SPAN)
        val cu1 = u1.coerceIn(cu0 + MIN_SPAN, MAX_UV)
        val cv0 = v0.coerceIn(MIN_UV, MAX_UV - MIN_SPAN)
        val cv1 = v1.coerceIn(cv0 + MIN_SPAN, MAX_UV)
        return NormalizedUvRect(cu0, cv0, cu1, cv1)
    }

    companion object {
        const val MIN_UV = -0.35f
        const val MAX_UV = 1.35f
        const val MIN_SPAN = 0.08f
    }
}

/**
 * Curved 2D document surface mesh S(u, v) -> (x, y) in RAW source image normalized [0, 1]^2 space.
 * Row-major interleaved [x0, y0, x1, y1, ...] with length == cols * rows * 2.
 * Supports:
 *  - Classical curved-baseline spline meshes ("Dewarp")
 *  - Neural UVDoc ONNX grid meshes ("Dewarp+")
 *  - C1 2D Bicubic Catmull-Rom surface evaluation (eliminates C0 cell-boundary creases)
 *  - Sliding crop sub-rectangle `cropUv` inward AND outward along the predicted mesh via C1 tangent extrapolation
 *  - Smooth Coons-patch manual curve bends (`topBend`, `bottomBend`, `leftBend`, `rightBend`)
 */
@Serializable
data class DewarpMeshData(
    val mode: DewarpEngineMode = DewarpEngineMode.NONE,
    val cols: Int = 0,
    val rows: Int = 0,
    val points: List<Float> = emptyList(),
    val cropUv: NormalizedUvRect = NormalizedUvRect(),
    val topBend: NormalizedPoint = NormalizedPoint(0f, 0f),
    val bottomBend: NormalizedPoint = NormalizedPoint(0f, 0f),
    val leftBend: NormalizedPoint = NormalizedPoint(0f, 0f),
    val rightBend: NormalizedPoint = NormalizedPoint(0f, 0f),
    val confidence: Float = 0f,
    val note: String? = null,
) {
    fun isValid(): Boolean =
        mode != DewarpEngineMode.NONE && cols >= 2 && rows >= 2 && points.size == cols * rows * 2

    private fun sampleKnotX(c: Int, r: Int): Float {
        val rr = r.coerceIn(0, rows - 1)
        return when {
            c < 0 -> 2f * points[(rr * cols) * 2] - points[(rr * cols + 1) * 2]
            c >= cols -> 2f * points[(rr * cols + cols - 1) * 2] - points[(rr * cols + cols - 2) * 2]
            else -> points[(rr * cols + c) * 2]
        }
    }

    private fun sampleKnotY(c: Int, r: Int): Float {
        val rr = r.coerceIn(0, rows - 1)
        return when {
            c < 0 -> 2f * points[(rr * cols) * 2 + 1] - points[(rr * cols + 1) * 2 + 1]
            c >= cols -> 2f * points[(rr * cols + cols - 1) * 2 + 1] - points[(rr * cols + cols - 2) * 2 + 1]
            else -> points[(rr * cols + c) * 2 + 1]
        }
    }

    private fun knotXY(c: Int, r: Int): Pair<Float, Float> {
        val x = when {
            r < 0 -> 2f * sampleKnotX(c, 0) - sampleKnotX(c, 1)
            r >= rows -> 2f * sampleKnotX(c, rows - 1) - sampleKnotX(c, rows - 2)
            else -> sampleKnotX(c, r)
        }
        val y = when {
            r < 0 -> 2f * sampleKnotY(c, 0) - sampleKnotY(c, 1)
            r >= rows -> 2f * sampleKnotY(c, rows - 1) - sampleKnotY(c, rows - 2)
            else -> sampleKnotY(c, r)
        }
        return x to y
    }

    private fun catmullRom(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
        val t2 = t * t
        val t3 = t2 * t
        return 0.5f * (
            (2f * p1) +
                (-p0 + p2) * t +
                (2f * p0 - 5f * p1 + 4f * p2 - p3) * t2 +
                (-p0 + 3f * p1 - 3f * p2 + p3) * t3
            )
    }

    /** C1 2D Bicubic Catmull-Rom evaluation strictly inside [0, 1]^2. */
    private fun evaluateGridBicubic(uClamped: Float, vClamped: Float): NormalizedPoint {
        val fx = uClamped * (cols - 1)
        val fy = vClamped * (rows - 1)
        val x0 = kotlin.math.floor(fx).toInt().coerceIn(0, cols - 2)
        val y0 = kotlin.math.floor(fy).toInt().coerceIn(0, rows - 2)
        val tx = (fx - x0).coerceIn(0f, 1f)
        val ty = (fy - y0).coerceIn(0f, 1f)

        var rx0 = 0f; var rx1 = 0f; var rx2 = 0f; var rx3 = 0f
        var ry0 = 0f; var ry1 = 0f; var ry2 = 0f; var ry3 = 0f
        for (dr in -1..2) {
            val r = y0 + dr
            val (px0, py0) = knotXY(x0 - 1, r)
            val (px1, py1) = knotXY(x0, r)
            val (px2, py2) = knotXY(x0 + 1, r)
            val (px3, py3) = knotXY(x0 + 2, r)
            val cx = catmullRom(px0, px1, px2, px3, tx)
            val cy = catmullRom(py0, py1, py2, py3, tx)
            when (dr) {
                -1 -> { rx0 = cx; ry0 = cy }
                0 -> { rx1 = cx; ry1 = cy }
                1 -> { rx2 = cx; ry2 = cy }
                else -> { rx3 = cx; ry3 = cy }
            }
        }
        return NormalizedPoint(
            x = catmullRom(rx0, rx1, rx2, rx3, ty),
            y = catmullRom(ry0, ry1, ry2, ry3, ty),
        )
    }

    /**
     * Evaluates base predicted mesh + smooth Coons-patch edge bends at full-mesh (uRaw, vRaw).
     * Uses C1 2D Bicubic Catmull-Rom inside [0, 1]^2 and C1 boundary tangent extrapolation
     * when (uRaw, vRaw) extends outside [0, 1] (enabling outward cropping past Dewarp+).
     */
    fun evaluateBase(uRaw: Float, vRaw: Float): NormalizedPoint {
        if (!isValid()) return NormalizedPoint(uRaw.coerceIn(0f, 1f), vRaw.coerceIn(0f, 1f))
        val uc = uRaw.coerceIn(0f, 1f)
        val vc = vRaw.coerceIn(0f, 1f)
        val base = evaluateGridBicubic(uc, vc)

        var bx = base.x
        var by = base.y
        if (uRaw != uc) {
            val epsU = (1f / (cols - 1).coerceAtLeast(1)).coerceAtMost(0.15f)
            val uA = (uc - epsU).coerceAtLeast(0f)
            val uB = (uc + epsU).coerceAtMost(1f)
            val spanU = (uB - uA).coerceAtLeast(1e-4f)
            val pA = evaluateGridBicubic(uA, vc)
            val pB = evaluateGridBicubic(uB, vc)
            val du = uRaw - uc
            bx += ((pB.x - pA.x) / spanU) * du
            by += ((pB.y - pA.y) / spanU) * du
        }
        if (vRaw != vc) {
            val epsV = (1f / (rows - 1).coerceAtLeast(1)).coerceAtMost(0.15f)
            val vA = (vc - epsV).coerceAtLeast(0f)
            val vB = (vc + epsV).coerceAtMost(1f)
            val spanV = (vB - vA).coerceAtLeast(1e-4f)
            val pA = evaluateGridBicubic(uc, vA)
            val pB = evaluateGridBicubic(uc, vB)
            val dv = vRaw - vc
            bx += ((pB.x - pA.x) / spanV) * dv
            by += ((pB.y - pA.y) / spanV) * dv
        }

        // Smooth Coons-patch quadratic bump 4*s*(1-s) for manual edge curve handles
        val r = cropUv.clamped()
        val lu = ((uRaw - r.u0) / (r.u1 - r.u0).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        val lv = ((vRaw - r.v0) / (r.v1 - r.v0).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
        val bumpU = 4f * lu * (1f - lu)
        val bumpV = 4f * lv * (1f - lv)
        val bendX = bumpU * ((1f - lv) * topBend.x + lv * bottomBend.x) +
            bumpV * ((1f - lu) * leftBend.x + lu * rightBend.x)
        val bendY = bumpU * ((1f - lv) * topBend.y + lv * bottomBend.y) +
            bumpV * ((1f - lu) * leftBend.y + lu * rightBend.y)

        return NormalizedPoint(
            x = (bx + bendX).coerceIn(0f, 1f),
            y = (by + bendY).coerceIn(0f, 1f),
        )
    }

    /** Evaluates the active cropped sub-mesh at (tu, tv) in [0, 1]^2 inside [cropUv]. */
    fun evaluateCropped(tu: Float, tv: Float): NormalizedPoint {
        val r = cropUv.clamped()
        return evaluateBase(
            uRaw = r.u0 + tu.coerceIn(0f, 1f) * (r.u1 - r.u0),
            vRaw = r.v0 + tv.coerceIn(0f, 1f) * (r.v1 - r.v0),
        )
    }

    /** Returns the 4 outer corners of the active cropped sub-mesh in upright order (TL, TR, BR, BL) in raw coords. */
    fun activeQuad(): NormalizedQuad = NormalizedQuad(
        topLeft = evaluateCropped(0f, 0f),
        topRight = evaluateCropped(1f, 0f),
        bottomRight = evaluateCropped(1f, 1f),
        bottomLeft = evaluateCropped(0f, 1f),
    )

    /** Rotates the mesh's upright (u, v) parameterization 90 degrees clockwise (keeping raw image points invariant). */
    fun rotated90Cw(): DewarpMeshData {
        if (!isValid()) return this
        val newCols = rows
        val newRows = cols
        val out = FloatArray(newCols * newRows * 2)
        // New (u', v') rotated 90 CW corresponds to old u = v', v = 1 - u'
        for (nr in 0 until newRows) {
            val oldCol = nr
            for (nc in 0 until newCols) {
                val oldRow = (rows - 1) - nc
                val srcIdx = (oldRow * cols + oldCol) * 2
                val dstIdx = (nr * newCols + nc) * 2
                out[dstIdx] = points[srcIdx]
                out[dstIdx + 1] = points[srcIdx + 1]
            }
        }
        val r = cropUv.clamped()
        val newUv = NormalizedUvRect(
            u0 = 1f - r.v1,
            v0 = r.u0,
            u1 = 1f - r.v0,
            v1 = r.u1,
        ).clamped()
        return copy(
            cols = newCols,
            rows = newRows,
            points = out.toList(),
            cropUv = newUv,
            topBend = leftBend,
            rightBend = topBend,
            bottomBend = rightBend,
            leftBend = bottomBend,
        )
    }

    /** Returns tight axis-aligned bounding box [minX, minY, maxX, maxY] covering the full curved surface. */
    fun croppedBounds(): FloatArray {
        var minX = 1f; var minY = 1f; var maxX = 0f; var maxY = 0f
        val samples = 12
        for (iy in 0..samples) {
            val tv = iy.toFloat() / samples
            for (ix in 0..samples) {
                val tu = ix.toFloat() / samples
                val p = evaluateCropped(tu, tv)
                if (p.x < minX) minX = p.x
                if (p.y < minY) minY = p.y
                if (p.x > maxX) maxX = p.x
                if (p.y > maxY) maxY = p.y
            }
        }
        return floatArrayOf(
            minX.coerceIn(0f, 1f),
            minY.coerceIn(0f, 1f),
            maxX.coerceIn(0f, 1f),
            maxY.coerceIn(0f, 1f),
        )
    }

    /** Applies a smooth bilinear corner drag delta (in raw coords) while preserving interior page curl. */
    fun withCornerDelta(cornerIndex: Int, dx: Float, dy: Float): DewarpMeshData {
        if (!isValid()) return this
        val r = cropUv.clamped()
        val out = points.toMutableList()
        for (row in 0 until rows) {
            val v = row.toFloat() / (rows - 1)
            val lv = ((v - r.v0) / (r.v1 - r.v0).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
            for (col in 0 until cols) {
                val u = col.toFloat() / (cols - 1)
                val lu = ((u - r.u0) / (r.u1 - r.u0).coerceAtLeast(1e-4f)).coerceIn(0f, 1f)
                val w = when (cornerIndex) {
                    0 -> (1f - lu) * (1f - lv) // TL
                    1 -> lu * (1f - lv)        // TR
                    2 -> lu * lv               // BR
                    else -> (1f - lu) * lv     // BL
                }
                val idx = (row * cols + col) * 2
                out[idx] = (out[idx] + dx * w).coerceIn(0f, 1f)
                out[idx + 1] = (out[idx + 1] + dy * w).coerceIn(0f, 1f)
            }
        }
        return copy(points = out)
    }

    companion object {
        /** Builds a flat bilinear mesh in upright (u, v) orientation directly from a raw 4-corner quad. */
        fun fromQuad(
            quad: NormalizedQuad,
            rotationDegrees: Int = 0,
            cols: Int = 9,
            rows: Int = 13,
            mode: DewarpEngineMode = DewarpEngineMode.CLASSICAL_SPLINE,
            note: String? = "Manual curve mesh",
        ): DewarpMeshData {
            val c = quad.canonicalOrdered()
            // Map upright TL, TR, BR, BL corners back to raw quad corners for the given display CW rotation
            val normRot = ((rotationDegrees % 360) + 360) % 360
            val (uTL, uTR, uBR, uBL) = when (normRot) {
                90 -> arrayOf(c.bottomLeft, c.topLeft, c.topRight, c.bottomRight)
                180 -> arrayOf(c.bottomRight, c.bottomLeft, c.topLeft, c.topRight)
                270 -> arrayOf(c.topRight, c.bottomRight, c.bottomLeft, c.topLeft)
                else -> arrayOf(c.topLeft, c.topRight, c.bottomRight, c.bottomLeft)
            }
            val pts = ArrayList<Float>(cols * rows * 2)
            for (r in 0 until rows) {
                val v = r.toFloat() / (rows - 1)
                val lx = uTL.x + (uBL.x - uTL.x) * v
                val ly = uTL.y + (uBL.y - uTL.y) * v
                val rx = uTR.x + (uBR.x - uTR.x) * v
                val ry = uTR.y + (uBR.y - uTR.y) * v
                for (col in 0 until cols) {
                    val u = col.toFloat() / (cols - 1)
                    pts.add((lx + (rx - lx) * u).coerceIn(0f, 1f))
                    pts.add((ly + (ry - ly) * u).coerceIn(0f, 1f))
                }
            }
            return DewarpMeshData(
                mode = mode,
                cols = cols,
                rows = rows,
                points = pts,
                confidence = 1f,
                note = note,
            )
        }
    }
}

@Serializable
data class CropData(
    val status: AsyncStageStatus = AsyncStageStatus.PENDING,
    val activeCandidateId: String? = null,
    val candidates: List<CropCandidate> = emptyList(),
    val textUnskew: TextUnskewData = TextUnskewData(),
    val dewarpMesh: DewarpMeshData? = null,
    val customQuad: NormalizedQuad? = null,
    val manualEdited: Boolean = false,
) {
    fun resolvedActiveQuad(): NormalizedQuad {
        val mesh = dewarpMesh
        if (mesh != null && mesh.isValid()) return mesh.activeQuad().canonicalOrdered()
        if (manualEdited && customQuad != null) return customQuad
        if (activeCandidateId == TEXT_UNSKEW_CANDIDATE_ID && textUnskew.reliable && textUnskew.quad != null) {
            return textUnskew.quad
        }
        val selected = candidates.firstOrNull { it.id == activeCandidateId }
        return selected?.quad ?: candidates.firstOrNull()?.quad ?: NormalizedQuad.FULL_FRAME
    }

    companion object {
        const val TEXT_UNSKEW_CANDIDATE_ID = "cand_text_unskew"
    }
}

@Serializable
enum class FingerRemovalMethod(val displayName: String, val computeClocks: Int) {
    FAST_PAPER_FILL("Paper Fill", 1),
    RULED_TEXTURE_FILL("Ruled/Texture", 2),
    SMART_HYBRID_FILL("Smart AI", 3),
}

@Serializable
data class FingerRefineData(
    val enabled: Boolean = false,
    val detectionStatus: AsyncStageStatus = AsyncStageStatus.PENDING,
    val inpaintStatus: AsyncStageStatus = AsyncStageStatus.PENDING,
    val method: FingerRemovalMethod = FingerRemovalMethod.FAST_PAPER_FILL,
    val autoDetectedRegions: Int = 0,
    val maskFile: String? = null,
    val maskVersion: Int = 0,
    val overlapsTextWarning: Boolean = false,
    val maskManuallyEdited: Boolean = false,
    val maskQuad: NormalizedQuad? = null,
    val maskRotationDegrees: Int? = null,
)

/**
 * The two removal masks of a page. Both live in the same warped-page space, are edited in the
 * same Refine workspace and removed with the same methods; rendering applies Fingers first, then
 * Content (everything around the page's content, from Isolate Content).
 */
@Serializable
enum class MaskLayer(val displayName: String, private val fileStem: String) {
    FINGERS("Finger Remove", "mask"),
    CONTENT("Isolate Content", "content"),
    ;

    fun maskRelPath(pageId: String): String = "processed/masks/${fileStem}_$pageId.png"
}

fun PageEntry.mask(layer: MaskLayer): FingerRefineData = when (layer) {
    MaskLayer.FINGERS -> refine
    MaskLayer.CONTENT -> content
}

fun PageEntry.withMask(layer: MaskLayer, data: FingerRefineData): PageEntry = when (layer) {
    MaskLayer.FINGERS -> copy(refine = data)
    MaskLayer.CONTENT -> copy(content = data)
}

inline fun PageEntry.updateMask(layer: MaskLayer, change: (FingerRefineData) -> FingerRefineData): PageEntry =
    withMask(layer, change(mask(layer)))

/** Every mask file the page references (both layers). */
fun PageEntry.maskFiles(): List<String> = MaskLayer.entries.mapNotNull { mask(it).maskFile }

@Serializable
enum class DocumentFilterId(val displayName: String, val computeClocks: Int) {
    ORIGINAL("Original", 1),
    AUTO_CLEAN("Auto Clean", 1),
    MAGIC_COLOR("Magic Color", 1),
    SOFT_GRAYSCALE("Soft Gray", 1),
    SMOOTH_BW("Smooth B&W", 1),
    ARCHIVAL_1BIT_BW("1-Bit B&W", 1),
    WHITEBOARD("Whiteboard", 2),
    BLACKBOARD("Blackboard", 2),
    DEEP_DESHADOW("Deshadow", 2),
    ;

    companion object {
        /** Primary single-select filters shown in the filter strip (Deshadow is a composable toggle). */
        val primaryFilters: List<DocumentFilterId> = entries.filter { it != DEEP_DESHADOW }
    }
}

@Serializable
data class FilterConfig(
    val filterId: DocumentFilterId = DocumentFilterId.MAGIC_COLOR,
    val intensity: Float = 1.0f,
    val contrast: Float = 0.0f,
    val brightness: Float = 0.0f,
    val deshadowEnabled: Boolean = false,
)

@Serializable
data class ProcessedRecord(
    val file: String? = null,
    val pipelineHash: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val sizeBytes: Long = 0L,
)

@Serializable
data class CameraIntrinsics(
    val focalLengthMm: Float = 0f,
    val sensorWidthMm: Float = 0f,
    val sensorHeightMm: Float = 0f,
    val focusDistanceDiopters: Float = 0f,
)

@Serializable
enum class CaptureOrigin {
    CAMERA,
    IMPORT,
}

@Serializable
data class PageEntry(
    val pageId: String,
    val order: Int,
    val isDeleted: Boolean = false,
    val sourceFile: String,
    val sourceWidth: Int = 0,
    val sourceHeight: Int = 0,
    val sourceSizeBytes: Long = 0L,
    val capturedOrigin: CaptureOrigin = CaptureOrigin.CAMERA,
    val rotationDegrees: Int = 0,
    val cameraIntrinsics: CameraIntrinsics? = null,
    val crop: CropData = CropData(),
    val refine: FingerRefineData = FingerRefineData(),
    /** Isolate Content: the second removal mask (everything around the page's content). */
    val content: FingerRefineData = FingerRefineData(),
    val filter: FilterConfig = FilterConfig(),
    val processed: ProcessedRecord = ProcessedRecord(),
) {
    fun computePipelineHash(): String {
        val q = crop.resolvedActiveQuad()
        val unskewActive = !crop.manualEdited &&
            crop.activeCandidateId == CropData.TEXT_UNSKEW_CANDIDATE_ID &&
            crop.textUnskew.reliable
        val sb = StringBuilder(160)
        sb.append(sourceFile).append('|')
        sb.append(rotationDegrees).append('|')
        for (p in q.asList()) {
            sb.append((p.x * 10000).toInt()).append(',').append((p.y * 10000).toInt()).append(';')
        }
        sb.append(unskewActive).append('|')
        if (unskewActive) {
            sb.append((crop.textUnskew.detectedSkewDegrees * 100).toInt()).append('|')
            sb.append(crop.textUnskew.homography3x3.joinToString(",") { (it * 1000).toInt().toString() }).append('|')
        }
        val mesh = crop.dewarpMesh
        if (mesh != null && mesh.isValid()) {
            sb.append(mesh.mode.name).append(':')
                .append(mesh.cols).append('x').append(mesh.rows).append(':')
                .append((mesh.cropUv.u0 * 1000).toInt()).append(',')
                .append((mesh.cropUv.v0 * 1000).toInt()).append(',')
                .append((mesh.cropUv.u1 * 1000).toInt()).append(',')
                .append((mesh.cropUv.v1 * 1000).toInt()).append(':')
                .append((mesh.topBend.x * 1000).toInt()).append(',').append((mesh.topBend.y * 1000).toInt()).append(':')
                .append((mesh.bottomBend.x * 1000).toInt()).append(',').append((mesh.bottomBend.y * 1000).toInt()).append(':')
                .append((mesh.leftBend.x * 1000).toInt()).append(',').append((mesh.leftBend.y * 1000).toInt()).append(':')
                .append((mesh.rightBend.x * 1000).toInt()).append(',').append((mesh.rightBend.y * 1000).toInt()).append(':')
            // Sample mesh interior points into hash so any curve/corner update invalidates render cleanly
            val step = (mesh.points.size / 18).coerceAtLeast(1)
            var idx = 0
            while (idx < mesh.points.size) {
                sb.append((mesh.points[idx] * 1000).toInt()).append(',')
                idx += step
            }
            sb.append('|')
        }
        sb.append(refine.enabled).append(':')
            .append(refine.method.name).append(':')
            .append(refine.maskVersion).append('|')
        // Only pages that use Isolate Content get a new hash (existing renders stay valid).
        if (content.enabled || content.maskFile != null) {
            sb.append("iso:").append(content.enabled).append(':')
                .append(content.method.name).append(':')
                .append(content.maskVersion).append('|')
        }
        sb.append(filter.filterId.name).append(':')
            .append((filter.intensity * 100).toInt()).append(':')
            .append((filter.contrast * 100).toInt()).append(':')
            .append((filter.brightness * 100).toInt()).append(':')
            .append(filter.deshadowEnabled)
        // Deshadow v2 keeps printed boxes and photos (protectPrintedRegions): only those pages'
        // renders are refreshed.
        if (filter.deshadowEnabled || filter.filterId == DocumentFilterId.DEEP_DESHADOW) sb.append(":print-safe")
        // FNV-1a 64-bit hex digest (fast, deterministic across JVM/Android/Desktop)
        var hash = -0x340d631b7bdddcdbL
        for (i in sb.indices) {
            hash = hash xor sb[i].code.toLong()
            hash *= 0x100000001b3L
        }
        return java.lang.Long.toUnsignedString(hash, 16).padStart(16, '0').take(12)
    }
}

@Serializable
enum class ExportProfile(val displayName: String) {
    ORIGINAL("Original"),
    LARGE("Large"),
    MEDIUM("Medium"),
    SMALL("Small"),
    CUSTOM("Custom"),
}

@Serializable
enum class ExportCodec(val displayName: String, val computeClocks: Int) {
    STANDARD_JPEG("Standard JPEG", 1),
    HIGH_EFFICIENCY_JPEG("High-Eff JPEG", 2),
    SMART_MRC_3LAYER("Smart MRC 3-Layer", 3),
    BW_CCITT_G4("1-Bit B&W G4", 2),
    LOSSLESS_FLATE("Lossless Flate", 3),
}

@Serializable
enum class PageSizeMode(val displayName: String) {
    AUTO_FIT("Auto-Fit"),
    A4("A4"),
    US_LETTER("US Letter"),
}

@Serializable
data class ExportSettings(
    val profile: ExportProfile = ExportProfile.MEDIUM,
    val dpi: Int = 200,
    val quality: Int = 78,
    val codec: ExportCodec = ExportCodec.SMART_MRC_3LAYER,
    val pageSizeMode: PageSizeMode = PageSizeMode.AUTO_FIT,
) {
    fun configHash(): String {
        val raw = "${dpi}_${quality}_${codec.name}_${pageSizeMode.name}"
        var h = 1125899906842597L
        for (c in raw) h = 31L * h + c.code
        return java.lang.Long.toUnsignedString(h, 16).take(10)
    }

    companion object {
        fun forProfile(profile: ExportProfile): ExportSettings = when (profile) {
            ExportProfile.ORIGINAL -> ExportSettings(
                profile = ExportProfile.ORIGINAL,
                dpi = 0, // 0 = Native / no downscale
                quality = 96,
                codec = ExportCodec.HIGH_EFFICIENCY_JPEG,
            )
            ExportProfile.LARGE -> ExportSettings(
                profile = ExportProfile.LARGE,
                dpi = 300,
                quality = 88,
                codec = ExportCodec.HIGH_EFFICIENCY_JPEG,
            )
            ExportProfile.MEDIUM -> ExportSettings(
                profile = ExportProfile.MEDIUM,
                dpi = 200,
                quality = 78,
                codec = ExportCodec.SMART_MRC_3LAYER,
            )
            ExportProfile.SMALL -> ExportSettings(
                profile = ExportProfile.SMALL,
                dpi = 150,
                quality = 58,
                codec = ExportCodec.SMART_MRC_3LAYER,
            )
            ExportProfile.CUSTOM -> ExportSettings(profile = ExportProfile.CUSTOM)
        }
    }
}

@Serializable
data class ExportRecord(
    val file: String,
    val createdAt: String,
    val profile: ExportProfile,
    val pageCount: Int,
    val sizeBytes: Long,
)

/**
 * Crash-resumable checkpoint persisted during arbitrarily large (1,000+ page) PDF exports.
 * Each page's encoded stream is stored in `.export_cache/<configHash>/<pageId>.stream`
 * so an interrupted export resumes from the exact next unfinished page.
 */
@Serializable
data class ExportCheckpoint(
    val exportId: String,
    val outputFileName: String,
    val settings: ExportSettings,
    val configHash: String,
    val orderedPageIds: List<String>,
    val completedPageIds: List<String> = emptyList(),
    val updatedAt: String = "",
)

/**
 * PC Link lock: while non-null the project is being edited on the named PC (see
 * PC Link). Persisted in `project.json` so it survives app restarts and unplugs.
 * [baseManifestHash] is the manifest hash at checkout; a check-in whose base no longer matches
 * the phone's manifest is a conflict and is uploaded as a new scan instead of overwriting.
 */
@Serializable
data class HostLease(
    val hostId: String,
    val hostName: String,
    val leasedAt: String,
    val baseManifestHash: String,
)

@Serializable
data class ProjectManifest(
    val schemaVersion: Int = 1,
    val projectId: String,
    val name: String,
    val createdAt: String,
    val updatedAt: String,
    val defaultExportSettings: ExportSettings = ExportSettings.forProfile(ExportProfile.MEDIUM),
    val pages: List<PageEntry> = emptyList(),
    val exports: List<ExportRecord> = emptyList(),
    val hostLease: HostLease? = null,
) {
    fun activePages(): List<PageEntry> = pages.filter { !it.isDeleted }.sortedBy { it.order }
    fun deletedPages(): List<PageEntry> = pages.filter { it.isDeleted }.sortedBy { it.order }
}

data class ProjectSummary(
    val projectId: String,
    val folderName: String,
    val name: String,
    val totalBytes: Long,
    val sourceCount: Int,
    val activeSourceCount: Int,
    val deletedSourceCount: Int,
    val processedCount: Int,
    val pdfCount: Int,
    val thumbnailPath: String?,
    val updatedAt: String,
    val hostLease: HostLease? = null,
)

data class PdfFileInfo(
    val fileName: String,
    val relativePath: String,
    val sizeBytes: Long,
    val pageCount: Int?,
    val createdAt: String?,
)

data class StorageBreakdown(
    val totalBytes: Long,
    val sourceActiveBytes: Long,
    val sourceActiveCount: Int,
    val sourceDeletedBytes: Long,
    val sourceDeletedCount: Int,
    val processedActiveBytes: Long,
    val processedActiveCount: Int,
    val processedDeletedBytes: Long,
    val processedDeletedCount: Int,
    val pdfs: List<PdfFileInfo>,
) {
    val sourceTotalBytes: Long get() = sourceActiveBytes + sourceDeletedBytes
    val processedTotalBytes: Long get() = processedActiveBytes + processedDeletedBytes
    val pdfTotalBytes: Long get() = pdfs.sumOf { it.sizeBytes }
}

enum class TorchMode(val label: String) {
    AUTO("Auto"),
    FLASH("Flash"),
    OFF("Off"),
    TORCH_FULL("Torch"),
}

enum class EditTab(val title: String) {
    CROP("Crop"),
    REFINE("Refine"),
    FILTERS("Filters"),
    ARRANGE("Arrange"),
    EXPORT("Export"),
}

enum class PageWorkStage {
    BOXING,
    TEXT_UNSKEW,
    FINGER_DETECT,
    CONTENT_DETECT,
    FINGER_INPAINT,
    FILTER_RENDER,
    EXPORT_ENCODE,
}

data class PageWorkStatus(
    val pageId: String,
    val stage: PageWorkStage? = null,
    val inProgress: Boolean = false,
    val error: String? = null,
)

enum class ThemePreference {
    SYSTEM,
    LIGHT,
    DARK,
}

enum class CaptureAnimationStyle(val label: String) {
    IRIS("Iris"),
    FLASH("Flash"),
}

@Serializable
data class PersistedUsbRoot(
    val volumeUuid: String,
    val treeUri: String,
    val label: String,
    val lastUsedEpochMs: Long = 0L,
)

@Serializable
data class AppSettings(
    val masterFolderUri: String? = null,
    val masterFolderDisplayPath: String = "",
    val continuousScanningEnabled: Boolean = true,
    val tapAnywhereToCapture: Boolean = true,
    val defaultTorchMode: String = TorchMode.AUTO.name,
    val prewarmCropsDuringScan: Boolean = true,
    val showPerspectiveGrid: Boolean = true,
    val cropCornerAutoZoom: Boolean = true,
    val edgeSnapHapticsEnabled: Boolean = true,
    val defaultFingerMethod: FingerRemovalMethod = FingerRemovalMethod.FAST_PAPER_FILL,
    val hardwareAccelerationEnabled: Boolean = true,
    val themePreference: String = ThemePreference.SYSTEM.name,
    val captureAnimationStyle: String = CaptureAnimationStyle.IRIS.name,
)

fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(java.util.Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(java.util.Locale.US, "%.2f GB", gb)
}

fun clockEmojiBadge(clocks: Int): String = "🕒".repeat(clocks.coerceIn(1, 3))
