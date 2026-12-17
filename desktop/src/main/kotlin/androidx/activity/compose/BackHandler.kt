package androidx.activity.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * PC stand-in for the Android back stack: Esc, the mouse "back" button and the window's close
 * button all dispatch here, and (as on Android) the most recently added enabled handler wins.
 */
class DesktopBackDispatcher {
    internal class Entry(var enabled: Boolean, var onBack: () -> Unit)

    private val entries = ArrayList<Entry>()

    internal fun add(e: Entry) = synchronized(entries) { entries.add(e) }
    internal fun remove(e: Entry) = synchronized(entries) { entries.remove(e) }

    /** Returns false when no handler is enabled (the caller then does its own default). */
    fun dispatch(): Boolean {
        val top = synchronized(entries) { entries.lastOrNull { it.enabled } } ?: return false
        top.onBack()
        return true
    }
}

val LocalDesktopBackDispatcher = staticCompositionLocalOf { DesktopBackDispatcher() }

@Composable
fun BackHandler(enabled: Boolean = true, onBack: () -> Unit) {
    val dispatcher = LocalDesktopBackDispatcher.current
    val entry = remember { DesktopBackDispatcher.Entry(enabled, onBack) }
    SideEffect {
        entry.enabled = enabled
        entry.onBack = onBack
    }
    DisposableEffect(dispatcher, entry) {
        dispatcher.add(entry)
        onDispose { dispatcher.remove(entry) }
    }
}
