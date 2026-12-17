package androidx.core.view

import android.view.View
import android.view.Window

/** PC stand-in: there are no system bars to recolour. */
object WindowCompat {
    @JvmStatic fun getInsetsController(window: Window, view: View): WindowInsetsControllerCompat = WindowInsetsControllerCompat()
}

class WindowInsetsControllerCompat {
    var isAppearanceLightStatusBars: Boolean = false
    var isAppearanceLightNavigationBars: Boolean = false
}
