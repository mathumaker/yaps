package android.view

import android.content.Context

/** PC stand-in: only `context` and haptics (a no-op without a vibrator). */
open class View(val context: Context) {
    fun performHapticFeedback(feedbackConstant: Int): Boolean = false
}

class Window
