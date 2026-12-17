package android.graphics

import io.github.mathumaker.yaps.desktop.engine.ImageCodecs
import java.io.File
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

// JVM stand-ins for the small part of android.graphics the YAPS engines use (see Bitmap.kt).

object Color {
    const val BLACK = -0x1000000
    const val WHITE = -0x1
    const val TRANSPARENT = 0
    const val RED = -0x10000
    const val GREEN = -0xff0100
    const val BLUE = -0xffff01
    const val GRAY = -0x777778
    const val LTGRAY = -0x333334
    const val DKGRAY = -0xbbbbbc

    @JvmStatic fun argb(alpha: Int, red: Int, green: Int, blue: Int): Int =
        (alpha shl 24) or (red shl 16) or (green shl 8) or blue

    @JvmStatic fun rgb(red: Int, green: Int, blue: Int): Int = argb(255, red, green, blue)
    @JvmStatic fun alpha(color: Int): Int = color ushr 24
    @JvmStatic fun red(color: Int): Int = (color shr 16) and 0xFF
    @JvmStatic fun green(color: Int): Int = (color shr 8) and 0xFF
    @JvmStatic fun blue(color: Int): Int = color and 0xFF
}

class Rect(@JvmField var left: Int = 0, @JvmField var top: Int = 0, @JvmField var right: Int = 0, @JvmField var bottom: Int = 0) {
    fun width() = right - left
    fun height() = bottom - top
    fun set(l: Int, t: Int, r: Int, b: Int) { left = l; top = t; right = r; bottom = b }
    fun isEmpty() = left >= right || top >= bottom
    fun centerX() = (left + right) shr 1
    fun centerY() = (top + bottom) shr 1
    override fun toString() = "Rect($left, $top - $right, $bottom)"
}

class RectF(@JvmField var left: Float = 0f, @JvmField var top: Float = 0f, @JvmField var right: Float = 0f, @JvmField var bottom: Float = 0f) {
    constructor(r: Rect) : this(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
    fun width() = right - left
    fun height() = bottom - top
    fun centerX() = (left + right) * 0.5f
    fun centerY() = (top + bottom) * 0.5f
    fun set(l: Float, t: Float, r: Float, b: Float) { left = l; top = t; right = r; bottom = b }
    fun isEmpty() = left >= right || top >= bottom
}

class PointF(@JvmField var x: Float = 0f, @JvmField var y: Float = 0f) {
    fun set(x: Float, y: Float) { this.x = x; this.y = y }
}

class Point(@JvmField var x: Int = 0, @JvmField var y: Int = 0)

/** 3x3 matrix with Android's (= Skia's) post/pre semantics; quarter-turn rotations are exact. */
class Matrix() {
    private val v = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    constructor(src: Matrix?) : this() { if (src != null) src.v.copyInto(v) }

    val isIdentity: Boolean get() = v.contentEquals(IDENTITY)
    fun isAffine() = v[6] == 0f && v[7] == 0f && v[8] == 1f

    fun reset() { IDENTITY.copyInto(v) }
    fun set(src: Matrix?) { if (src == null) reset() else src.v.copyInto(v) }
    fun getValues(values: FloatArray) { v.copyInto(values) }
    fun setValues(values: FloatArray) { values.copyInto(v, 0, 0, 9) }

    fun setTranslate(dx: Float, dy: Float) = load(1f, 0f, dx, 0f, 1f, dy)
    fun setScale(sx: Float, sy: Float) = load(sx, 0f, 0f, 0f, sy, 0f)
    fun setScale(sx: Float, sy: Float, px: Float, py: Float) = load(sx, 0f, px - sx * px, 0f, sy, py - sy * py)
    fun setRotate(degrees: Float) = setRotate(degrees, 0f, 0f)
    fun setRotate(degrees: Float, px: Float, py: Float) {
        val rad = Math.toRadians(degrees.toDouble())
        val s = snap(sin(rad).toFloat())
        val c = snap(cos(rad).toFloat())
        load(c, -s, px - c * px + s * py, s, c, py - s * px - c * py)
    }

    fun postTranslate(dx: Float, dy: Float): Boolean = post(Matrix().apply { setTranslate(dx, dy) })
    fun postScale(sx: Float, sy: Float): Boolean = post(Matrix().apply { setScale(sx, sy) })
    fun postScale(sx: Float, sy: Float, px: Float, py: Float): Boolean = post(Matrix().apply { setScale(sx, sy, px, py) })
    fun postRotate(degrees: Float): Boolean = post(Matrix().apply { setRotate(degrees) })
    fun postRotate(degrees: Float, px: Float, py: Float): Boolean = post(Matrix().apply { setRotate(degrees, px, py) })
    fun postConcat(other: Matrix): Boolean = post(other)
    fun preTranslate(dx: Float, dy: Float): Boolean = pre(Matrix().apply { setTranslate(dx, dy) })
    fun preScale(sx: Float, sy: Float): Boolean = pre(Matrix().apply { setScale(sx, sy) })
    fun preRotate(degrees: Float): Boolean = pre(Matrix().apply { setRotate(degrees) })
    fun preConcat(other: Matrix): Boolean = pre(other)
    fun setConcat(a: Matrix, b: Matrix): Boolean { mul(a.v, b.v).copyInto(v); return true }

    fun invert(inverse: Matrix): Boolean {
        val a = v.map { it.toDouble() }
        val det = a[0] * (a[4] * a[8] - a[5] * a[7]) - a[1] * (a[3] * a[8] - a[5] * a[6]) + a[2] * (a[3] * a[7] - a[4] * a[6])
        if (abs(det) < 1e-12) return false
        val inv = doubleArrayOf(
            a[4] * a[8] - a[5] * a[7], a[2] * a[7] - a[1] * a[8], a[1] * a[5] - a[2] * a[4],
            a[5] * a[6] - a[3] * a[8], a[0] * a[8] - a[2] * a[6], a[2] * a[3] - a[0] * a[5],
            a[3] * a[7] - a[4] * a[6], a[1] * a[6] - a[0] * a[7], a[0] * a[4] - a[1] * a[3],
        )
        for (i in 0 until 9) inverse.v[i] = (inv[i] / det).toFloat()
        return true
    }

    fun mapPoints(pts: FloatArray) = mapPoints(pts, 0, pts, 0, pts.size / 2)
    fun mapPoints(dst: FloatArray, src: FloatArray) = mapPoints(dst, 0, src, 0, src.size / 2)
    fun mapPoints(dst: FloatArray, dstIndex: Int, src: FloatArray, srcIndex: Int, pointCount: Int) {
        for (i in 0 until pointCount) {
            val x = src[srcIndex + 2 * i]
            val y = src[srcIndex + 2 * i + 1]
            val w = v[6] * x + v[7] * y + v[8]
            dst[dstIndex + 2 * i] = (v[0] * x + v[1] * y + v[2]) / w
            dst[dstIndex + 2 * i + 1] = (v[3] * x + v[4] * y + v[5]) / w
        }
    }

    fun mapRect(dst: RectF, src: RectF): Boolean {
        val p = floatArrayOf(src.left, src.top, src.right, src.top, src.right, src.bottom, src.left, src.bottom)
        mapPoints(p)
        dst.set(min(min(p[0], p[2]), min(p[4], p[6])), min(min(p[1], p[3]), min(p[5], p[7])),
            max(max(p[0], p[2]), max(p[4], p[6])), max(max(p[1], p[3]), max(p[5], p[7])))
        return isAffine() && (v[1] == 0f && v[3] == 0f || v[0] == 0f && v[4] == 0f)
    }
    fun mapRect(rect: RectF): Boolean = mapRect(rect, RectF(rect.left, rect.top, rect.right, rect.bottom))

    /** Exact solve for 1..4 point pairs (4 = full perspective). */
    fun setPolyToPoly(src: FloatArray, srcIndex: Int, dst: FloatArray, dstIndex: Int, pointCount: Int): Boolean {
        if (pointCount !in 0..4) return false
        if (pointCount == 0) { reset(); return true }
        if (pointCount < 4) {
            // Translate / similarity / affine from 1-3 points.
            val n = pointCount
            val sx = DoubleArray(3) { if (it < n) src[srcIndex + 2 * it].toDouble() else 0.0 }
            val sy = DoubleArray(3) { if (it < n) src[srcIndex + 2 * it + 1].toDouble() else 0.0 }
            val dx = DoubleArray(3) { if (it < n) dst[dstIndex + 2 * it].toDouble() else 0.0 }
            val dy = DoubleArray(3) { if (it < n) dst[dstIndex + 2 * it + 1].toDouble() else 0.0 }
            if (n == 1) { setTranslate((dx[0] - sx[0]).toFloat(), (dy[0] - sy[0]).toFloat()); return true }
            if (n == 2) {
                // similarity: rotation + uniform scale + translation
                val vx = sx[1] - sx[0]; val vy = sy[1] - sy[0]
                val wx = dx[1] - dx[0]; val wy = dy[1] - dy[0]
                val d = vx * vx + vy * vy
                if (d == 0.0) return false
                val a = (vx * wx + vy * wy) / d
                val b = (vx * wy - vy * wx) / d
                load(a.toFloat(), (-b).toFloat(), (dx[0] - a * sx[0] + b * sy[0]).toFloat(),
                    b.toFloat(), a.toFloat(), (dy[0] - b * sx[0] - a * sy[0]).toFloat())
                return true
            }
            val m = Array(6) { DoubleArray(7) }
            for (i in 0 until 3) {
                m[2 * i] = doubleArrayOf(sx[i], sy[i], 1.0, 0.0, 0.0, 0.0, dx[i])
                m[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, sx[i], sy[i], 1.0, dy[i])
            }
            val r = solve(m) ?: return false
            load(r[0].toFloat(), r[1].toFloat(), r[2].toFloat(), r[3].toFloat(), r[4].toFloat(), r[5].toFloat())
            return true
        }
        val m = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val x = src[srcIndex + 2 * i].toDouble(); val y = src[srcIndex + 2 * i + 1].toDouble()
            val u = dst[dstIndex + 2 * i].toDouble(); val w = dst[dstIndex + 2 * i + 1].toDouble()
            m[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
            m[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -w * x, -w * y, w)
        }
        val r = solve(m) ?: return false
        for (i in 0 until 8) v[i] = r[i].toFloat()
        v[8] = 1f
        return true
    }

    internal fun values(): FloatArray = v

    private fun load(a: Float, b: Float, c: Float, d: Float, e: Float, f: Float) {
        v[0] = a; v[1] = b; v[2] = c; v[3] = d; v[4] = e; v[5] = f; v[6] = 0f; v[7] = 0f; v[8] = 1f
    }
    private fun post(other: Matrix): Boolean { mul(other.v, v).copyInto(v); return true }
    private fun pre(other: Matrix): Boolean { mul(v, other.v).copyInto(v); return true }

    override fun equals(other: Any?) = other is Matrix && other.v.contentEquals(v)
    override fun hashCode() = v.contentHashCode()

    companion object {
        private val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        const val MSCALE_X = 0; const val MSKEW_X = 1; const val MTRANS_X = 2
        const val MSKEW_Y = 3; const val MSCALE_Y = 4; const val MTRANS_Y = 5
        const val MPERSP_0 = 6; const val MPERSP_1 = 7; const val MPERSP_2 = 8

        /** Skia's SkScalarSinSnapToZero / CosSnapToZero. */
        private fun snap(x: Float) = if (abs(x) <= 1f / 4096f) 0f else x

        private fun mul(a: FloatArray, b: FloatArray): FloatArray {
            val r = FloatArray(9)
            for (i in 0 until 3) for (j in 0 until 3) {
                r[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
            }
            return r
        }

        private fun solve(m: Array<DoubleArray>): DoubleArray? {
            val n = m.size
            for (c in 0 until n) {
                var p = c
                for (r in c + 1 until n) if (abs(m[r][c]) > abs(m[p][c])) p = r
                if (abs(m[p][c]) < 1e-12) return null
                val t = m[c]; m[c] = m[p]; m[p] = t
                for (r in 0 until n) if (r != c) {
                    val f = m[r][c] / m[c][c]
                    for (k in c..n) m[r][k] -= f * m[c][k]
                }
            }
            return DoubleArray(n) { m[it][n] / m[it][it] }
        }
    }
}

open class Paint(flags: Int = 0) {
    var flags: Int = flags
    var isAntiAlias: Boolean
        get() = flags and ANTI_ALIAS_FLAG != 0
        set(on) { flags = if (on) flags or ANTI_ALIAS_FLAG else flags and ANTI_ALIAS_FLAG.inv() }
    var isFilterBitmap: Boolean
        get() = flags and FILTER_BITMAP_FLAG != 0
        set(on) { flags = if (on) flags or FILTER_BITMAP_FLAG else flags and FILTER_BITMAP_FLAG.inv() }
    var isDither: Boolean = false
    var color: Int = Color.BLACK
    var alpha: Int
        get() = color ushr 24
        set(a) { color = (a shl 24) or (color and 0xFFFFFF) }
    var strokeWidth: Float = 0f
    var style: Style = Style.FILL
    var xfermode: Any? = null
    var strokeCap: Cap = Cap.BUTT
    var strokeJoin: Join = Join.MITER

    enum class Style { FILL, STROKE, FILL_AND_STROKE }
    enum class Cap { BUTT, ROUND, SQUARE }
    enum class Join { MITER, ROUND, BEVEL }

    companion object {
        const val ANTI_ALIAS_FLAG = 1
        const val FILTER_BITMAP_FLAG = 2
        const val DITHER_FLAG = 4
    }
}

/** Draws bitmaps through a matrix (bilinear when the paint filters), src-over on premultiplied pixels. */
class Canvas(private val target: Bitmap) {
    private var matrix = Matrix()
    private val stack = ArrayDeque<Matrix>()

    val width: Int get() = target.width
    val height: Int get() = target.height

    fun save(): Int { stack.addLast(Matrix(matrix)); return stack.size }
    fun restore() { matrix = stack.removeLastOrNull() ?: Matrix() }
    fun translate(dx: Float, dy: Float) { matrix.preTranslate(dx, dy) }
    fun scale(sx: Float, sy: Float) { matrix.preScale(sx, sy) }
    fun rotate(degrees: Float) { matrix.preRotate(degrees) }
    fun concat(m: Matrix?) { if (m != null) matrix.preConcat(m) }
    fun setMatrix(m: Matrix?) { matrix = Matrix(m) }

    fun drawColor(color: Int) = target.eraseColor(color)

    fun drawBitmap(bitmap: Bitmap, m: Matrix, paint: Paint?) {
        val total = Matrix(matrix).apply { preConcat(m) }
        PixelOps.drawInto(target, bitmap, total, paint?.isFilterBitmap == true)
    }

    fun drawBitmap(bitmap: Bitmap, left: Float, top: Float, paint: Paint?) =
        drawBitmap(bitmap, Matrix().apply { setTranslate(left, top) }, paint)

    fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: RectF, paint: Paint?) {
        val s = src ?: Rect(0, 0, bitmap.width, bitmap.height)
        val m = Matrix().apply {
            setTranslate(-s.left.toFloat(), -s.top.toFloat())
            postScale(dst.width() / s.width(), dst.height() / s.height())
            postTranslate(dst.left, dst.top)
        }
        drawBitmap(bitmap, m, paint)
    }

    fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) = drawBitmap(bitmap, src, RectF(dst), paint)

    /** Non-antialiased stroke (the Refine mask brush): pixel centres within strokeWidth/2 of the segment. */
    fun drawLine(startX: Float, startY: Float, stopX: Float, stopY: Float, paint: Paint) {
        val p = mapped(startX, startY)
        val q = mapped(stopX, stopY)
        val half = paint.strokeWidth * scaleOf() / 2f
        if (half <= 0f) return
        val ext = if (paint.strokeCap == Paint.Cap.BUTT) 0f else half
        val dx = q[0] - p[0]
        val dy = q[1] - p[1]
        val len2 = dx * dx + dy * dy
        val round = paint.strokeCap == Paint.Cap.ROUND
        fill(minOf(p[0], q[0]) - half, minOf(p[1], q[1]) - half, maxOf(p[0], q[0]) + half, maxOf(p[1], q[1]) + half, paint) { x, y ->
            if (len2 == 0f) {
                if (round) (x - p[0]) * (x - p[0]) + (y - p[1]) * (y - p[1]) <= half * half
                else kotlin.math.abs(x - p[0]) <= ext && kotlin.math.abs(y - p[1]) <= ext
            } else {
                val len = kotlin.math.sqrt(len2)
                val along = ((x - p[0]) * dx + (y - p[1]) * dy) / len
                val across = kotlin.math.abs((x - p[0]) * dy - (y - p[1]) * dx) / len
                when {
                    round -> {
                        val t = (along / len).coerceIn(0f, 1f)
                        val cx = p[0] + dx * t - x
                        val cy = p[1] + dy * t - y
                        cx * cx + cy * cy <= half * half
                    }
                    else -> across <= half && along >= -ext && along <= len + ext
                }
            }
        }
    }

    fun drawCircle(cx: Float, cy: Float, radius: Float, paint: Paint) {
        val c = mapped(cx, cy)
        val r = radius * scaleOf()
        val outer = if (paint.style == Paint.Style.FILL) r else r + paint.strokeWidth * scaleOf() / 2f
        val inner = if (paint.style == Paint.Style.STROKE) r - paint.strokeWidth * scaleOf() / 2f else -1f
        fill(c[0] - outer, c[1] - outer, c[0] + outer, c[1] + outer, paint) { x, y ->
            val d2 = (x - c[0]) * (x - c[0]) + (y - c[1]) * (y - c[1])
            d2 <= outer * outer && (inner < 0f || d2 >= inner * inner)
        }
    }

    private fun mapped(x: Float, y: Float): FloatArray = floatArrayOf(x, y).also { matrix.mapPoints(it) }

    private fun scaleOf(): Float {
        val v = FloatArray(9).also { matrix.getValues(it) }
        return kotlin.math.sqrt(kotlin.math.abs(v[0] * v[4] - v[1] * v[3]))
    }

    /** Writes [paint] (SRC / CLEAR / SRC_OVER) into every pixel whose centre passes [inside]. */
    private inline fun fill(l: Float, t: Float, r: Float, b: Float, paint: Paint, inside: (Float, Float) -> Boolean) {
        val x0 = kotlin.math.floor(l).toInt().coerceAtLeast(0)
        val y0 = kotlin.math.floor(t).toInt().coerceAtLeast(0)
        val x1 = kotlin.math.ceil(r).toInt().coerceAtMost(target.width - 1)
        val y1 = kotlin.math.ceil(b).toInt().coerceAtMost(target.height - 1)
        if (x0 > x1 || y0 > y1) return
        val mode = (paint.xfermode as? PorterDuffXfermode)?.mode ?: PorterDuff.Mode.SRC_OVER
        val buf = target.buf()
        val stride = target.rowBytes
        val alpha8 = target.config == Bitmap.Config.ALPHA_8
        val sa = paint.color ushr 24
        val srcPremul = if (mode == PorterDuff.Mode.CLEAR) 0 else Bitmap.premul(paint.color)
        target.touched()
        for (y in y0..y1) for (x in x0..x1) {
            if (!inside(x + 0.5f, y + 0.5f)) continue
            if (alpha8) {
                val o = y * stride + x
                val v = when (mode) {
                    PorterDuff.Mode.CLEAR -> 0
                    PorterDuff.Mode.SRC -> sa
                    else -> sa + (((buf.get(o).toInt() and 0xFF) * (255 - sa) + 127) / 255)
                }
                buf.put(o, v.toByte())
            } else {
                val o = y * stride + x * 4
                val v = when (mode) {
                    PorterDuff.Mode.CLEAR -> 0
                    PorterDuff.Mode.SRC -> srcPremul
                    else -> if (sa == 255) srcPremul else blendOver(srcPremul, buf.getInt(o), sa)
                }
                buf.putInt(o, v)
            }
        }
    }

    private fun blendOver(src: Int, dst: Int, sa: Int): Int {
        var out = 0
        for (sh in 0 until 32 step 8) {
            val s = (src ushr sh) and 0xFF
            val d = (dst ushr sh) and 0xFF
            out = out or ((s + (d * (255 - sa) + 127) / 255).coerceAtMost(255) shl sh)
        }
        return out
    }
}

class PorterDuff {
    enum class Mode { CLEAR, SRC, DST, SRC_OVER, DST_OVER, SRC_IN, DST_IN, SRC_OUT, DST_OUT, SRC_ATOP, DST_ATOP, XOR, MULTIPLY, SCREEN }
}

class PorterDuffXfermode(val mode: PorterDuff.Mode)

internal object PixelOps {
    /** Android's createBitmap(src, 0, 0, w, h, m, filter): output bounds = round(m.mapRect(src)). */
    fun transform(src: Bitmap, m: Matrix, filter: Boolean): Bitmap {
        val r = RectF()
        m.mapRect(r, RectF(0f, 0f, src.width.toFloat(), src.height.toFloat()))
        val w = max(1, r.width().roundToInt())
        val h = max(1, r.height().roundToInt())
        val out = Bitmap.createBitmap(w, h, src.config)
        val total = Matrix().apply { setTranslate(-r.left, -r.top); preConcat(m) }
        drawInto(out, src, total, filter)
        return out
    }

    fun scale(src: Bitmap, w: Int, h: Int, filter: Boolean): Bitmap {
        val out = Bitmap.createBitmap(w, h, src.config)
        val m = Matrix().apply { setScale(w.toFloat() / src.width, h.toFloat() / src.height) }
        drawInto(out, src, m, filter)
        return out
    }

    /** Inverse-maps every destination pixel centre into [src]; quarter turns land on exact centres. */
    fun drawInto(dst: Bitmap, src: Bitmap, m: Matrix, filter: Boolean) {
        dst.touched()
        val inv = Matrix()
        if (!m.invert(inv)) return
        val iv = inv.values().map { it.toDouble() }
        val bpp = if (src.config == Bitmap.Config.ALPHA_8) 1 else 4
        val dbpp = if (dst.config == Bitmap.Config.ALPHA_8) 1 else 4
        require(bpp == dbpp) { "drawBitmap between different configs is not supported" }
        val sb = src.buf()
        val db = dst.buf()
        val sw = src.width
        val sh = src.height
        val ss = src.rowBytes
        val ds = dst.rowBytes
        val tmp = IntArray(4)
        for (y in 0 until dst.height) {
            for (x in 0 until dst.width) {
                val cx = x + 0.5
                val cy = y + 0.5
                val w = iv[6] * cx + iv[7] * cy + iv[8]
                val sx = (iv[0] * cx + iv[1] * cy + iv[2]) / w
                val sy = (iv[3] * cx + iv[4] * cy + iv[5]) / w
                if (sx < 0 || sy < 0 || sx >= sw || sy >= sh) continue
                if (!filter) {
                    val px = sx.toInt()
                    val py = sy.toInt()
                    for (c in 0 until bpp) db.put(y * ds + x * bpp + c, sb.get(py * ss + px * bpp + c))
                    continue
                }
                val fx = sx - 0.5
                val fy = sy - 0.5
                val x0 = kotlin.math.floor(fx).toInt()
                val y0 = kotlin.math.floor(fy).toInt()
                val ax = fx - x0
                val ay = fy - y0
                val xa = x0.coerceIn(0, sw - 1)
                val xb = (x0 + 1).coerceIn(0, sw - 1)
                val ya = y0.coerceIn(0, sh - 1)
                val yb = (y0 + 1).coerceIn(0, sh - 1)
                for (c in 0 until bpp) {
                    val p00 = sb.get(ya * ss + xa * bpp + c).toInt() and 0xFF
                    val p10 = sb.get(ya * ss + xb * bpp + c).toInt() and 0xFF
                    val p01 = sb.get(yb * ss + xa * bpp + c).toInt() and 0xFF
                    val p11 = sb.get(yb * ss + xb * bpp + c).toInt() and 0xFF
                    val top = p00 + (p10 - p00) * ax
                    val bot = p01 + (p11 - p01) * ax
                    tmp[c] = (top + (bot - top) * ay + 0.5).toInt().coerceIn(0, 255)
                }
                for (c in 0 until bpp) db.put(y * ds + x * bpp + c, tmp[c].toByte())
            }
        }
    }
}

object BitmapFactory {
    class Options {
        @JvmField var inJustDecodeBounds = false
        @JvmField var inSampleSize = 1
        @JvmField var inPreferredConfig: Bitmap.Config? = Bitmap.Config.ARGB_8888
        @JvmField var inMutable = false
        @JvmField var inScaled = true
        @JvmField var inDither = false
        @JvmField var inPremultiplied = true
        @JvmField var inTempStorage: ByteArray? = null
        @JvmField var inBitmap: Bitmap? = null
        @JvmField var outWidth = -1
        @JvmField var outHeight = -1
        @JvmField var outMimeType: String? = null
        @JvmField var outConfig: Bitmap.Config? = null
    }

    @JvmStatic fun decodeFile(pathName: String): Bitmap? = decodeFile(pathName, null)

    @JvmStatic fun decodeFile(pathName: String, opts: Options?): Bitmap? {
        if (opts?.inJustDecodeBounds == true) {
            // Bounds only: read the JPEG header segments, not the whole file.
            runCatching { ImageCodecs.jpegSize(File(pathName)) }.getOrNull()?.let { (w, h) ->
                opts.outWidth = w
                opts.outHeight = h
                opts.outMimeType = "image/jpeg"
                return null
            }
        }
        return runCatching { File(pathName).readBytes() }.getOrNull()?.let { decodeByteArray(it, 0, it.size, opts) }
    }

    @JvmStatic fun decodeStream(stream: InputStream?): Bitmap? = decodeStream(stream, null, null)

    @JvmStatic fun decodeStream(stream: InputStream?, outPadding: Rect?, opts: Options?): Bitmap? =
        stream?.readBytes()?.let { decodeByteArray(it, 0, it.size, opts) }

    @JvmStatic fun decodeByteArray(data: ByteArray, offset: Int, length: Int): Bitmap? = decodeByteArray(data, offset, length, null)

    @JvmStatic fun decodeByteArray(data: ByteArray, offset: Int, length: Int, opts: Options?): Bitmap? {
        val bytes = if (offset == 0 && length == data.size) data else data.copyOfRange(offset, offset + length)
        if (opts?.inJustDecodeBounds == true) {
            val (w, h, mime) = ImageCodecs.bounds(bytes) ?: return null
            opts.outWidth = w
            opts.outHeight = h
            opts.outMimeType = mime
            return null
        }
        val bmp = ImageCodecs.decode(bytes, null, opts?.inSampleSize ?: 1) ?: return null
        opts?.let {
            it.outWidth = bmp.width
            it.outHeight = bmp.height
            it.outConfig = bmp.config
        }
        return bmp
    }
}

class BitmapRegionDecoder private constructor(private val bytes: ByteArray) {
    private val size = ImageCodecs.bounds(bytes) ?: throw java.io.IOException("Not an image")
    val width: Int get() = size.first
    val height: Int get() = size.second
    var isRecycled = false
        private set

    fun decodeRegion(rect: Rect, options: BitmapFactory.Options?): Bitmap? =
        ImageCodecs.decode(bytes, rect, options?.inSampleSize ?: 1)

    fun recycle() { isRecycled = true }

    companion object {
        @JvmStatic fun newInstance(pathName: String, isShareable: Boolean): BitmapRegionDecoder =
            BitmapRegionDecoder(File(pathName).readBytes())

        @JvmStatic fun newInstance(pathName: String): BitmapRegionDecoder = newInstance(pathName, false)

        @JvmStatic fun newInstance(stream: InputStream, isShareable: Boolean): BitmapRegionDecoder =
            BitmapRegionDecoder(stream.readBytes())
    }
}
