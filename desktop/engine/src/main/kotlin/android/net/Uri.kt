package android.net

import java.io.File

/** JVM stand-in: on the PC every scan file is a plain path, so a Uri is just a file. */
class Uri private constructor(val file: File) {
    val scheme: String get() = "file"
    val path: String get() = file.absolutePath
    override fun toString(): String = file.toURI().toString()
    override fun equals(other: Any?): Boolean = other is Uri && other.file == file
    override fun hashCode(): Int = file.hashCode()

    companion object {
        @JvmStatic fun fromFile(file: File): Uri = Uri(file.absoluteFile)

        /** `file:` URIs and plain paths (the PC has no content providers). */
        @JvmStatic fun parse(uriString: String): Uri =
            if (uriString.startsWith("file:", ignoreCase = true)) Uri(File(java.net.URI(uriString)))
            else Uri(File(uriString).absoluteFile)
    }
}
