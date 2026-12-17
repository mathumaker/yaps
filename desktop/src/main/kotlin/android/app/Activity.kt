package android.app

import android.content.Context
import java.io.File

/** PC stand-in so `(view.context as? Activity)?.window` compiles; never instantiated on the PC. */
abstract class Activity : Context(File("."), File(".")) {
    val window: android.view.Window = android.view.Window()
}
