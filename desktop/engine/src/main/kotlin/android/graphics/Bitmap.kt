package android.graphics

import io.github.mathumaker.yaps.desktop.engine.ImageCodecs
import java.io.OutputStream
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * JVM stand-in for android.graphics.Bitmap with the SAME memory layout the phone's C++ engines see:
 * ARGB_8888 = premultiplied R,G,B,A bytes per pixel, ALPHA_8 = one byte per pixel, rows packed
 * (stride = width * bytesPerPixel). The native BitmapGuard reads the `jni*` fields.
 */
class Bitmap private constructor(
    width: Int,
    height: Int,
    private var cfg: Config,
    /** False only for decoder targets that overwrite every pixel (skips re-zeroing a pooled buffer). */
    zeroed: Boolean = true,
) {
    enum class Config(internal val bytesPerPixel: Int, internal val nativeFormat: Int) {
        ALPHA_8(1, 8),
        RGB_565(2, 4),
        ARGB_4444(2, 7),
        ARGB_8888(4, 1),
        RGBA_F16(8, 9),
        HARDWARE(4, 1),
    }

    enum class CompressFormat { JPEG, PNG, WEBP, WEBP_LOSSY, WEBP_LOSSLESS }

    @JvmField val jniWidth: Int = width

    @JvmField val jniHeight: Int = height

    @JvmField val jniStride: Int = width * storageConfig(cfg).bytesPerPixel

    @JvmField val jniFormat: Int = storageConfig(cfg).nativeFormat

    // Pool-sized backing store (or exactly sized when small); jniPixels is the bitmap's window into it.
    private var poolBase: ByteBuffer? = PixelPool.take(jniStride * height, zeroed)

    @JvmField var jniPixels: ByteBuffer? = poolBase!!.slice(0, jniStride * height).order(ByteOrder.nativeOrder())

    // Pooled buffers go back to the pool exactly once: on recycle() or, if never recycled, when the
    // bitmap is collected (pinned buffers must be freed explicitly, the GC cannot release them).
    private val poolReturn: java.lang.ref.Cleaner.Cleanable? =
        if (poolBase!!.capacity() >= PixelPool.MIN_POOLED) PixelPool.cleaner.register(this, PixelPool.Return(poolBase!!)) else null

    init {
        require(width > 0 && height > 0) { "width and height must be > 0 (got ${width}x$height)" }
        cfg = storageConfig(cfg)
    }

    val width: Int get() = jniWidth
    val height: Int get() = jniHeight
    val config: Config get() = cfg
    val rowBytes: Int get() = jniStride
    val byteCount: Int get() = jniStride * jniHeight
    val allocationByteCount: Int get() = byteCount
    val isMutable: Boolean get() = true
    val isRecycled: Boolean get() = jniPixels == null
    val isPremultiplied: Boolean get() = cfg == Config.ARGB_8888
    var density: Int = 0
    private var hasAlphaFlag: Boolean = cfg == Config.ALPHA_8

    fun hasAlpha(): Boolean = hasAlphaFlag
    fun setHasAlpha(hasAlpha: Boolean) {
        hasAlphaFlag = hasAlpha
    }

    internal fun buf(): ByteBuffer = jniPixels ?: throw IllegalStateException("Can't use a recycled bitmap")

    /** Like Android's getGenerationId(): changes whenever Kotlin code writes pixels (PC UI redraw key). */
    @Volatile var generationId: Int = 0
        private set

    internal fun touched() { generationId++ }

    fun recycle() {
        poolBase ?: return
        jniPixels = null
        poolBase = null
        poolReturn?.clean()
    }

    fun eraseColor(color: Int) {
        val b = buf()
        touched()
        if (cfg == Config.ALPHA_8) {
            val a = (color ushr 24).toByte()
            for (i in 0 until byteCount) b.put(i, a)
        } else {
            val p = premul(color)
            for (i in 0 until jniWidth * jniHeight) b.putInt(i * 4, p)
        }
    }

    // ---- pixel access (unpremultiplied ARGB ints, like Android) ---------------------------------

    fun getPixel(x: Int, y: Int): Int {
        val b = buf()
        return if (cfg == Config.ALPHA_8) {
            (b.get(y * jniStride + x).toInt() and 0xFF) shl 24
        } else {
            unpremul(b.getInt(y * jniStride + x * 4))
        }
    }

    fun setPixel(x: Int, y: Int, color: Int) {
        val b = buf()
        touched()
        if (cfg == Config.ALPHA_8) {
            b.put(y * jniStride + x, (color ushr 24).toByte())
        } else {
            b.putInt(y * jniStride + x * 4, premul(color))
        }
    }

    fun getPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
        val b = buf()
        for (row in 0 until height) {
            var o = offset + row * stride
            if (cfg == Config.ALPHA_8) {
                var p = (y + row) * jniStride + x
                repeat(width) {
                    pixels[o++] = (b.get(p++).toInt() and 0xFF) shl 24
                }
            } else {
                var p = (y + row) * jniStride + x * 4
                repeat(width) {
                    pixels[o++] = unpremul(b.getInt(p))
                    p += 4
                }
            }
        }
    }

    fun setPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) {
        val b = buf()
        touched()
        for (row in 0 until height) {
            var o = offset + row * stride
            if (cfg == Config.ALPHA_8) {
                var p = (y + row) * jniStride + x
                repeat(width) { b.put(p++, (pixels[o++] ushr 24).toByte()) }
            } else {
                var p = (y + row) * jniStride + x * 4
                repeat(width) {
                    b.putInt(p, premul(pixels[o++]))
                    p += 4
                }
            }
        }
    }

    /** Raw bytes in storage layout, exactly like Android. */
    fun copyPixelsToBuffer(dst: Buffer) {
        val src = buf().duplicate().apply { clear() }
        when (dst) {
            is ByteBuffer -> dst.put(src)
            is java.nio.IntBuffer -> dst.put(src.order(ByteOrder.nativeOrder()).asIntBuffer())
            else -> throw UnsupportedOperationException("copyPixelsToBuffer(${dst::class.simpleName})")
        }
    }

    fun copyPixelsFromBuffer(src: Buffer) {
        val dst = buf().duplicate().apply { clear() }
        touched()
        when (src) {
            is ByteBuffer -> {
                val s = src.duplicate()
                s.limit(s.position() + byteCount)
                dst.put(s)
                src.position(src.position() + byteCount)
            }
            is java.nio.IntBuffer -> dst.order(ByteOrder.nativeOrder()).asIntBuffer().put(src)
            else -> throw UnsupportedOperationException("copyPixelsFromBuffer(${src::class.simpleName})")
        }
    }

    fun copy(config: Config, isMutable: Boolean): Bitmap {
        val target = storageConfig(config)
        val out = Bitmap(jniWidth, jniHeight, target)
        if (target == cfg) {
            out.buf().put(buf().duplicate().apply { clear() })
        } else {
            val px = IntArray(jniWidth * jniHeight)
            getPixels(px, 0, jniWidth, 0, 0, jniWidth, jniHeight)
            out.setPixels(px, 0, jniWidth, 0, 0, jniWidth, jniHeight)
        }
        out.hasAlphaFlag = hasAlphaFlag
        return out
    }

    fun extractAlpha(): Bitmap {
        val out = Bitmap(jniWidth, jniHeight, Config.ALPHA_8)
        val b = buf()
        val o = out.buf()
        if (cfg == Config.ALPHA_8) {
            o.put(b.duplicate().apply { clear() })
        } else {
            for (i in 0 until jniWidth * jniHeight) o.put(i, b.get(i * 4 + 3))
        }
        return out
    }

    fun compress(format: CompressFormat, quality: Int, stream: OutputStream): Boolean =
        ImageCodecs.encode(this, format, quality, stream)

    fun sameAs(other: Bitmap?): Boolean =
        other != null && other.jniWidth == jniWidth && other.jniHeight == jniHeight && other.cfg == cfg &&
            other.buf().duplicate().apply { clear() } == buf().duplicate().apply { clear() }

    fun prepareToDraw() {}

    companion object {
        /** RGB_565 / 4444 / F16 / HARDWARE are stored as 8888 on the PC (only 8888 + A_8 reach the engines). */
        private fun storageConfig(c: Config): Config = if (c == Config.ALPHA_8) Config.ALPHA_8 else Config.ARGB_8888

        // Byte order in memory: R, G, B, A. Read as a little-endian int that is 0xAABBGGRR.
        private fun packRgba(r: Int, g: Int, b: Int, a: Int): Int =
            if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
                (a shl 24) or (b shl 16) or (g shl 8) or r
            } else {
                (r shl 24) or (g shl 16) or (b shl 8) or a
            }

        /** Skia's SkMulDiv255Round. */
        private fun mulDiv255Round(a: Int, b: Int): Int {
            val prod = a * b + 128
            return (prod + (prod shr 8)) shr 8
        }

        internal fun premul(argb: Int): Int {
            val a = argb ushr 24
            var r = (argb shr 16) and 0xFF
            var g = (argb shr 8) and 0xFF
            var b = argb and 0xFF
            if (a != 255) {
                r = mulDiv255Round(r, a)
                g = mulDiv255Round(g, a)
                b = mulDiv255Round(b, a)
            }
            return packRgba(r, g, b, a)
        }

        internal fun unpremul(stored: Int): Int {
            val r: Int
            val g: Int
            val b: Int
            val a: Int
            if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) {
                r = stored and 0xFF; g = (stored shr 8) and 0xFF; b = (stored shr 16) and 0xFF; a = stored ushr 24
            } else {
                r = stored ushr 24; g = (stored shr 16) and 0xFF; b = (stored shr 8) and 0xFF; a = stored and 0xFF
            }
            if (a == 255) return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            if (a == 0) return 0
            // Skia SkUnPreMultiply: scale = (255 << 24) / a, value = (c * scale + (1 << 23)) >> 24
            val scale = ((255L shl 24) + a / 2) / a
            fun un(c: Int) = (((c * scale) + (1L shl 23)) shr 24).toInt().coerceAtMost(255)
            return (a shl 24) or (un(r) shl 16) or (un(g) shl 8) or un(b)
        }

        @JvmStatic
        fun createBitmap(width: Int, height: Int, config: Config): Bitmap = Bitmap(width, height, config)

        /** Desktop-only: a bitmap whose pixels the caller overwrites completely (decoder output). */
        internal fun createForOverwrite(width: Int, height: Int, config: Config): Bitmap =
            Bitmap(width, height, config, zeroed = false)

        @JvmStatic
        fun createBitmap(width: Int, height: Int, config: Config, hasAlpha: Boolean): Bitmap =
            Bitmap(width, height, config).also { it.hasAlphaFlag = hasAlpha }

        @JvmStatic
        fun createBitmap(colors: IntArray, width: Int, height: Int, config: Config): Bitmap =
            Bitmap(width, height, config).also { it.setPixels(colors, 0, width, 0, 0, width, height) }

        @JvmStatic
        fun createBitmap(colors: IntArray, offset: Int, stride: Int, width: Int, height: Int, config: Config): Bitmap =
            Bitmap(width, height, config).also { it.setPixels(colors, offset, stride, 0, 0, width, height) }

        @JvmStatic
        fun createBitmap(src: Bitmap): Bitmap = src.copy(src.config, true)

        @JvmStatic
        fun createBitmap(src: Bitmap, x: Int, y: Int, width: Int, height: Int): Bitmap =
            createBitmap(src, x, y, width, height, null, false)

        /**
         * Like Android: when [m] is null or identity the region is copied exactly; quarter turns are
         * exact pixel transposes; any other matrix is resampled (bilinear when [filter]).
         */
        @JvmStatic
        fun createBitmap(src: Bitmap, x: Int, y: Int, width: Int, height: Int, m: Matrix?, filter: Boolean): Bitmap {
            // Android only returns `src` itself for IMMUTABLE bitmaps; every bitmap here is mutable.
            val region = Bitmap(width, height, src.config)
            val bpp = src.cfg.bytesPerPixel
            val sb = src.buf()
            val rb = region.buf()
            for (row in 0 until height) {
                for (i in 0 until width * bpp) {
                    rb.put(row * region.jniStride + i, sb.get((y + row) * src.jniStride + x * bpp + i))
                }
            }
            region.hasAlphaFlag = src.hasAlphaFlag
            if (m == null || m.isIdentity) return region
            return PixelOps.transform(region, m, filter)
        }

        @JvmStatic
        fun createScaledBitmap(src: Bitmap, dstWidth: Int, dstHeight: Int, filter: Boolean): Bitmap {
            if (dstWidth == src.width && dstHeight == src.height) return src.copy(src.config, true)
            return PixelOps.scale(src, dstWidth, dstHeight, filter)
        }
    }
}

/**
 * Reuses large pixel buffers across bitmaps. A page allocates ~100 MB of bitmaps (decode, warp,
 * filter, MRC layers); fresh direct buffers cost a page fault per 4 KB plus zeroing on every
 * allocation and are only released when the GC runs. Recycled buffers come back here (4 MB size
 * classes, at most [MAX_POOLED] bytes) and are handed out zeroed, so a new bitmap is still
 * all-transparent exactly like Android's. Small buffers bypass the pool. Bitmaps that are never
 * recycled are freed by the GC as before (the pool holds no reference to buffers in use).
 */
internal object PixelPool {
    const val MIN_POOLED = 1 shl 20
    val cleaner: java.lang.ref.Cleaner = java.lang.ref.Cleaner.create()
    private val pinned = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ByteBuffer, Boolean>())

    /** Cleaner action; must not reference the Bitmap. */
    class Return(private val base: ByteBuffer) : Runnable {
        override fun run() = give(base)
    }
    private const val CLASS = 4 shl 20
    private const val MAX_POOLED = 1536L shl 20
    private val free = HashMap<Int, ArrayDeque<ByteBuffer>>()
    private var pooledBytes = 0L

    fun take(bytes: Int, zeroed: Boolean = true): ByteBuffer {
        if (bytes < MIN_POOLED) return ByteBuffer.allocateDirect(bytes)
        val cls = ((bytes.toLong() + CLASS - 1) / CLASS * CLASS).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val reused = synchronized(this) {
            free[cls]?.removeLastOrNull()?.also { pooledBytes -= it.capacity() }
        } ?: return (io.github.mathumaker.yaps.desktop.engine.NativeMem.allocPinned(cls)?.also { synchronized(this) { pinned.add(it) } }
            ?: ByteBuffer.allocateDirect(cls))
        if (zeroed) io.github.mathumaker.yaps.desktop.engine.NativeMem.zero(reused, bytes)
        return reused
    }

    fun give(base: ByteBuffer) {
        if (base.capacity() < MIN_POOLED) return
        val freeNow = synchronized(this) {
            if (pooledBytes + base.capacity() > MAX_POOLED) {
                pinned.remove(base) // pinned: free natively below; otherwise the GC frees it
            } else {
                free.getOrPut(base.capacity()) { ArrayDeque() }.addLast(base)
                pooledBytes += base.capacity()
                false
            }
        }
        if (freeNow) io.github.mathumaker.yaps.desktop.engine.NativeMem.freePinned(base)
    }
}
