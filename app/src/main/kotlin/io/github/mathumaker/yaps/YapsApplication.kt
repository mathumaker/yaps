package io.github.mathumaker.yaps

import android.app.Application
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.link.LinkServer
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class YapsApplication : Application() {
    @Inject lateinit var linkServer: LinkServer

    override fun onCreate() {
        super.onCreate()
        NativeCvBridge.ensureInitialized()
        // PC Link control socket (adb-only, see LinkServer). Cheap: one idle accept thread.
        linkServer.start()
    }
}
