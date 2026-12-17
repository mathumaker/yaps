package io.github.mathumaker.yaps.core.link

import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class TransferMode {
    COPY,
    TRANSFER,
    UPDATE,
}

data class EndpointFileMeta(
    val relativePath: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long = 0L,
)

data class SyncProjectInfo(
    val projectId: String,
    val folderName: String,
    val name: String,
    val updatedAt: String,
    val pageCount: Int,
    val totalBytes: Long,
)

data class TransferProgress(
    val phase: String,
    val filesDone: Int,
    val filesTotal: Int,
    val bytesDone: Long,
    val bytesTotal: Long,
)

data class TransferResult(
    val effectiveMode: TransferMode,
    val destinationFolderName: String,
    val destinationProjectId: String,
    val filesCopied: Int,
    val filesDeleted: Int,
    val filesSkipped: Int,
    val bytesTransferred: Long,
    val sourceDeleted: Boolean,
)

interface ScanRootEndpoint {
    suspend fun listProjects(): List<SyncProjectInfo>

    suspend fun readManifest(folderName: String): ProjectManifest?

    /**
     * Single listing pass per folder tree. Must exclude `.export_cache`, `.yaps_incoming`,
     * `.yaps_xfer`, `*.tmp`, `*.tmp.*`, `*.part`, and `.yaps_copy_in_progress`.
     */
    suspend fun listProjectFiles(folderName: String): Map<String, EndpointFileMeta>

    suspend fun openRead(folderName: String, relativePath: String): InputStream

    /** Batch single-listing SHA-256 hash for same-size mutable files. */
    suspend fun sha256Batch(folderName: String, relativePaths: List<String>): Map<String, String>

    /** Creates `.yaps_xfer/<token>` or a folder marked with `.yaps_copy_in_progress`. */
    suspend fun createStagingFolder(desiredFolderName: String): String

    /** Batch write using cached dir listings — no per-file `findFile`. */
    suspend fun writeFilesToFolder(
        folderName: String,
        files: List<Pair<String, () -> InputStream>>,
        onBytes: (Long) -> Unit,
    )

    suspend fun writeManifestAtomic(folderName: String, manifest: ProjectManifest)

    /** Promotes staged copy to final folder name, ensuring uniqueness if collision. */
    suspend fun promoteStagedFolder(stagedFolderName: String, desiredFinalFolderName: String): String

    suspend fun deleteFiles(folderName: String, relativePaths: List<String>)

    suspend fun deleteProjectFolder(folderName: String): Boolean

    suspend fun availableSpaceBytes(): Long?

    /**
     * Stages modified files for an in-place [TransferMode.UPDATE] and applies them to [destFolderName].
     * Implementations that support fast batch move (SAF/local) should stage into
     * `<destFolderName>/.yaps_incoming/<token>/files/` and batch-move into place before
     * `project.json` is written last.
     */
    suspend fun stageAndApplyUpdateFiles(
        destFolderName: String,
        files: List<Pair<String, () -> InputStream>>,
        onBytes: (Long) -> Unit,
    ) {
        writeFilesToFolder(destFolderName, files, onBytes)
    }
}

object ScanSyncPaths {
    const val XFER_STAGING_DIR = ".yaps_xfer"
    const val EXPORT_CACHE_DIR = ".export_cache"
    const val COPY_IN_PROGRESS_MARKER = ".yaps_copy_in_progress"
    const val PART_SUFFIX = ".part"

    @OptIn(ExperimentalSerializationApi::class)
    val manifestJson: Json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    fun normalizeRelativePath(raw: String): String = LinkPaths.normalize(raw)

    fun isSyncableRelativePath(raw: String): Boolean {
        val norm = runCatching { normalizeRelativePath(raw) }.getOrNull() ?: return false
        val firstSegment = norm.substringBefore('/')
        if (firstSegment == EXPORT_CACHE_DIR ||
            firstSegment == LinkProtocol.INCOMING_DIR ||
            firstSegment == XFER_STAGING_DIR ||
            firstSegment == COPY_IN_PROGRESS_MARKER
        ) {
            return false
        }
        val fileName = norm.substringAfterLast('/')
        if (fileName == COPY_IN_PROGRESS_MARKER ||
            fileName.endsWith(".tmp") ||
            fileName.contains(".tmp.") ||
            fileName.endsWith(PART_SUFFIX)
        ) {
            return false
        }
        return true
    }
}

class ScanSyncEngine {

    suspend fun findMatchingDestination(
        sourceManifest: ProjectManifest,
        dest: ScanRootEndpoint,
    ): SyncProjectInfo? {
        val destProjects = dest.listProjects()
        return findMatchingInList(sourceManifest, destProjects)
    }

    private fun findMatchingInList(
        sourceManifest: ProjectManifest,
        destProjects: List<SyncProjectInfo>,
    ): SyncProjectInfo? {
        destProjects.firstOrNull { it.projectId == sourceManifest.projectId }?.let { return it }
        val targetName = sourceManifest.name.trim()
        if (targetName.isNotEmpty()) {
            destProjects.firstOrNull { it.name.trim().equals(targetName, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    suspend fun execute(
        source: ScanRootEndpoint,
        sourceFolderName: String,
        dest: ScanRootEndpoint,
        mode: TransferMode,
        onProgress: (TransferProgress) -> Unit = {},
    ): TransferResult {
        val sourceManifest = source.readManifest(sourceFolderName)
            ?: throw IOException("Source project manifest not found in $sourceFolderName")

        if (mode == TransferMode.TRANSFER && sourceManifest.hostLease != null) {
            throw IllegalStateException("Project is currently being edited on PC — take back first")
        }

        val destProjects = dest.listProjects()
        val matchedDest = if (mode == TransferMode.UPDATE) {
            findMatchingInList(sourceManifest, destProjects)
        } else {
            null
        }

        if (mode == TransferMode.UPDATE && matchedDest != null) {
            val destManifest = dest.readManifest(matchedDest.folderName)
            if (destManifest != null) {
                return executeUpdate(
                    source = source,
                    sourceFolderName = sourceFolderName,
                    sourceManifest = sourceManifest,
                    dest = dest,
                    destMatch = matchedDest,
                    destManifest = destManifest,
                    onProgress = onProgress,
                )
            }
        }

        val effectiveMode = if (mode == TransferMode.UPDATE) TransferMode.COPY else mode
        return executeCopyOrTransfer(
            source = source,
            sourceFolderName = sourceFolderName,
            sourceManifest = sourceManifest,
            dest = dest,
            destProjects = destProjects,
            requestedMode = mode,
            effectiveMode = effectiveMode,
            onProgress = onProgress,
        )
    }

    private suspend fun executeCopyOrTransfer(
        source: ScanRootEndpoint,
        sourceFolderName: String,
        sourceManifest: ProjectManifest,
        dest: ScanRootEndpoint,
        destProjects: List<SyncProjectInfo>,
        requestedMode: TransferMode,
        effectiveMode: TransferMode,
        onProgress: (TransferProgress) -> Unit,
    ): TransferResult {
        onProgress(TransferProgress("Scanning files", 0, 0, 0L, 0L))
        val srcFiles = source.listProjectFiles(sourceFolderName)
        val dataFiles = srcFiles
            .filterKeys { it != LinkProtocol.MANIFEST_FILE && ScanSyncPaths.isSyncableRelativePath(it) }
            .toSortedMap()
        val totalBytes = dataFiles.values.sumOf { it.sizeBytes }
        val totalFiles = dataFiles.size

        checkFreeSpace(dest, totalBytes)

        val existingIds = destProjects.map { it.projectId }.toHashSet()
        val destProjectId = if (sourceManifest.projectId !in existingIds) {
            sourceManifest.projectId
        } else {
            mintProjectId()
        }
        val destManifest = sourceManifest.copy(
            projectId = destProjectId,
            hostLease = null,
        )

        val stagedFolder = dest.createStagingFolder(sourceFolderName)
        val finalFolderName: String
        val bytesTransferred = AtomicLong(0L)
        val filesDone = AtomicInteger(0)

        try {
            if (dataFiles.isNotEmpty()) {
                onProgress(TransferProgress("Copying files", 0, totalFiles, 0L, totalBytes))
                val providers = buildStreamProviders(
                    source = source,
                    sourceFolderName = sourceFolderName,
                    relativePaths = dataFiles.keys.toList(),
                    filesDone = filesDone,
                )
                dest.writeFilesToFolder(stagedFolder, providers) { delta ->
                    if (delta > 0L) {
                        val done = bytesTransferred.addAndGet(delta)
                        onProgress(
                            TransferProgress(
                                phase = "Copying files",
                                filesDone = filesDone.get().coerceAtMost(totalFiles),
                                filesTotal = totalFiles,
                                bytesDone = done.coerceAtMost(totalBytes),
                                bytesTotal = totalBytes,
                            ),
                        )
                    }
                }
            }

            onProgress(
                TransferProgress(
                    phase = "Writing manifest",
                    filesDone = totalFiles,
                    filesTotal = totalFiles,
                    bytesDone = totalBytes,
                    bytesTotal = totalBytes,
                ),
            )
            dest.writeManifestAtomic(stagedFolder, destManifest)
            finalFolderName = dest.promoteStagedFolder(stagedFolder, sourceFolderName)
        } catch (t: Throwable) {
            runCatching { dest.deleteProjectFolder(stagedFolder) }
            throw t
        }

        // Verification gate: re-list destination fresh and verify every file + manifest
        onProgress(
            TransferProgress(
                phase = "Verifying transfer",
                filesDone = totalFiles,
                filesTotal = totalFiles,
                bytesDone = totalBytes,
                bytesTotal = totalBytes,
            ),
        )
        verifyCopiedFiles(dest, finalFolderName, dataFiles)
        val verifiedManifest = dest.readManifest(finalFolderName)
            ?: throw IOException("Verification failed: destination project.json could not be read in $finalFolderName")
        if (verifiedManifest.projectId != destProjectId || verifiedManifest.pages.size != sourceManifest.pages.size) {
            throw IOException(
                "Verification failed: destination manifest mismatch in $finalFolderName " +
                    "(pages ${verifiedManifest.pages.size} vs ${sourceManifest.pages.size})",
            )
        }

        val sourceDeleted = if (requestedMode == TransferMode.TRANSFER) {
            onProgress(
                TransferProgress(
                    phase = "Removing source",
                    filesDone = totalFiles,
                    filesTotal = totalFiles,
                    bytesDone = totalBytes,
                    bytesTotal = totalBytes,
                ),
            )
            source.deleteProjectFolder(sourceFolderName)
        } else {
            false
        }

        return TransferResult(
            effectiveMode = effectiveMode,
            destinationFolderName = finalFolderName,
            destinationProjectId = destProjectId,
            filesCopied = dataFiles.size,
            filesDeleted = 0,
            filesSkipped = 0,
            bytesTransferred = bytesTransferred.get().coerceAtLeast(totalBytes),
            sourceDeleted = sourceDeleted,
        )
    }

    private suspend fun executeUpdate(
        source: ScanRootEndpoint,
        sourceFolderName: String,
        sourceManifest: ProjectManifest,
        dest: ScanRootEndpoint,
        destMatch: SyncProjectInfo,
        destManifest: ProjectManifest,
        onProgress: (TransferProgress) -> Unit,
    ): TransferResult {
        onProgress(TransferProgress("Scanning files", 0, 0, 0L, 0L))
        val srcFiles = source.listProjectFiles(sourceFolderName)
        val destFiles = dest.listProjectFiles(destMatch.folderName)

        val srcData = srcFiles.filterKeys { it != LinkProtocol.MANIFEST_FILE && ScanSyncPaths.isSyncableRelativePath(it) }
        val destData = destFiles.filterKeys { it != LinkProtocol.MANIFEST_FILE && ScanSyncPaths.isSyncableRelativePath(it) }

        val toDelete = destData.keys.filter { it !in srcData }.sorted()
        val toCopySet = LinkedHashSet<String>()
        val sameSizeMutableToHash = ArrayList<String>()

        val srcProcessedHints = buildProcessedHashMap(sourceManifest)
        val dstProcessedHints = buildProcessedHashMap(destManifest)
        val srcMaskHints = buildMaskVersionMap(sourceManifest)
        val dstMaskHints = buildMaskVersionMap(destManifest)
        val srcExportHints = buildExportCreatedAtMap(sourceManifest)
        val dstExportHints = buildExportCreatedAtMap(destManifest)

        for ((rel, srcMeta) in srcData) {
            val dstMeta = destData[rel]
            if (dstMeta == null || srcMeta.sizeBytes != dstMeta.sizeBytes) {
                toCopySet += rel
                continue
            }
            if (isImmutableSourceFile(rel)) {
                continue
            }
            val hintChanged = when {
                rel in srcProcessedHints ->
                    srcProcessedHints[rel] != dstProcessedHints[rel]
                rel in srcMaskHints ->
                    srcMaskHints[rel] != dstMaskHints[rel]
                rel in srcExportHints ->
                    srcExportHints[rel] != dstExportHints[rel]
                else -> false
            }
            if (hintChanged) {
                toCopySet += rel
            } else {
                sameSizeMutableToHash += rel
            }
        }

        if (sameSizeMutableToHash.isNotEmpty()) {
            onProgress(TransferProgress("Comparing modified files", 0, sameSizeMutableToHash.size, 0L, 0L))
            val srcHashes = source.sha256Batch(sourceFolderName, sameSizeMutableToHash)
            val dstHashes = dest.sha256Batch(destMatch.folderName, sameSizeMutableToHash)
            for (rel in sameSizeMutableToHash) {
                val sHash = srcHashes[rel]
                val dHash = dstHashes[rel]
                if (sHash.isNullOrEmpty() || sHash != dHash) {
                    toCopySet += rel
                }
            }
        }

        val toCopy = toCopySet.sorted()
        val bytesToCopy = toCopy.sumOf { srcData[it]?.sizeBytes ?: 0L }
        if (bytesToCopy > 0L) {
            checkFreeSpace(dest, bytesToCopy)
        }

        val bytesTransferred = AtomicLong(0L)
        val filesDone = AtomicInteger(0)
        val totalFiles = toCopy.size

        if (toCopy.isNotEmpty()) {
            onProgress(TransferProgress("Updating files", 0, totalFiles, 0L, bytesToCopy))
            val providers = buildStreamProviders(
                source = source,
                sourceFolderName = sourceFolderName,
                relativePaths = toCopy,
                filesDone = filesDone,
            )
            dest.stageAndApplyUpdateFiles(destMatch.folderName, providers) { delta ->
                if (delta > 0L) {
                    val done = bytesTransferred.addAndGet(delta)
                    onProgress(
                        TransferProgress(
                            phase = "Updating files",
                            filesDone = filesDone.get().coerceAtMost(totalFiles),
                            filesTotal = totalFiles,
                            bytesDone = done.coerceAtMost(bytesToCopy),
                            bytesTotal = bytesToCopy,
                        ),
                    )
                }
            }

            onProgress(
                TransferProgress(
                    phase = "Verifying update",
                    filesDone = totalFiles,
                    filesTotal = totalFiles,
                    bytesDone = bytesToCopy,
                    bytesTotal = bytesToCopy,
                ),
            )
            val expectedCopied = toCopy.associateWith { srcData.getValue(it) }
            verifyCopiedFiles(dest, destMatch.folderName, expectedCopied)
        }

        if (toDelete.isNotEmpty()) {
            onProgress(
                TransferProgress(
                    phase = "Removing deleted files",
                    filesDone = totalFiles,
                    filesTotal = totalFiles,
                    bytesDone = bytesToCopy,
                    bytesTotal = bytesToCopy,
                ),
            )
            dest.deleteFiles(destMatch.folderName, toDelete)
        }

        onProgress(
            TransferProgress(
                phase = "Writing manifest",
                filesDone = totalFiles,
                filesTotal = totalFiles,
                bytesDone = bytesToCopy,
                bytesTotal = bytesToCopy,
            ),
        )
        val updatedManifest = sourceManifest.copy(
            projectId = destMatch.projectId,
            hostLease = null,
        )
        dest.writeManifestAtomic(destMatch.folderName, updatedManifest)

        val verifiedManifest = dest.readManifest(destMatch.folderName)
            ?: throw IOException("Verification failed: destination project.json missing after update")
        if (verifiedManifest.projectId != destMatch.projectId || verifiedManifest.pages.size != sourceManifest.pages.size) {
            throw IOException("Verification failed: destination manifest mismatch after update")
        }

        return TransferResult(
            effectiveMode = TransferMode.UPDATE,
            destinationFolderName = destMatch.folderName,
            destinationProjectId = destMatch.projectId,
            filesCopied = toCopy.size,
            filesDeleted = toDelete.size,
            filesSkipped = srcData.size - toCopy.size,
            bytesTransferred = bytesTransferred.get().coerceAtLeast(bytesToCopy),
            sourceDeleted = false,
        )
    }

    private fun buildStreamProviders(
        source: ScanRootEndpoint,
        sourceFolderName: String,
        relativePaths: List<String>,
        filesDone: AtomicInteger,
    ): List<Pair<String, () -> InputStream>> {
        return relativePaths.map { rel ->
            rel to {
                val raw = kotlinx.coroutines.runBlocking { source.openRead(sourceFolderName, rel) }
                object : FilterInputStream(raw) {
                    private var counted = false
                    override fun close() {
                        if (!counted) {
                            counted = true
                            filesDone.incrementAndGet()
                        }
                        super.close()
                    }
                }
            }
        }
    }

    private suspend fun verifyCopiedFiles(
        dest: ScanRootEndpoint,
        folderName: String,
        expected: Map<String, EndpointFileMeta>,
    ) {
        if (expected.isEmpty()) return
        val actual = dest.listProjectFiles(folderName)
        for ((rel, meta) in expected) {
            val destMeta = actual[rel]
                ?: throw IOException("Verification failed: missing file $rel in $folderName")
            if (destMeta.sizeBytes != meta.sizeBytes) {
                throw IOException(
                    "Verification failed: size mismatch for $rel in $folderName " +
                        "(expected ${meta.sizeBytes}, got ${destMeta.sizeBytes})",
                )
            }
        }
    }

    private suspend fun checkFreeSpace(dest: ScanRootEndpoint, requiredBytes: Long) {
        val available = dest.availableSpaceBytes() ?: return
        val needed = requiredBytes + FREE_SPACE_MARGIN_BYTES
        if (available < needed) {
            throw IOException(
                "Not enough free space on destination (${available / (1024 * 1024)} MB free, " +
                    "${needed / (1024 * 1024)} MB needed)",
            )
        }
    }

    private fun isImmutableSourceFile(rel: String): Boolean {
        val norm = ScanSyncPaths.normalizeRelativePath(rel)
        return norm.startsWith("${LinkProtocol.SOURCE_DIR}/")
    }

    private fun buildProcessedHashMap(manifest: ProjectManifest): Map<String, String?> {
        val map = HashMap<String, String?>(manifest.pages.size)
        for (page in manifest.pages) {
            val file = page.processed.file ?: continue
            val norm = runCatching { ScanSyncPaths.normalizeRelativePath(file) }.getOrNull() ?: continue
            map[norm] = page.processed.pipelineHash
        }
        return map
    }

    private fun buildMaskVersionMap(manifest: ProjectManifest): Map<String, Int> {
        val map = HashMap<String, Int>(manifest.pages.size * 2)
        for (page in manifest.pages) {
            page.refine.maskFile?.let { mf ->
                runCatching { ScanSyncPaths.normalizeRelativePath(mf) }.getOrNull()?.let { norm ->
                    map[norm] = page.refine.maskVersion
                }
            }
            page.content.maskFile?.let { mf ->
                runCatching { ScanSyncPaths.normalizeRelativePath(mf) }.getOrNull()?.let { norm ->
                    map[norm] = page.content.maskVersion
                }
            }
        }
        return map
    }

    private fun buildExportCreatedAtMap(manifest: ProjectManifest): Map<String, String> {
        val map = HashMap<String, String>(manifest.exports.size)
        for (exp in manifest.exports) {
            val norm = runCatching { ScanSyncPaths.normalizeRelativePath(exp.file) }.getOrNull() ?: continue
            map[norm] = exp.createdAt
        }
        return map
    }

    companion object {
        const val FREE_SPACE_MARGIN_BYTES: Long = 4L * 1024L * 1024L

        fun mintProjectId(): String {
            val rand = UUID.randomUUID().toString().replace("-", "").take(8)
            return "proj_${System.currentTimeMillis().toString(36)}_$rand"
        }
    }
}
