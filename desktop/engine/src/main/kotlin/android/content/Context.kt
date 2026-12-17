package android.content

import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

/** JVM stand-in: only what the YAPS engines read (cache/files dirs and bundled assets). */
open class Context(
    val filesDir: File,
    val cacheDir: File,
) {
    val assets: AssetManager = AssetManager()

    val applicationContext: Context get() = this

    /**
     * The PC's answer to the editor's intents: VIEW opens the file in its Windows app (the PDF
     * viewer); SEND ("Share") shows the file selected in Explorer, where it can be dragged anywhere.
     */
    open fun startActivity(intent: Intent) {
        val target = (intent.extras[Intent.EXTRA_INTENT] as? Intent) ?: intent
        val uri = target.data ?: target.extras[Intent.EXTRA_STREAM] as? android.net.Uri
            ?: throw IllegalArgumentException("No file in intent ${target.action}")
        when (target.action) {
            Intent.ACTION_VIEW -> java.awt.Desktop.getDesktop().open(uri.file)
            else -> ProcessBuilder("explorer.exe", "/select,", uri.file.absolutePath).start()
        }
    }

    class AssetManager {
        /** Assets are packaged as classpath resources (core/native-cv/src/main/assets). */
        fun open(fileName: String): InputStream =
            Context::class.java.classLoader.getResourceAsStream(fileName)
                ?: throw FileNotFoundException("asset $fileName")
    }
}
