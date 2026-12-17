package io.github.mathumaker.yaps.core.link

import io.github.mathumaker.yaps.core.model.ProjectManifest
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Scan-folder file operations on the phone's master folder. Paths are `<folder>/<rel>` where
 * `folder` is the scan folder name inside the master folder and `rel` uses `/` separators.
 * The Android app implements this over SAF or the filesystem; tests use [FileSystemLinkFileStore].
 */
interface LinkFileStore {
    /** All regular files under `<folder>/<relDir>` recursively; [LinkFile.rel] is relative to `folder`. */
    fun listFiles(folder: String, relDir: String = ""): List<LinkFile>

    /** Names of the direct sub-directories of `<folder>/<relDir>`. */
    fun listDirs(folder: String, relDir: String): List<String>

    /** File size in bytes, or -1 when the file does not exist. */
    fun size(folder: String, rel: String): Long

    fun sha256(folder: String, rel: String): String?

    /**
     * SHA-256 of many files (null for a missing one), keyed by rel. Stores whose per-file open
     * re-resolves the path (SAF: one directory listing per file) override this to list each
     * directory once.
     */
    fun sha256All(folder: String, rels: List<String>): Map<String, String?> =
        rels.associateWith { sha256(folder, it) }

    fun readBytes(folder: String, rel: String): ByteArray?

    /** Writes the whole file (crash-safe where the backend allows it). */
    fun writeBytes(folder: String, rel: String, bytes: ByteArray)

    /** Moves a file, replacing the target. Must be idempotent-safe when re-run after a crash. */
    fun move(fromFolder: String, fromRel: String, toFolder: String, toRel: String)

    /**
     * Moves many files (`from rel` -> `to rel`), replacing targets. Sources that no longer exist
     * are skipped (moved before a crash). Stores whose per-file [move] / [size] re-resolve paths
     * (SAF: a folder lookup lists every entry) override this to list each directory once.
     */
    fun moveAll(fromFolder: String, moves: List<Pair<String, String>>, toFolder: String) {
        for ((from, to) in moves) {
            if (size(fromFolder, from) < 0) continue
            move(fromFolder, from, toFolder, to)
        }
    }

    /** Sizes of all files under `<folder>/<relDir>`, keyed like [LinkFile.rel] (one listing, not one lookup per file). */
    fun sizes(folder: String, relDir: String): Map<String, Long> =
        listFiles(folder, relDir).associate { it.rel to it.size }

    fun deleteTree(folder: String, rel: String)

    /** Absolute filesystem path reachable by `adb` (null when the storage has no such path). */
    fun absolutePath(folder: String, rel: String = ""): String?
}

data class PhoneProject(
    val projectId: String,
    val folderName: String,
    val manifest: ProjectManifest,
)

/** Result of a [PhoneLinkBackend.transact] block: [write] (when non-null) replaces the manifest. */
data class ManifestTx<T>(val write: ProjectManifest?, val result: T)

/** What the phone app provides to the link: projects, the manifest lock, and app hooks. */
interface PhoneLinkBackend {
    val deviceId: String
    val appVersion: String
    val files: LinkFileStore

    suspend fun listProjects(): List<PhoneProject>

    suspend fun findProject(projectId: String): PhoneProject?

    /**
     * Brings the project to rest before a checkout: flushes the editor's pending (debounced)
     * edits and cancels phone-side pipeline work, so the checkout hash is final.
     */
    suspend fun quiesce(projectId: String)

    /**
     * Read-modify-write of `project.json` under the project's lock. [block] may do (suspend)
     * file work, e.g. moving checked-in files into place, before the manifest is swapped.
     */
    suspend fun <T> transact(projectId: String, block: suspend (ProjectManifest) -> ManifestTx<T>): T

    /** Creates a new, empty scan (used when a conflicting check-in is saved as "<name> (PC)"). */
    suspend fun createProject(name: String): PhoneProject

    /** Called after files of a project were replaced: drop caches, refresh UI. */
    suspend fun afterCheckin(projectId: String)

    fun nowIso(): String

    fun nowEpochMs(): Long = System.currentTimeMillis()
}

/** [LinkFileStore] over a plain directory (phone `file://` master folders, JVM tests). */
class FileSystemLinkFileStore(private val root: File) : LinkFileStore {

    private fun fileOf(folder: String, rel: String): File {
        val f = if (rel.isEmpty()) File(root, folder) else File(File(root, folder), rel)
        return f
    }

    override fun listFiles(folder: String, relDir: String): List<LinkFile> {
        val folderDir = File(root, folder)
        val start = if (relDir.isEmpty()) folderDir else File(folderDir, relDir)
        if (!start.isDirectory) return emptyList()
        val out = ArrayList<LinkFile>()
        start.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(folderDir).invariantSeparatorsPath
            out.add(LinkFile(rel = rel, size = f.length()))
        }
        return out.sortedBy { it.rel }
    }

    override fun listDirs(folder: String, relDir: String): List<String> =
        fileOf(folder, relDir).listFiles()?.filter { it.isDirectory }?.map { it.name }.orEmpty()

    override fun size(folder: String, rel: String): Long {
        val f = fileOf(folder, rel)
        return if (f.isFile) f.length() else -1L
    }

    override fun sha256(folder: String, rel: String): String? {
        val f = fileOf(folder, rel)
        if (!f.isFile) return null
        return f.inputStream().use { Sha256.hex(it) }
    }

    override fun readBytes(folder: String, rel: String): ByteArray? {
        val f = fileOf(folder, rel)
        return if (f.isFile) f.readBytes() else null
    }

    override fun writeBytes(folder: String, rel: String, bytes: ByteArray) {
        val target = fileOf(folder, rel)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
        tmp.outputStream().use { out ->
            out.write(bytes)
            out.flush()
            runCatching { out.fd.sync() }
        }
        moveReplacing(tmp, target)
    }

    override fun move(fromFolder: String, fromRel: String, toFolder: String, toRel: String) {
        val from = fileOf(fromFolder, fromRel)
        if (!from.isFile) throw IOException("No such file: $fromFolder/$fromRel")
        val to = fileOf(toFolder, toRel)
        to.parentFile?.mkdirs()
        moveReplacing(from, to)
    }

    override fun deleteTree(folder: String, rel: String) {
        fileOf(folder, rel).deleteRecursively()
    }

    override fun absolutePath(folder: String, rel: String): String =
        fileOf(folder, rel).absolutePath.replace('\\', '/')

    private fun moveReplacing(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
