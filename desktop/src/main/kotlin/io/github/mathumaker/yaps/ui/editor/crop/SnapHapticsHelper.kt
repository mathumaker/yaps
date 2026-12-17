package io.github.mathumaker.yaps.ui.editor.crop

import android.content.Context
import android.view.View

/** PC version of the phone's snap / corner-grab haptics: a PC has no vibrator. */
object SnapHapticsHelper {
    fun triggerSnapTick(view: View, context: Context, enabled: Boolean) = Unit
    fun triggerCornerGrabTick(view: View, enabled: Boolean) = Unit
}
