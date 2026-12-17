package android.content

import android.net.Uri

/** JVM stand-in for the editor's "open PDF" / "share PDF" intents (see [Context.startActivity]). */
class Intent(var action: String? = null) {
    var data: Uri? = null
    var type: String? = null
    var flags: Int = 0
    val extras = linkedMapOf<String, Any?>()

    fun setDataAndType(data: Uri?, type: String?): Intent = apply { this.data = data; this.type = type }
    fun addFlags(flags: Int): Intent = apply { this.flags = this.flags or flags }
    fun putExtra(name: String, value: Any?): Intent = apply { extras[name] = value }

    companion object {
        const val ACTION_VIEW = "android.intent.action.VIEW"
        const val ACTION_SEND = "android.intent.action.SEND"
        const val ACTION_CHOOSER = "android.intent.action.CHOOSER"
        const val EXTRA_STREAM = "android.intent.extra.STREAM"
        const val EXTRA_SUBJECT = "android.intent.extra.SUBJECT"
        const val EXTRA_INTENT = "android.intent.extra.INTENT"
        const val FLAG_GRANT_READ_URI_PERMISSION = 1
        const val FLAG_ACTIVITY_NEW_TASK = 0x10000000

        @JvmStatic fun createChooser(target: Intent, title: CharSequence?): Intent =
            Intent(ACTION_CHOOSER).putExtra(EXTRA_INTENT, target)
    }
}
