package io.github.mathumaker.yaps.desktop

import io.github.mathumaker.yaps.core.link.LinkProtocol
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Discovers and remembers each pendrive's YAPS scans folder in `<home>/usb_roots.json`, keyed by
 * volume serial (`XXXX-XXXX`), so Windows drive-letter changes (`E:\` -> `F:\`) auto-resolve.
 */
class UsbRootStore(private val file: File) {
    @Serializable
    private data class SavedRoots(
        val roots: Map<String, String> = emptyMap(),
    )

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    fun savedSubPath(volumeSerial: String): String? = synchronized(lock) {
        loadMap()[normalizeSerial(volumeSerial)]
    }

    fun saveSubPath(volumeSerial: String, relativeSubPath: String) = synchronized(lock) {
        val map = loadMap().toMutableMap()
        map[normalizeSerial(volumeSerial)] = normalizeSubPath(relativeSubPath)
        writeMap(map)
    }

    fun clearSubPath(volumeSerial: String) = synchronized(lock) {
        val map = loadMap().toMutableMap()
        if (map.remove(normalizeSerial(volumeSerial)) != null) {
            writeMap(map)
        }
    }

    /**
     * Auto-discovery order on [drive]:
     * 1. Saved `relativeSubPath` for `volumeSerial` (if directory exists).
     * 2. Standard subfolders: `YAPS`, `Scans`, `YAPS Scans`, `YAPS_Scans`.
     * 3. Any direct child directory containing at least one `<child>/project.json`.
     * 4. Drive root itself if any direct child contains `project.json`.
     * Returns `null` when none are found (`needsSetup = true`).
     */
    fun resolveScansRoot(drive: UsbDriveInfo): File? {
        val root = File(drive.rootPath)
        if (!root.isDirectory) return null

        // 1. Saved path for this volume serial
        val saved = savedSubPath(drive.volumeSerial)
        if (saved != null) {
            val savedDir = resolveChild(root, saved)
            if (savedDir != null && savedDir.isDirectory) {
                return savedDir
            }
        }

        // 2. Standard subfolders (exact or case-insensitive direct child)
        val children = root.listFiles()?.filter { it.isDirectory }.orEmpty()
        for (std in STANDARD_SUBFOLDERS) {
            val exact = File(root, std)
            if (exact.isDirectory) return exact
            val ci = children.firstOrNull { it.name.equals(std, ignoreCase = true) }
            if (ci != null && ci.isDirectory) return ci
        }

        // 3. Any direct child directory containing at least one <child>/project.json
        val sortedChildren = children
            .filter { !isIgnoredSystemDir(it.name) }
            .sortedBy { it.name.lowercase() }
        for (child in sortedChildren) {
            if (containsScanSubfolder(child)) {
                return child
            }
        }

        // 4. Drive root itself if any direct child contains project.json
        if (containsScanSubfolder(root)) {
            return root
        }

        return null
    }

    /**
     * Resolves a user-selected directory [chosen] on [drive], saves its relative subpath, and
     * returns the canonical directory. Returns `null` if [chosen] is not inside [drive.rootPath].
     */
    fun saveChosenFolder(drive: UsbDriveInfo, chosen: File): File? {
        val rootPath = File(drive.rootPath).toPath().toAbsolutePath().normalize()
        val chosenPath = chosen.toPath().toAbsolutePath().normalize()
        if (!chosenPath.startsWith(rootPath)) return null
        val rel = rootPath.relativize(chosenPath).toString().replace('\\', '/')
        saveSubPath(drive.volumeSerial, rel)
        return chosenPath.toFile()
    }

    fun createDefaultYapsFolder(drive: UsbDriveInfo): File {
        val root = File(drive.rootPath)
        val dir = File(root, DEFAULT_YAPS_FOLDER)
        if (!dir.exists() && !dir.mkdirs()) {
            throw java.io.IOException("Could not create ${dir.absolutePath}")
        }
        saveSubPath(drive.volumeSerial, DEFAULT_YAPS_FOLDER)
        return dir
    }

    private fun containsScanSubfolder(dir: File): Boolean {
        val entries = dir.listFiles() ?: return false
        return entries.any { child ->
            child.isDirectory &&
                !isIgnoredSystemDir(child.name) &&
                File(child, LinkProtocol.MANIFEST_FILE).isFile
        }
    }

    private fun resolveChild(root: File, relativeSubPath: String): File? {
        val norm = normalizeSubPath(relativeSubPath)
        if (norm.isEmpty()) return root
        val parts = norm.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return null
        return File(root, parts.joinToString(File.separator))
    }

    private fun loadMap(): Map<String, String> {
        if (!file.isFile) return emptyMap()
        return runCatching {
            json.decodeFromString(SavedRoots.serializer(), file.readText(Charsets.UTF_8)).roots
        }.getOrDefault(emptyMap())
    }

    private fun writeMap(map: Map<String, String>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(json.encodeToString(SavedRoots.serializer(), SavedRoots(map)), Charsets.UTF_8)
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val DEFAULT_YAPS_FOLDER = "YAPS"
        val STANDARD_SUBFOLDERS = listOf("YAPS", "Scans", "YAPS Scans", "YAPS_Scans")

        private fun normalizeSerial(serial: String): String = serial.trim().uppercase()

        private fun normalizeSubPath(raw: String): String =
            raw.replace('\\', '/').trim().trim('/')

        private fun isIgnoredSystemDir(name: String): Boolean =
            name.startsWith(".") ||
                name.equals("System Volume Information", ignoreCase = true) ||
                name.equals("\$RECYCLE.BIN", ignoreCase = true)
    }
}
