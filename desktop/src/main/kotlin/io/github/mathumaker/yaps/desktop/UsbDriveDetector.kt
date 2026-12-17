package io.github.mathumaker.yaps.desktop

import io.github.mathumaker.yaps.desktop.engine.WinUsbDriveNative
import java.io.File
import java.util.concurrent.TimeUnit
import javax.swing.filechooser.FileSystemView

data class UsbDriveInfo(
    val rootPath: String,
    val label: String,
    val volumeSerial: String,
    val fileSystem: String,
    val freeBytes: Long,
    val totalBytes: Long,
) {
    val deviceId: String get() = "usb:$volumeSerial"
    val driveLetter: String get() = rootPath.trimEnd('\\', '/').ifEmpty { rootPath }
    val displayName: String
        get() = if (label.isNotBlank()) "$label ($driveLetter)" else "USB ($driveLetter)"
}

/** Enumerates currently mounted removable / USB mass-storage drives. Injectable for unit tests. */
fun interface UsbDriveDetector {
    fun listDrives(): List<UsbDriveInfo>
}

object EmptyUsbDriveDetector : UsbDriveDetector {
    override fun listDrives(): List<UsbDriveInfo> = emptyList()
}

/**
 * Production Windows USB drive detector.
 * Tries the native Win32 JNI enumerator (`WinUsbDriveNative.listRemovableDrives()`) first, and
 * falls back to a cached JVM + PowerShell CIM detector if the prebuilt DLL does not export it yet.
 */
object WindowsUsbDriveDetector : UsbDriveDetector {
    private const val FALLBACK_CACHE_TTL_MS = 4_000L

    @Volatile
    private var cachedRootsKey: String = ""

    @Volatile
    private var cachedAtMs: Long = 0L

    @Volatile
    private var cachedFallback: List<UsbDriveInfo> = emptyList()

    private val lock = Any()

    override fun listDrives(): List<UsbDriveInfo> {
        val nativeLines = WinUsbDriveNative.listRemovableDrives()
        if (nativeLines != null) {
            return parseNativeLines(nativeLines)
        }
        return listDrivesFallback()
    }

    internal fun parseNativeLines(lines: Array<String>): List<UsbDriveInfo> =
        lines.mapNotNull { line ->
            val parts = line.split('\t')
            if (parts.size < 6) return@mapNotNull null
            val root = parts[0].trim()
            val label = parts[1].trim()
            val serial = formatSerialHex(parts[2].trim())
            val fs = parts[3].trim()
            val free = parts[4].trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val total = parts[5].trim().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            if (root.isEmpty() || serial.isEmpty()) return@mapNotNull null
            UsbDriveInfo(
                rootPath = root,
                label = label,
                volumeSerial = serial,
                fileSystem = fs,
                freeBytes = free,
                totalBytes = total,
            )
        }

    private fun listDrivesFallback(): List<UsbDriveInfo> {
        if (!System.getProperty("os.name", "").contains("Windows", ignoreCase = true)) {
            return emptyList()
        }
        val sysDrive = (System.getenv("SystemDrive") ?: "C:").trimEnd('\\', '/').uppercase()
        val roots = File.listRoots().orEmpty()
            .filter { r ->
                val letter = r.absolutePath.trimEnd('\\', '/').uppercase()
                letter != "C:" && letter != sysDrive && r.exists() && r.totalSpace > 0L
            }
            .sortedBy { it.absolutePath }
        if (roots.isEmpty()) return emptyList()

        val rootsKey = roots.joinToString("|") { it.absolutePath }
        val now = System.currentTimeMillis()
        if (rootsKey == cachedRootsKey && now - cachedAtMs < FALLBACK_CACHE_TTL_MS) {
            return cachedFallback
        }

        synchronized(lock) {
            val now2 = System.currentTimeMillis()
            if (rootsKey == cachedRootsKey && now2 - cachedAtMs < FALLBACK_CACHE_TTL_MS) {
                return cachedFallback
            }
            val result = queryViaPowerShell(roots) ?: queryViaFileSystemView(roots)
            cachedRootsKey = rootsKey
            cachedAtMs = System.currentTimeMillis()
            cachedFallback = result
            return result
        }
    }

    private fun queryViaPowerShell(roots: List<File>): List<UsbDriveInfo>? = runCatching {
        val script = """
            @@usbDisks = @(Get-CimInstance Win32_DiskDrive -ErrorAction SilentlyContinue | Where-Object { @@_.InterfaceType -eq 'USB' })
            @@usbLetters = New-Object System.Collections.Generic.HashSet[string]
            foreach (@@d in @@usbDisks) {
                @@parts = Get-CimAssociatedInstance -InputObject @@d -ResultClassName Win32_DiskPartition -ErrorAction SilentlyContinue
                foreach (@@p in @@parts) {
                    @@lds = Get-CimAssociatedInstance -InputObject @@p -ResultClassName Win32_LogicalDisk -ErrorAction SilentlyContinue
                    foreach (@@ld in @@lds) {
                        if (@@ld.DeviceID) { [void]@@usbLetters.Add(@@ld.DeviceID.ToUpper()) }
                    }
                }
            }
            @@all = Get-CimInstance Win32_LogicalDisk -ErrorAction SilentlyContinue
            foreach (@@ld in @@all) {
                if (-not @@ld.DeviceID) { continue }
                @@id = @@ld.DeviceID.ToUpper()
                if (@@id -eq 'C:' -or @@id -eq @@env:SystemDrive.ToUpper()) { continue }
                if (@@ld.DriveType -eq 2 -or @@usbLetters.Contains(@@id)) {
                    if (-not @@ld.VolumeSerialNumber) { continue }
                    @@lbl = if (@@ld.VolumeName) { @@ld.VolumeName -replace "[\t\r\n]", " " } else { "" }
                    @@fs = if (@@ld.FileSystem) { @@ld.FileSystem -replace "[\t\r\n]", " " } else { "" }
                    @@free = if (@@ld.FreeSpace) { [int64]@@ld.FreeSpace } else { 0 }
                    @@size = if (@@ld.Size) { [int64]@@ld.Size } else { 0 }
                    Write-Output ("{0}`t{1}`t{2}`t{3}`t{4}`t{5}" -f (@@id + "\"), @@lbl, @@ld.VolumeSerialNumber, @@fs, @@free, @@size)
                }
            }
        """.trimIndent().replace("@@", "$")
        val sysRoot = System.getenv("SystemRoot")?.takeIf { it.isNotBlank() } ?: "C:\\Windows"
        val psExe = File(sysRoot, "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
            .takeIf { it.isFile }?.absolutePath ?: "powershell.exe"
        val proc = ProcessBuilder(
            psExe,
            "-NoProfile",
            "-NonInteractive",
            "-Command",
            script,
        ).redirectErrorStream(true).start()
        proc.outputStream.close()
        var output = ""
        val reader = kotlin.concurrent.thread(isDaemon = true) {
            output = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        }
        if (!proc.waitFor(4, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return null
        }
        reader.join(1_000)
        if (proc.exitValue() != 0) return null
        val rootPaths = roots.map { it.absolutePath.uppercase() }.toSet()
        val lines = output.lineSequence().toList()
        parseNativeLines(lines.toTypedArray()).filter { it.rootPath.uppercase() in rootPaths }
    }.getOrNull()

    private fun queryViaFileSystemView(roots: List<File>): List<UsbDriveInfo> {
        val fsv = runCatching { FileSystemView.getFileSystemView() }.getOrNull() ?: return emptyList()
        return roots.mapNotNull { root ->
            val desc = runCatching { fsv.getSystemTypeDescription(root) }.getOrNull().orEmpty()
            if (!desc.contains("Removable", ignoreCase = true) && !desc.contains("USB", ignoreCase = true)) {
                return@mapNotNull null
            }
            val display = runCatching { fsv.getSystemDisplayName(root) }.getOrNull().orEmpty()
            val label = display.substringBeforeLast(" (").trim().takeIf { it != root.absolutePath } ?: ""
            val letter = root.absolutePath.trimEnd('\\', '/').uppercase()
            val serial = "VOL-${letter.trimEnd(':')}"
            UsbDriveInfo(
                rootPath = root.absolutePath,
                label = label,
                volumeSerial = serial,
                fileSystem = "",
                freeBytes = root.usableSpace.coerceAtLeast(0L),
                totalBytes = root.totalSpace.coerceAtLeast(0L),
            )
        }
    }

    internal fun formatSerialHex(raw: String): String {
        val clean = raw.replace("-", "").trim().uppercase()
        if (clean.length == 8 && clean.all { it in '0'..'9' || it in 'A'..'F' }) {
            return "${clean.substring(0, 4)}-${clean.substring(4, 8)}"
        }
        return raw.trim().uppercase()
    }
}
