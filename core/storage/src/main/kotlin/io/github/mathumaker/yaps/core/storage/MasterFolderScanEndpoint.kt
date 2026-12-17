package io.github.mathumaker.yaps.core.storage

import android.net.Uri
import io.github.mathumaker.yaps.core.link.EndpointFileMeta
import io.github.mathumaker.yaps.core.link.LinkProtocol
import io.github.mathumaker.yaps.core.link.ScanRootEndpoint
import io.github.mathumaker.yaps.core.link.ScanSyncPaths
import io.github.mathumaker.yaps.core.link.Sha256
import io.github.mathumaker.yaps.core.link.SyncProjectInfo
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.UUID

/**
 * [ScanRootEndpoint] backed by [MasterFolderBridge], supporting both SAF (`content://`) trees
 * (e.g. USB OTG pendrives, SD cards) and local `file://` roots using fast single-pass batch
 * directory listings and atomic staging.
 */
class MasterFolderScanEndpoint(
    val masterUri: String,
    private val bridge: MasterFolderBridge,
    private val repository: ProjectRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ScanRootEndpoint {

    override suspend fun listProjects(): List<SyncProjectInfo> = withContext(ioDispatcher) {
        if (!bridge.isAccessible(masterUri)) return@withContext emptyList()
        val isSaf = bridge.isSafUri(masterUri)
        val treeUri = if (isSaf) Uri.parse(masterUri) else null
        val entries = bridge.listProjectFolderEntries(masterUri)
        val out = ArrayList<SyncProjectInfo>(entries.size)

        for (entry in entries) {
            if (entry.folderName.startsWith(".")) continue
            var manifestSize = entry.manifestSizeBytes ?: 0L
            val manifest: ProjectManifest? = if (isSaf && treeUri != null && entry.safDocId != null) {
                val (mChild, copyInProgress) = bridge.queryManifestAndCopyMarker(treeUri, entry.safDocId)
                if (copyInProgress) continue
                if (mChild == null) continue
                manifestSize = mChild.sizeBytes
                bridge.readSafFileByDocId(treeUri, mChild.documentId)
                    ?.toString(Charsets.UTF_8)
                    ?.let { raw ->
                        runCatching {
                            ScanSyncPaths.manifestJson.decodeFromString(ProjectManifest.serializer(), raw)
                        }.getOrNull()
                    }
            } else {
                if (bridge.exists(masterUri, entry.folderName, MasterFolderBridge.COPY_IN_PROGRESS_MARKER)) {
                    continue
                }
                readManifestSync(entry.folderName)
            }
            if (manifest == null) continue

            val pageBytes = manifest.pages.sumOf {
                it.sourceSizeBytes.coerceAtLeast(0L) + it.processed.sizeBytes.coerceAtLeast(0L)
            }
            val exportBytes = manifest.exports.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            out.add(
                SyncProjectInfo(
                    projectId = manifest.projectId,
                    folderName = entry.folderName,
                    name = manifest.name,
                    updatedAt = manifest.updatedAt,
                    pageCount = manifest.activePages().size,
                    totalBytes = manifestSize + pageBytes + exportBytes,
                ),
            )
        }
        out.sortedBy { it.folderName }
    }

    override suspend fun readManifest(folderName: String): ProjectManifest? = withContext(ioDispatcher) {
        readManifestSync(folderName)
    }

    private fun readManifestSync(folderName: String): ProjectManifest? {
        val raw = bridge.readText(
            masterUri = masterUri,
            folderName = folderName,
            relativePath = MasterFolderBridge.MANIFEST_FILE,
            allowTmpRecovery = true,
        ) ?: return null
        val primary = runCatching {
            ScanSyncPaths.manifestJson.decodeFromString(ProjectManifest.serializer(), raw)
        }.getOrNull()
        if (primary != null) return primary

        val backupRaw = bridge.readText(
            masterUri = masterUri,
            folderName = folderName,
            relativePath = "${MasterFolderBridge.MANIFEST_FILE}.tmp",
            allowTmpRecovery = false,
        ) ?: return null
        return runCatching {
            ScanSyncPaths.manifestJson.decodeFromString(ProjectManifest.serializer(), backupRaw)
        }.getOrNull()
    }

    override suspend fun listProjectFiles(folderName: String): Map<String, EndpointFileMeta> =
        withContext(ioDispatcher) {
            val entries = bridge.listFiles(
                masterUri = masterUri,
                folderName = folderName,
                relativeDir = "",
                recursive = true,
            )
            val out = LinkedHashMap<String, EndpointFileMeta>(entries.size)
            for (entry in entries) {
                if (entry.isDirectory) continue
                val norm = runCatching { ScanSyncPaths.normalizeRelativePath(entry.relativePath) }.getOrNull()
                    ?: continue
                if (!ScanSyncPaths.isSyncableRelativePath(norm)) continue
                out[norm] = EndpointFileMeta(
                    relativePath = norm,
                    sizeBytes = entry.sizeBytes,
                    lastModifiedMs = entry.lastModifiedMs,
                )
            }
            out
        }

    override suspend fun openRead(folderName: String, relativePath: String): InputStream =
        withContext(ioDispatcher) {
            bridge.openInputStream(masterUri, folderName, relativePath)
                ?: throw FileNotFoundException("$folderName/$relativePath")
        }

    override suspend fun sha256Batch(
        folderName: String,
        relativePaths: List<String>,
    ): Map<String, String> = withContext(ioDispatcher) {
        if (relativePaths.isEmpty()) return@withContext emptyMap()
        val out = HashMap<String, String>(relativePaths.size)
        bridge.openEach(masterUri, folderName, relativePaths) { rel, input ->
            input?.use { stream ->
                out[rel] = Sha256.hex(stream)
            }
        }
        out
    }

    override suspend fun createStagingFolder(desiredFolderName: String): String =
        withContext(ioDispatcher) {
            bridge.createStagingProjectFolder(masterUri)
        }

    override suspend fun writeFilesToFolder(
        folderName: String,
        files: List<Pair<String, () -> InputStream>>,
        onBytes: (Long) -> Unit,
    ) = withContext(ioDispatcher) {
        val isFreshStage = folderName.startsWith(MasterFolderBridge.XFER_STAGING_PREFIX)
        bridge.writeFilesBatch(
            masterUri = masterUri,
            folderName = folderName,
            files = files,
            assumeNewFiles = isFreshStage,
            onBytes = onBytes,
        )
    }

    override suspend fun stageAndApplyUpdateFiles(
        destFolderName: String,
        files: List<Pair<String, () -> InputStream>>,
        onBytes: (Long) -> Unit,
    ) = withContext(ioDispatcher) {
        if (files.isEmpty()) return@withContext
        val token = UUID.randomUUID().toString().replace("-", "").take(10)
        val stagePrefix = "${LinkProtocol.INCOMING_DIR}/$token/${LinkProtocol.STAGING_FILES_DIR}"
        try {
            val stagedWrites = files.map { (rel, open) ->
                val norm = ScanSyncPaths.normalizeRelativePath(rel)
                "$stagePrefix/$norm" to open
            }
            bridge.writeFilesBatch(
                masterUri = masterUri,
                folderName = destFolderName,
                files = stagedWrites,
                assumeNewFiles = true,
                onBytes = onBytes,
            )
            val moves = files.map { (rel, _) ->
                val norm = ScanSyncPaths.normalizeRelativePath(rel)
                "$stagePrefix/$norm" to norm
            }
            bridge.moveFiles(
                masterUri = masterUri,
                fromFolder = destFolderName,
                moves = moves,
                toFolder = destFolderName,
            )
        } finally {
            runCatching {
                bridge.deleteDirectory(
                    masterUri = masterUri,
                    folderName = destFolderName,
                    relativeDir = "${LinkProtocol.INCOMING_DIR}/$token",
                )
            }
        }
    }

    override suspend fun writeManifestAtomic(folderName: String, manifest: ProjectManifest) =
        withContext(ioDispatcher) {
            val bytes = ScanSyncPaths.manifestJson
                .encodeToString(ProjectManifest.serializer(), manifest)
                .toByteArray(Charsets.UTF_8)
            bridge.writeBytesAtomic(
                masterUri = masterUri,
                folderName = folderName,
                relativePath = MasterFolderBridge.MANIFEST_FILE,
                mimeType = "application/json",
                bytes = bytes,
            )
            Unit
        }

    override suspend fun promoteStagedFolder(
        stagedFolderName: String,
        desiredFinalFolderName: String,
    ): String = withContext(ioDispatcher) {
        bridge.promoteStagedProjectFolder(masterUri, stagedFolderName, desiredFinalFolderName)
    }

    override suspend fun deleteFiles(folderName: String, relativePaths: List<String>) =
        withContext(ioDispatcher) {
            bridge.deleteFilesBatch(masterUri, folderName, relativePaths)
        }

    override suspend fun deleteProjectFolder(folderName: String): Boolean =
        withContext(ioDispatcher) {
            val manifest = runCatching { readManifestSync(folderName) }.getOrNull()
            val deleted = bridge.deleteProjectFolder(masterUri, folderName)
            if (deleted && manifest != null) {
                bridge.evictWorkCache(masterUri, manifest.projectId)
                bridge.clearLocalExportCache(masterUri, manifest.projectId)
            }
            deleted
        }

    override suspend fun availableSpaceBytes(): Long? = withContext(ioDispatcher) {
        bridge.getAvailableSpaceBytes(masterUri)
    }
}
