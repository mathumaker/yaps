package io.github.mathumaker.yaps.desktop.engine

import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import java.nio.ByteBuffer

/** memset for direct buffers (yaps_native); a Java loop if the DLL is not loaded. */
object NativeMem {
    private val native: Boolean by lazy { runCatching { NativeCvBridge.ensureInitialized() }.getOrDefault(false) }

    fun zero(buf: ByteBuffer, bytes: Int) {
        if (native && runCatching { nativeZero(buf, bytes.toLong()) }.isSuccess) return
        var i = 0
        while (i + 8 <= bytes) { buf.putLong(i, 0L); i += 8 }
        while (i < bytes) { buf.put(i, 0); i++ }
    }

    /** Page-locked (pinned) GPU-mapped host memory, or null (no GPU / YAPS_PINNED=0 / failure). */
    fun allocPinned(bytes: Int): ByteBuffer? {
        if (!pinnedEnabled) return null
        return runCatching { nativeAllocPinned(bytes.toLong()) }.getOrNull()
    }

    fun freePinned(buf: ByteBuffer) {
        runCatching { nativeFreePinned(buf) }
    }

    private val pinnedEnabled: Boolean by lazy {
        System.getenv("YAPS_PINNED") != "0" && QuadWarpGpu.available
    }

    @JvmStatic private external fun nativeZero(buf: ByteBuffer, bytes: Long)
    @JvmStatic private external fun nativeAllocPinned(bytes: Long): ByteBuffer?
    @JvmStatic private external fun nativeFreePinned(buf: ByteBuffer)
}
