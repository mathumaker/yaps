package io.github.mathumaker.yaps.core.link

import io.github.mathumaker.yaps.core.model.ProjectManifest
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Pure-JVM [ScanRootEndpoint] over a plain filesystem directory (e.g. Windows drive-letter
 * pendrives, local YAPS folders, and JVM unit tests).
 */
class FileSystemScanEndpoint(
    private val rootDir: File,
) : ScanRootEndpoint {

    override suspend fun listProjects(): List<SyncProjectInfo> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val dirs = rootDir.listFiles() ?: return emptyList()
        val out = ArrayList<SyncProjectInfo>()
        for (dir in dirs) {
            if (!dir.isDirectory || dir.name.startsWith(".")) continue
            if (File(dir, ScanSyncPaths.COPY_IN_PROGRESS_MARKER).exists()) continue
            val manifest = readManifest(dir.name) ?: continue
            val manifestBytes = File(dir, LinkProtocol.MANIFEST_FILE).let { if (it.isFile) it.length() else 0L }
            val pageBytes = manifest.pages.sumOf {
                it.sourceSizeBytes.coerceAtLeast(0L) + it.processed.sizeBytes.coerceAtLeast(0L)
            }
            val exportBytes = manifest.exports.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            out.add(
                SyncProjectInfo(
                    projectId = manifest.projectId,
                    folderName = dir.name,
                    name = manifest.name,
                    updatedAt = manifest.updatedAt,
                    pageCount = manifest.activePages().size,
                    totalBytes = manifestBytes + pageBytes + exportBytes,
                ),
            )
        }
        return out.sortedBy { it.folderName }
    }

    override suspend fun readManifest(folderName: String): ProjectManifest? {
        val dir = resolveFolder(folderName)
        val primary = File(dir, LinkProtocol.MANIFEST_FILE)
        if (primary.isFile) {
            runCatching {
                ScanSyncPaths.manifestJson.decodeFromString(
                    ProjectManifest.serializer(),
                    primary.readText(Charsets.UTF_8),
                )
            }.getOrNull()?.let { return it }
        }
        val backup = File(dir, "${LinkProtocol.MANIFEST_FILE}.tmp")
        if (backup.isFile) {
            return runCatching {
                ScanSyncPaths.manifestJson.decodeFromString(
                    ProjectManifest.serializer(),
                    backup.readText(Charsets.UTF_8),
                )
            }.getOrNull()
        }
        return null
    }

    override suspend fun listProjectFiles(folderName: String): Map<String, EndpointFileMeta> {
        val dir = resolveFolder(folderName)
        if (!dir.isDirectory) return emptyMap()
        val out = LinkedHashMap<String, EndpointFileMeta>()
        fun walk(current: File, prefix: String) {
            val children = current.listFiles() ?: return
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    if (prefix.isEmpty() && (
                            child.name == ScanSyncPaths.EXPORT_CACHE_DIR ||
                                child.name == LinkProtocol.INCOMING_DIR ||
                                child.name == ScanSyncPaths.XFER_STAGING_DIR
                            )
                    ) {
                        continue
                    }
                    walk(child, rel)
                } else if (child.isFile && ScanSyncPaths.isSyncableRelativePath(rel)) {
                    out[rel] = EndpointFileMeta(
                        relativePath = rel,
                        sizeBytes = child.length().coerceAtLeast(0L),
                        lastModifiedMs = child.lastModified().coerceAtLeast(0L),
                    )
                }
            }
        }
        walk(dir, "")
        return out
    }

    override suspend fun openRead(folderName: String, relativePath: String): InputStream {
        val norm = ScanSyncPaths.normalizeRelativePath(relativePath)
        val file = File(resolveFolder(folderName), norm)
        if (!file.isFile) throw FileNotFoundException("$folderName/$norm")
        return FileInputStream(file)
    }

    override suspend fun sha256Batch(
        folderName: String,
        relativePaths: List<String>,
    ): Map<String, String> {
        val dir = resolveFolder(folderName)
        val out = HashMap<String, String>(relativePaths.size)
        for (rel in relativePaths) {
            val norm = ScanSyncPaths.normalizeRelativePath(rel)
            val file = File(dir, norm)
            if (file.isFile) {
                out[rel] = FileInputStream(file).use { Sha256.hex(it) }
            }
        }
        return out
    }

    override suspend fun createStagingFolder(desiredFolderName: String): String {
        rootDir.mkdirs()
        val token = UUID.randomUUID().toString().replace("-", "").take(12)
        val stagedRel = "${ScanSyncPaths.XFER_STAGING_DIR}/$token"
        val stagedDir = File(rootDir, stagedRel)
        if (!stagedDir.mkdirs() && !stagedDir.isDirectory) {
            throw IOException("Unable to create staging folder: ${stagedDir.absolutePath}")
        }
        File(stagedDir, ScanSyncPaths.COPY_IN_PROGRESS_MARKER).writeText("1", Charsets.UTF_8)
        return stagedRel
    }

    override suspend fun writeFilesToFolder(
        folderName: String,
        files: List<Pair<String, () -> InputStream>>,
        onBytes: (Long) -> Unit,
    ) {
        val dir = resolveFolder(folderName)
        val buf = ByteArray(64 * 1024)
        for ((rel, openStream) in files) {
            val norm = ScanSyncPaths.normalizeRelativePath(rel)
            val target = File(dir, norm)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp.${shortId()}")
            try {
                openStream().use { input ->
                    FileOutputStream(tmp).use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            if (read > 0) {
                                output.write(buf, 0, read)
                                onBytes(read.toLong())
                            }
                        }
                        output.flush()
                    }
                }
                moveAtomic(tmp, target)
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
        }
    }

    override suspend fun stageAndApplyUpdateFiles(
        destFolderName: String,
        files: List<Pair<String, () -> InputStream>>,
        onBytes: (Long) -> Unit,
    ) {
        if (files.isEmpty()) return
        val token = UUID.randomUUID().toString().replace("-", "").take(10)
        val stageRelDir = "${LinkProtocol.INCOMING_DIR}/$token/${LinkProtocol.STAGING_FILES_DIR}"
        val stagedFolderArg = "$destFolderName/$stageRelDir"
        try {
            writeFilesToFolder(stagedFolderArg, files, onBytes)
            val destRoot = resolveFolder(destFolderName)
            val stageRoot = resolveFolder(stagedFolderArg)
            for ((rel, _) in files) {
                val norm = ScanSyncPaths.normalizeRelativePath(rel)
                val stagedFile = File(stageRoot, norm)
                if (!stagedFile.isFile) continue
                val finalFile = File(destRoot, norm)
                finalFile.parentFile?.mkdirs()
                moveAtomic(stagedFile, finalFile)
            }
        } finally {
            File(resolveFolder(destFolderName), "${LinkProtocol.INCOMING_DIR}/$token").deleteRecursively()
        }
    }

    override suspend fun writeManifestAtomic(folderName: String, manifest: ProjectManifest) {
        val dir = resolveFolder(folderName)
        dir.mkdirs()
        val target = File(dir, LinkProtocol.MANIFEST_FILE)
        val tmp = File(dir, "${LinkProtocol.MANIFEST_FILE}.tmp.${shortId()}")
        try {
            val bytes = ScanSyncPaths.manifestJson.encodeToString(ProjectManifest.serializer(), manifest)
                .toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
            }
            moveAtomic(tmp, target)
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    override suspend fun promoteStagedFolder(
        stagedFolderName: String,
        desiredFinalFolderName: String,
    ): String {
        val stagedDir = resolveFolder(stagedFolderName)
        if (!stagedDir.isDirectory) {
            throw IOException("Staged folder missing: $stagedFolderName")
        }
        File(stagedDir, ScanSyncPaths.COPY_IN_PROGRESS_MARKER).delete()

        val base = sanitizeFolderName(desiredFinalFolderName)
        val existingLower = rootDir.listFiles()
            ?.map { it.name.lowercase() }
            ?.toSet()
            .orEmpty()
        val finalName = makeUniqueName(base, existingLower)
        val finalDir = File(rootDir, finalName)
        try {
            Files.move(stagedDir.toPath(), finalDir.toPath())
        } catch (_: IOException) {
            if (!stagedDir.renameTo(finalDir)) {
                throw IOException("Failed to promote staged folder $stagedFolderName -> $finalName")
            }
        }
        return finalName
    }

    override suspend fun deleteFiles(folderName: String, relativePaths: List<String>) {
        val dir = resolveFolder(folderName)
        for (rel in relativePaths) {
            val norm = ScanSyncPaths.normalizeRelativePath(rel)
            File(dir, norm).delete()
        }
    }

    override suspend fun deleteProjectFolder(folderName: String): Boolean {
        val dir = resolveFolder(folderName)
        if (!dir.exists()) return false
        return dir.deleteRecursively()
    }

    override suspend fun availableSpaceBytes(): Long? {
        if (!rootDir.exists()) return null
        return rootDir.usableSpace.takeIf { it > 0L }
    }

    private fun resolveFolder(folderName: String): File {
        val unified = folderName.replace('\\', '/').trim()
        val parts = unified.split('/')
        val isSingle = parts.size == 1 && LinkPaths.isSafeId(parts[0])
        val isXferStaging = parts.size == 2 &&
            parts[0] == ScanSyncPaths.XFER_STAGING_DIR &&
            LinkPaths.isSafeId(parts[1])
        val isIncomingStaging = (parts.size == 3 || (parts.size == 4 && parts[3] == LinkProtocol.STAGING_FILES_DIR)) &&
            LinkPaths.isSafeId(parts[0]) &&
            parts[1] == LinkProtocol.INCOMING_DIR &&
            LinkPaths.isSafeId(parts[2])
        require(isSingle || isXferStaging || isIncomingStaging) { "Unsafe folderName: $folderName" }
        val rootPath = rootDir.toPath().toAbsolutePath().normalize()
        val candidatePath = parts.fold(rootPath) { acc, seg -> acc.resolve(seg) }.normalize()
        require(candidatePath.startsWith(rootPath) && candidatePath != rootPath) { "Path escape in folderName: $folderName" }
        val candidate = candidatePath.toFile()
        if (rootDir.exists() && candidate.exists()) {
            val realRoot = rootDir.toPath().toRealPath()
            val realCandidate = candidate.toPath().toRealPath()
            require(realCandidate.startsWith(realRoot) && realCandidate != realRoot) {
                "Symlink escape in folderName: $folderName"
            }
        }
        return candidate
    }

    private fun moveAtomic(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun shortId(): String = UUID.randomUUID().toString().replace("-", "").take(8)

    private fun sanitizeFolderName(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]"), "_")
            .replace(Regex("\\s+"), "_")
            .replace(Regex("_+"), "_")
            .trim('.', '_', ' ')
            .take(80)
        return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "Scan" else cleaned
    }

    private fun makeUniqueName(baseName: String, existingLower: Set<String>): String {
        if (baseName.lowercase() !in existingLower) return baseName
        var idx = 2
        while (true) {
            val candidate = "${baseName}_$idx"
            if (candidate.lowercase() !in existingLower) return candidate
            idx++
        }
    }
}
