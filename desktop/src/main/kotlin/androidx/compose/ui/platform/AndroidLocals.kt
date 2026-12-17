package androidx.compose.ui.platform

import androidx.compose.runtime.staticCompositionLocalOf

/** PC stand-ins for Android's `LocalContext` / `LocalView` (provided by the desktop editor window). */
val LocalContext = staticCompositionLocalOf<android.content.Context> { error("LocalContext not provided") }
val LocalView = staticCompositionLocalOf<android.view.View> { error("LocalView not provided") }
