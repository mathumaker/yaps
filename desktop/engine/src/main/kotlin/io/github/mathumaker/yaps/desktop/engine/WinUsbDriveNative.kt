package io.github.mathumaker.yaps.desktop.engine

import io.github.mathumaker.yaps.core.cv.NativeCvBridge

/**
 * Win32 USB / removable drive enumeration via `yaps_native.dll` (`usb_drives_win32.cpp`).
 * Returns `null` when the native library or entry point is unavailable so callers can
 * fall back cleanly without failing.
 */
object WinUsbDriveNative {
    /**
     * Each entry is tab-delimited:
     * `"root\tlabel\tserialHex\tfsName\tfreeBytes\ttotalBytes"`.
     * Returns `null` if native JNI is unavailable (`UnsatisfiedLinkError`), or an array
     * (possibly empty) if native enumeration ran.
     */
    fun listRemovableDrives(): Array<String>? {
        if (!NativeCvBridge.ensureInitialized()) return null
        return try {
            nativeListRemovableDrives()
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    @JvmStatic
    private external fun nativeListRemovableDrives(): Array<String>
}
