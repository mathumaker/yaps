package androidx.exifinterface.media

import java.io.File
import java.io.RandomAccessFile

/** Reads the EXIF Orientation tag (0x0112) of a JPEG; everything else reports its default. */
class ExifInterface(path: String) {
    private val orientation: Int? = runCatching { readOrientation(File(path)) }.getOrNull()

    fun getAttributeInt(tag: String, defaultValue: Int): Int =
        if (tag == TAG_ORIENTATION) orientation ?: defaultValue else defaultValue

    fun getAttribute(tag: String): String? = if (tag == TAG_ORIENTATION) orientation?.toString() else null

    companion object {
        const val TAG_ORIENTATION = "Orientation"
        const val ORIENTATION_UNDEFINED = 0
        const val ORIENTATION_NORMAL = 1
        const val ORIENTATION_FLIP_HORIZONTAL = 2
        const val ORIENTATION_ROTATE_180 = 3
        const val ORIENTATION_FLIP_VERTICAL = 4
        const val ORIENTATION_TRANSPOSE = 5
        const val ORIENTATION_ROTATE_90 = 6
        const val ORIENTATION_TRANSVERSE = 7
        const val ORIENTATION_ROTATE_270 = 8

        private fun readOrientation(file: File): Int? {
            RandomAccessFile(file, "r").use { f ->
                if (f.readUnsignedShort() != 0xFFD8) return null
                while (f.filePointer < f.length()) {
                    val marker = f.readUnsignedShort()
                    if (marker and 0xFF00 != 0xFF00 || marker == 0xFFDA) return null
                    val len = f.readUnsignedShort()
                    if (marker == 0xFFE1) {
                        val data = ByteArray(len - 2).also { f.readFully(it) }
                        return parseApp1(data)
                    }
                    f.seek(f.filePointer + len - 2)
                }
            }
            return null
        }

        private fun parseApp1(d: ByteArray): Int? {
            if (d.size < 14 || String(d, 0, 4, Charsets.ISO_8859_1) != "Exif") return null
            val base = 6
            val little = d[base] == 'I'.code.toByte()
            fun u16(o: Int) = if (little) (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
            else ((d[o].toInt() and 0xFF) shl 8) or (d[o + 1].toInt() and 0xFF)
            fun u32(o: Int) = if (little) u16(o) or (u16(o + 2) shl 16) else (u16(o) shl 16) or u16(o + 2)
            val ifd = base + u32(base + 4)
            val n = u16(ifd)
            for (i in 0 until n) {
                val e = ifd + 2 + i * 12
                if (e + 12 > d.size) return null
                if (u16(e) == 0x0112) return u16(e + 8)
            }
            return null
        }
    }
}
