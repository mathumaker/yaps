package androidx.compose.ui.graphics

import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.util.Collections
import java.util.WeakHashMap

/**
 * PC version of Android's `Bitmap.asImageBitmap()`. Android wraps the same pixels for free; here the
 * pixels are copied into a Skia bitmap, so the result is cached per bitmap and re-copied only when
 * the bitmap's [android.graphics.Bitmap.generationId] changes (Refine's live mask overlay).
 */
private class Converted(val generation: Int, val image: ImageBitmap)

private val converted = Collections.synchronizedMap(WeakHashMap<android.graphics.Bitmap, Converted>())

fun android.graphics.Bitmap.asImageBitmap(): ImageBitmap {
    val gen = generationId
    converted[this]?.takeIf { it.generation == gen }?.let { return it.image }
    val alpha8 = config == android.graphics.Bitmap.Config.ALPHA_8
    val info = ImageInfo(
        width,
        height,
        if (alpha8) ColorType.ALPHA_8 else ColorType.RGBA_8888,
        if (alpha8) ColorAlphaType.PREMUL else ColorAlphaType.PREMUL,
    )
    val bytes = ByteArray(rowBytes * height)
    jniPixels!!.duplicate().apply { clear() }.get(bytes)
    val skia = org.jetbrains.skia.Bitmap()
    skia.allocPixels(info)
    skia.installPixels(info, bytes, rowBytes)
    skia.setImmutable()
    val image = skia.asComposeImageBitmap()
    converted[this] = Converted(gen, image)
    return image
}
