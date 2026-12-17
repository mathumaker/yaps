/*
 * Copyright 2026 YAPS Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.github.mathumaker.yaps.core.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.github.mathumaker.yaps.core.model.CameraIntrinsics
import io.github.mathumaker.yaps.core.model.CaptureOrigin
import io.github.mathumaker.yaps.core.model.ExportCheckpoint
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportRecord
import io.github.mathumaker.yaps.core.model.HostLease
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.PdfFileInfo
import io.github.mathumaker.yaps.core.model.ProcessedRecord
import io.github.mathumaker.yaps.core.model.ProjectManifest
import io.github.mathumaker.yaps.core.model.ProjectSummary
import io.github.mathumaker.yaps.core.model.StorageBreakdown
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class SourceCaptureInput(
    val tempFile: File,
    val extension: String,
    val origin: CaptureOrigin,
    val width: Int,
    val height: Int,
    val intrinsics: CameraIntrinsics? = null,
)

class ProjectRepository(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val masterFolderBridge: MasterFolderBridge,
) {
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    private val observeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val projectMutexes = ConcurrentHashMap<String, Mutex>()
    private val manifestFlows = ConcurrentHashMap<String, MutableStateFlow<ProjectManifest?>>()
    private val projectIdToFolderName = ConcurrentHashMap<String, String>()

    private val _projectsInvalidated = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val projectsInvalidated: SharedFlow<Unit> = _projectsInvalidated.asSharedFlow()

    private val homeIndexLock = Any()
    private var loadedHomeIndexUri: String? = null
    private var loadedHomeIndex: MutableMap<String, CachedSummaryEntry> = mutableMapOf()
    private val homeIndexMutationEpoch = AtomicLong(0L)
    private val mutatedFoldersSinceEpoch = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var cachedMasterUri: String? = null

    @Volatile
    private var cachedPrimaryMasterUri: String? = null

    private val _activeSourceOverrideUri = MutableStateFlow<String?>(null)
    val activeSourceOverrideUri: StateFlow<String?> = _activeSourceOverrideUri.asStateFlow()

    @OptIn(ExperimentalSerializationApi::class)
    internal val json: Json = Json {
        prettyPrint = false
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    // ---- Master Folder Selection & Accessibility ----

    suspend fun isMasterFolderAccessible(): Boolean = withContext(ioDispatcher) {
        val uri = currentMasterUriOrNull() ?: return@withContext false
        masterFolderBridge.isAccessible(uri)
    }

    suspend fun selectMasterFolder(uri: Uri): Boolean = withContext(ioDispatcher) {
        val uriString = uri.toString()
        if (masterFolderBridge.isSafUri(uriString)) {
            masterFolderBridge.takePersistablePermission(uri)
        }
        val accessible = masterFolderBridge.isAccessible(uriString)
        if (accessible) {
            val displayPath = masterFolderBridge.formatDisplayPath(uri)
            settingsRepository.setMasterFolder(uriString, displayPath)
            _activeSourceOverrideUri.value = null
            cachedPrimaryMasterUri = uriString
            resetCachedMappings(uriString)
            notifyProjectsInvalidated()
        }
        accessible
    }

    suspend fun selectDefaultLocalMasterFolder(): String = withContext(ioDispatcher) {
        val uriString = masterFolderBridge.getDefaultLocalMasterFolderUri()
        val displayPath = masterFolderBridge.formatDisplayPath(Uri.parse(uriString))
        settingsRepository.setMasterFolder(uriString, displayPath)
        _activeSourceOverrideUri.value = null
        cachedPrimaryMasterUri = uriString
        resetCachedMappings(uriString)
        notifyProjectsInvalidated()
        uriString
    }

    suspend fun setActiveStorageRootOverride(uri: String?) = withContext(ioDispatcher) {
        val normalized = uri?.takeIf { it.isNotBlank() }
        if (_activeSourceOverrideUri.value == normalized) return@withContext
        _activeSourceOverrideUri.value = normalized
        val resolved = normalized ?: primaryMasterUriOrNull()
        resetCachedMappings(resolved)
        notifyProjectsInvalidated()
    }

    suspend fun getPrimaryMasterUri(): String? = withContext(ioDispatcher) {
        primaryMasterUriOrNull()
    }

    suspend fun getAvailableMasterSpaceBytes(): Long? = withContext(ioDispatcher) {
        val uri = currentMasterUriOrNull() ?: return@withContext null
        masterFolderBridge.getAvailableSpaceBytes(uri)
    }

    // ---- Project Discovery & Reconciliation ----

    suspend fun listProjects(): List<ProjectSummary> = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext emptyList()
        if (!masterFolderBridge.isAccessible(masterUri)) return@withContext emptyList()

        val isSaf = masterFolderBridge.isSafUri(masterUri)
        val treeUri = if (isSaf) Uri.parse(masterUri) else null
        val folderEntries = masterFolderBridge.listProjectFolderEntries(masterUri)

        val previousIndex: Map<String, CachedSummaryEntry>
        val scanStartEpoch: Long
        synchronized(homeIndexLock) {
            ensureHomeIndexLoadedLocked(masterUri)
            previousIndex = HashMap(loadedHomeIndex)
            scanStartEpoch = homeIndexMutationEpoch.get()
            mutatedFoldersSinceEpoch.clear()
        }

        val semaphore = Semaphore(4)
        val scanResults = coroutineScope {
            folderEntries.map { entry ->
                async {
                    semaphore.withPermit {
                        runCatching {
                            processFolderEntryForSummary(
                                masterUri = masterUri,
                                isSaf = isSaf,
                                treeUri = treeUri,
                                entry = entry,
                                cached = previousIndex[entry.folderName],
                            )
                        }.getOrNull()
                    }
                }
            }.awaitAll()
        }.filterNotNull()

        val discoveredIds = HashSet<String>(scanResults.size)
        val newIndexEntries = HashMap<String, CachedSummaryEntry>(scanResults.size)
        val summaries = ArrayList<ProjectSummary>(scanResults.size)

        for (res in scanResults) {
            discoveredIds.add(res.summary.projectId)
            projectIdToFolderName[res.summary.projectId] = res.summary.folderName
            if (res.manifest != null) {
                manifestFlows[res.summary.projectId]?.value = res.manifest
            }
            summaries.add(res.summary)
            if (res.cacheEntry != null) {
                newIndexEntries[res.summary.folderName] = res.cacheEntry
            }
        }

        // Prune stale projectId mappings for folders deleted externally
        val staleKeys = projectIdToFolderName.keys.filter { it !in discoveredIds }
        for (staleKey in staleKeys) {
            projectIdToFolderName.remove(staleKey)
            manifestFlows[staleKey]?.value = null
        }

        persistHomeIndexAfterScan(masterUri, newIndexEntries, scanStartEpoch)

        summaries.sortedWith(
            compareByDescending<ProjectSummary> { parseTimestampEpoch(it.updatedAt) }
                .thenBy { it.name.lowercase() },
        )
    }

    /**
     * Fast in-memory manifest lookup for per-page pipeline workers, falling back to full disk
     * [loadManifest] only if the project has not yet been loaded into memory. Avoids repeated
     * SAF directory scans and mutex contention during multi-page background batches.
     */
    suspend fun getCachedManifestOrLoad(projectId: String): ProjectManifest? {
        manifestFlows[projectId]?.value?.let { return it }
        return loadManifest(projectId)
    }

    suspend fun loadManifest(projectId: String): ProjectManifest? = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext null
        if (!masterFolderBridge.isAccessible(masterUri)) return@withContext null

        var reconciledChanged = false
        val result = mutexFor(projectId).withLock {
            val folderName = resolveFolderName(masterUri, projectId) ?: return@withLock null
            val manifest = readManifestFromDisk(masterUri, folderName) ?: return@withLock null
            val reconciled = reconcileExternalSourceAdditions(masterUri, folderName, manifest)
            reconciledChanged = (reconciled !== manifest)
            projectIdToFolderName[projectId] = folderName
            flowFor(projectId).value = reconciled
            reconciled
        }
        if (reconciledChanged) {
            notifyProjectsInvalidated()
        }
        result
    }

    fun observeManifest(projectId: String): StateFlow<ProjectManifest?> {
        val flow = flowFor(projectId)
        if (flow.value == null) {
            observeScope.launch(ioDispatcher) {
                val masterUri = currentMasterUriOrNull() ?: return@launch
                if (!masterFolderBridge.isAccessible(masterUri)) return@launch
                mutexFor(projectId).withLock {
                    if (flow.value != null) return@withLock
                    val folderName = resolveFolderName(masterUri, projectId) ?: return@withLock
                    val manifest = readManifestFromDisk(masterUri, folderName) ?: return@withLock
                    projectIdToFolderName[projectId] = folderName
                    flow.value = manifest
                }
            }
        }
        return flow.asStateFlow()
    }

    // ---- Project CRUD ----

    suspend fun createProject(name: String): ProjectManifest = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        val displayName = name.trim().ifBlank { defaultProjectName() }
        val desiredFolder = buildDesiredFolderName(displayName)
        val folderName = masterFolderBridge.createProjectFolder(masterUri, desiredFolder)
        val now = nowIso()
        val manifest = ProjectManifest(
            schemaVersion = 1,
            projectId = generateProjectId(),
            name = displayName,
            createdAt = now,
            updatedAt = now,
        )
        mutexFor(manifest.projectId).withLock {
            writeManifestToDisk(masterUri, folderName, manifest)
            projectIdToFolderName[manifest.projectId] = folderName
            flowFor(manifest.projectId).value = manifest
        }
        notifyProjectsInvalidated()
        manifest
    }

    suspend fun renameProject(projectId: String, newName: String): ProjectManifest =
        withContext(ioDispatcher) {
            val masterUri = requireAccessibleMasterUri()
            val trimmed = newName.trim()
            require(trimmed.isNotBlank()) { "Project name must not be blank" }

            mutexFor(projectId).withLock {
                val oldFolderName = requireFolderName(masterUri, projectId)
                val current = requireManifest(masterUri, oldFolderName, projectId)

                val datePrefix = DATE_PREFIX_REGEX.find(oldFolderName)?.value
                val desiredFolder = if (datePrefix != null && !DATE_PREFIX_REGEX.containsMatchIn(trimmed)) {
                    "$datePrefix${MasterFolderBridge.sanitizeFolderName(trimmed)}"
                } else {
                    MasterFolderBridge.sanitizeFolderName(trimmed)
                }

                val newFolderName = masterFolderBridge.renameProjectFolder(
                    masterUri = masterUri,
                    oldFolderName = oldFolderName,
                    newDesiredName = desiredFolder,
                )
                projectIdToFolderName[projectId] = newFolderName

                val updated = current.copy(
                    name = trimmed,
                    updatedAt = nowIso(),
                )
                writeManifestToDisk(masterUri, newFolderName, updated)
                invalidateHomeIndexFolder(masterUri, oldFolderName)
                flowFor(projectId).value = updated
                notifyProjectsInvalidated()
                updated
            }
        }

    suspend fun duplicateProject(projectId: String): ProjectManifest = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        mutexFor(projectId).withLock {
            val sourceFolderName = requireFolderName(masterUri, projectId)
            val sourceManifest = requireManifest(masterUri, sourceFolderName, projectId)
            val copyName = "${sourceManifest.name} (Copy)"
            val desiredFolder = buildDesiredFolderName(copyName)
            val targetFolderName = masterFolderBridge.duplicateProjectFolder(
                masterUri = masterUri,
                sourceFolderName = sourceFolderName,
                newDesiredName = desiredFolder,
            )

            val now = nowIso()
            val newProjectId = generateProjectId()
            val duplicated = sourceManifest.copy(
                projectId = newProjectId,
                name = copyName,
                createdAt = now,
                updatedAt = now,
            )

            writeManifestToDisk(masterUri, targetFolderName, duplicated)
            projectIdToFolderName[newProjectId] = targetFolderName
            flowFor(newProjectId).value = duplicated
            notifyProjectsInvalidated()
            duplicated
        }
    }

    suspend fun deleteProject(projectId: String) = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext
        mutexFor(projectId).withLock {
            val folderName = resolveFolderName(masterUri, projectId)
            if (folderName != null) {
                masterFolderBridge.deleteProjectFolder(masterUri, folderName)
                invalidateHomeIndexFolder(masterUri, folderName)
            }
            masterFolderBridge.evictWorkCache(masterUri, projectId)
            masterFolderBridge.clearLocalExportCache(masterUri, projectId)
            projectIdToFolderName.remove(projectId)
            manifestFlows[projectId]?.value = null
            notifyProjectsInvalidated()
        }
    }

    // ---- Source Capture & Import ----

    suspend fun addSourceFile(
        projectId: String,
        tempFile: File,
        extension: String,
        origin: CaptureOrigin,
        width: Int,
        height: Int,
        intrinsics: CameraIntrinsics? = null,
        insertAtIndex: Int? = null,
    ): PageEntry {
        return addSourceFiles(
            projectId = projectId,
            items = listOf(
                SourceCaptureInput(
                    tempFile = tempFile,
                    extension = extension,
                    origin = origin,
                    width = width,
                    height = height,
                    intrinsics = intrinsics,
                ),
            ),
            insertAtIndex = insertAtIndex,
        ).first()
    }

    suspend fun addSourceFiles(
        projectId: String,
        items: List<SourceCaptureInput>,
        insertAtIndex: Int? = null,
    ): List<PageEntry> = withContext(ioDispatcher) {
        if (items.isEmpty()) return@withContext emptyList()
        val masterUri = requireAccessibleMasterUri()

        data class PreparedCapture(
            val tempFile: File,
            val ext: String,
            val mimeType: String,
            val origin: CaptureOrigin,
            val width: Int,
            val height: Int,
            val rotationDegrees: Int,
            val intrinsics: CameraIntrinsics?,
        )

        val prepared = items.map { item ->
            val ext = normalizeImageExtension(item.extension)
            val metadata = ImageMetadataReader.read(item.tempFile)
            val resolvedWidth = if (item.width > 0) item.width else metadata.width
            val resolvedHeight = if (item.height > 0) item.height else metadata.height
            val mimeType = MasterFolderBridge.guessMimeTypeFromName("image.$ext")
            PreparedCapture(
                tempFile = item.tempFile,
                ext = ext,
                mimeType = mimeType,
                origin = item.origin,
                width = resolvedWidth,
                height = resolvedHeight,
                rotationDegrees = metadata.rotationDegrees,
                intrinsics = item.intrinsics,
            )
        }

        mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)
            var nextSeq = nextPageSequenceNumber(current)
            var nextOrder = (current.activePages().maxOfOrNull { it.order } ?: -1) + 1
            val createdEntries = ArrayList<PageEntry>(prepared.size)

            for (item in prepared) {
                val suffix = randomHex(6)
                val seqStr = (nextSeq++).toString().padStart(4, '0')
                val pageId = "pg_${seqStr}_$suffix"
                val fileName = "img_${seqStr}_$suffix.${item.ext}"
                val relativePath = "${MasterFolderBridge.SOURCE_DIR}/$fileName"

                val writtenBytes = masterFolderBridge.writeFile(
                    masterUri = masterUri,
                    projectId = projectId,
                    folderName = folderName,
                    relativePath = relativePath,
                    mimeType = item.mimeType,
                    sourceFile = item.tempFile,
                    assumeNewFile = true,
                )

                createdEntries.add(
                    PageEntry(
                        pageId = pageId,
                        order = nextOrder++,
                        isDeleted = false,
                        sourceFile = relativePath,
                        sourceWidth = item.width,
                        sourceHeight = item.height,
                        sourceSizeBytes = writtenBytes,
                        capturedOrigin = item.origin,
                        rotationDegrees = item.rotationDegrees,
                        cameraIntrinsics = item.intrinsics,
                    ),
                )
            }

            val (mergedPages, finalizedCreated) = mergeCreatedPages(current, createdEntries, insertAtIndex)
            val updated = current.copy(
                updatedAt = nowIso(),
                pages = mergedPages,
            )
            writeManifestToDisk(masterUri, folderName, updated)
            flowFor(projectId).value = updated
            notifyProjectsInvalidated()
            finalizedCreated
        }
    }

    private fun mergeCreatedPages(
        current: ProjectManifest,
        createdEntries: List<PageEntry>,
        insertAtIndex: Int?,
    ): Pair<List<PageEntry>, List<PageEntry>> {
        if (insertAtIndex == null || insertAtIndex < 0) {
            return (current.pages + createdEntries) to createdEntries
        }
        val existingActive = current.activePages()
        val existingDeleted = current.deletedPages()
        val clampedIdx = insertAtIndex.coerceIn(0, existingActive.size)
        val mergedActive = ArrayList<PageEntry>(existingActive.size + createdEntries.size).apply {
            addAll(existingActive.subList(0, clampedIdx))
            addAll(createdEntries)
            addAll(existingActive.subList(clampedIdx, existingActive.size))
        }
        val reindexedActive = mergedActive.mapIndexed { idx, entry -> entry.copy(order = idx) }
        val updatedCreated = reindexedActive.subList(clampedIdx, clampedIdx + createdEntries.size)
        return (reindexedActive + existingDeleted) to updatedCreated
    }

    /**
     * Replaces an existing active page during Re-scan by writing the newly captured/imported
     * source image, soft-deleting the superseded page entry (preserving non-destructive storage
     * and preventing external-source reconciliation from re-importing it as a duplicate), and
     * inserting the replacement page at the EXACT same `order` position while preserving the
     * replaced page's filter settings.
     */
    suspend fun replacePageWithSourceFile(
        projectId: String,
        replacePageId: String,
        tempFile: File,
        extension: String,
        origin: CaptureOrigin,
        width: Int,
        height: Int,
        intrinsics: CameraIntrinsics? = null,
    ): PageEntry = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        val ext = normalizeImageExtension(extension)
        val metadata = ImageMetadataReader.read(tempFile)
        val resolvedWidth = if (width > 0) width else metadata.width
        val resolvedHeight = if (height > 0) height else metadata.height
        val mimeType = MasterFolderBridge.guessMimeTypeFromName("image.$ext")

        mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)
            val seq = nextPageSequenceNumber(current)
            val suffix = randomHex(6)
            val pageId = "pg_${seq.toString().padStart(4, '0')}_$suffix"
            val fileName = "img_${seq.toString().padStart(4, '0')}_$suffix.$ext"
            val relativePath = "${MasterFolderBridge.SOURCE_DIR}/$fileName"

            val writtenBytes = masterFolderBridge.writeFile(
                masterUri = masterUri,
                projectId = projectId,
                folderName = folderName,
                relativePath = relativePath,
                mimeType = mimeType,
                sourceFile = tempFile,
                assumeNewFile = true,
            )

            val activeSorted = current.activePages()
            val deletedSorted = current.deletedPages()
            val targetIdx = activeSorted.indexOfFirst { it.pageId == replacePageId }
            val replacedPage = if (targetIdx >= 0) activeSorted[targetIdx] else null

            val replacement = PageEntry(
                pageId = pageId,
                order = if (targetIdx >= 0) targetIdx else activeSorted.size,
                isDeleted = false,
                sourceFile = relativePath,
                sourceWidth = resolvedWidth,
                sourceHeight = resolvedHeight,
                sourceSizeBytes = writtenBytes,
                capturedOrigin = origin,
                rotationDegrees = metadata.rotationDegrees,
                cameraIntrinsics = intrinsics,
                filter = replacedPage?.filter ?: io.github.mathumaker.yaps.core.model.FilterConfig(),
            )

            val nextActive = buildList(activeSorted.size + 1) {
                if (targetIdx >= 0) {
                    for ((idx, existing) in activeSorted.withIndex()) {
                        if (idx == targetIdx) {
                            add(replacement)
                        } else {
                            add(existing)
                        }
                    }
                } else {
                    addAll(activeSorted)
                    add(replacement)
                }
            }.mapIndexed { idx, p -> p.copy(order = idx, isDeleted = false) }

            val nextDeleted = buildList(deletedSorted.size + 1) {
                addAll(deletedSorted)
                if (replacedPage != null) {
                    add(replacedPage.copy(isDeleted = true))
                }
            }.mapIndexed { idx, p -> p.copy(order = nextActive.size + idx, isDeleted = true) }

            val finalReplacement = nextActive.first { it.pageId == replacement.pageId }
            val updated = current.copy(
                updatedAt = nowIso(),
                pages = nextActive + nextDeleted,
            )
            writeManifestToDisk(masterUri, folderName, updated)
            flowFor(projectId).value = updated
            notifyProjectsInvalidated()
            finalReplacement
        }
    }

    suspend fun replacePageWithImportedUri(
        projectId: String,
        replacePageId: String,
        uri: Uri,
    ): PageEntry? = withContext(ioDispatcher) {
        val importScratchDir = File(context.cacheDir, "rescan_import_${randomHex(8)}").apply { mkdirs() }
        try {
            val tempFile = File(importScratchDir, "rescan_import.bin")
            val copied = copyUriToFile(uri, tempFile)
            if (!copied || tempFile.length() <= 0L) {
                return@withContext null
            }
            val ext = resolveExtensionForUri(uri, tempFile)
            val metadata = ImageMetadataReader.read(tempFile)
            replacePageWithSourceFile(
                projectId = projectId,
                replacePageId = replacePageId,
                tempFile = tempFile,
                extension = ext,
                origin = CaptureOrigin.IMPORT,
                width = metadata.width,
                height = metadata.height,
                intrinsics = null,
            )
        } finally {
            importScratchDir.deleteRecursively()
        }
    }

    /**
     * Physically copies full-resolution image bytes from each Android URI into `<Project>/source/`,
     * extracting original pixel dimensions & EXIF rotation metadata without keeping full bitmaps
     * in memory. Deleting the original from the device Gallery will never break the project.
     */
    suspend fun importImageUris(
        projectId: String,
        uris: List<Uri>,
        insertAtIndex: Int? = null,
    ): List<PageEntry> = withContext(ioDispatcher) {
        if (uris.isEmpty()) return@withContext emptyList()
        val masterUri = requireAccessibleMasterUri()

        // First stage each URI to a short-lived temp file outside the manifest lock to minimize
        // lock contention while reading external content providers.
        val stagedFiles = mutableListOf<StagedImport>()
        val importScratchDir = File(context.cacheDir, "import_staging_${randomHex(8)}").apply { mkdirs() }

        try {
            for ((index, uri) in uris.withIndex()) {
                val tempFile = File(importScratchDir, "import_$index.bin")
                val copied = copyUriToFile(uri, tempFile)
                if (!copied || tempFile.length() <= 0L) {
                    tempFile.delete()
                    continue
                }
                val ext = resolveExtensionForUri(uri, tempFile)
                val metadata = ImageMetadataReader.read(tempFile)
                stagedFiles.add(
                    StagedImport(
                        tempFile = tempFile,
                        extension = ext,
                        metadata = metadata,
                    ),
                )
            }

            if (stagedFiles.isEmpty()) return@withContext emptyList()

            mutexFor(projectId).withLock {
                val folderName = requireFolderName(masterUri, projectId)
                val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)

                var nextSeq = nextPageSequenceNumber(current)
                var nextOrder = (current.activePages().maxOfOrNull { it.order } ?: -1) + 1
                val createdEntries = mutableListOf<PageEntry>()

                for (staged in stagedFiles) {
                    val suffix = randomHex(6)
                    val seqStr = nextSeq.toString().padStart(4, '0')
                    val pageId = "pg_${seqStr}_$suffix"
                    val fileName = "img_${seqStr}_$suffix.${staged.extension}"
                    val relativePath = "${MasterFolderBridge.SOURCE_DIR}/$fileName"
                    val mimeType = MasterFolderBridge.guessMimeTypeFromName(fileName)

                    val writtenBytes = masterFolderBridge.writeFile(
                        masterUri = masterUri,
                        projectId = projectId,
                        folderName = folderName,
                        relativePath = relativePath,
                        mimeType = mimeType,
                        sourceFile = staged.tempFile,
                        assumeNewFile = true,
                    )

                    createdEntries.add(
                        PageEntry(
                            pageId = pageId,
                            order = nextOrder,
                            isDeleted = false,
                            sourceFile = relativePath,
                            sourceWidth = staged.metadata.width,
                            sourceHeight = staged.metadata.height,
                            sourceSizeBytes = writtenBytes,
                            capturedOrigin = CaptureOrigin.IMPORT,
                            rotationDegrees = staged.metadata.rotationDegrees,
                            cameraIntrinsics = null,
                        ),
                    )
                    nextSeq++
                    nextOrder++
                }

                val (mergedPages, finalizedCreated) = mergeCreatedPages(current, createdEntries, insertAtIndex)
                val updated = current.copy(
                    updatedAt = nowIso(),
                    pages = mergedPages,
                )
                writeManifestToDisk(masterUri, folderName, updated)
                flowFor(projectId).value = updated
                notifyProjectsInvalidated()
                finalizedCreated
            }
        } finally {
            importScratchDir.deleteRecursively()
        }
    }

    // ---- Manifest & Page Mutations ----

    suspend fun updatePage(
        projectId: String,
        pageId: String,
        transform: (PageEntry) -> PageEntry,
    ): ProjectManifest = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)
            var found = false
            val newPages = current.pages.map { page ->
                if (page.pageId == pageId) {
                    found = true
                    transform(page)
                } else {
                    page
                }
            }
            if (!found) {
                throw NoSuchElementException("Page $pageId not found in project $projectId")
            }
            val updated = current.copy(
                updatedAt = nowIso(),
                pages = newPages,
            )
            writeManifestToDisk(masterUri, folderName, updated)
            flowFor(projectId).value = updated
            notifyProjectsInvalidated()
            updated
        }
    }

    suspend fun updateManifest(
        projectId: String,
        transform: (ProjectManifest) -> ProjectManifest,
    ): ProjectManifest = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)
            val transformed = transform(current).copy(
                projectId = current.projectId,
                updatedAt = nowIso(),
            )
            writeManifestToDisk(masterUri, folderName, transformed)
            flowFor(projectId).value = transformed
            notifyProjectsInvalidated()
            transformed
        }
    }

    suspend fun reorderActivePages(
        projectId: String,
        orderedActivePageIds: List<String>,
    ): ProjectManifest = updateManifest(projectId) { current ->
        val activeById = current.pages.filter { !it.isDeleted }.associateBy { it.pageId }
        val deletedPages = current.pages.filter { it.isDeleted }.sortedBy { it.order }

        val orderedActive = mutableListOf<PageEntry>()
        val seen = mutableSetOf<String>()
        for (id in orderedActivePageIds) {
            val page = activeById[id] ?: continue
            if (seen.add(id)) {
                orderedActive.add(page.copy(order = orderedActive.size))
            }
        }
        // Append any active page omitted by caller so no page is ever dropped
        for (page in current.activePages()) {
            if (seen.add(page.pageId)) {
                orderedActive.add(page.copy(order = orderedActive.size))
            }
        }

        val reindexedDeleted = deletedPages.mapIndexed { idx, page ->
            page.copy(order = orderedActive.size + idx)
        }
        current.copy(pages = orderedActive + reindexedDeleted)
    }

    suspend fun softDeletePages(
        projectId: String,
        pageIds: Set<String>,
    ): ProjectManifest = updateManifest(projectId) { current ->
        if (pageIds.isEmpty()) return@updateManifest current
        val updatedFlags = current.pages.map { page ->
            if (page.pageId in pageIds) page.copy(isDeleted = true) else page
        }
        reindexPages(current, updatedFlags)
    }

    suspend fun restorePages(
        projectId: String,
        pageIds: Set<String>,
    ): ProjectManifest = updateManifest(projectId) { current ->
        if (pageIds.isEmpty()) return@updateManifest current
        val updatedFlags = current.pages.map { page ->
            if (page.pageId in pageIds) page.copy(isDeleted = false) else page
        }
        reindexPages(current, updatedFlags)
    }

    // ---- Fast Local Work-Cache Bridge & File I/O ----

    suspend fun resolveReadableFile(
        projectId: String,
        relativePath: String,
    ): File? = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext null
        val folderName = resolveFolderName(masterUri, projectId) ?: return@withContext null
        masterFolderBridge.resolveReadableFile(masterUri, projectId, folderName, relativePath)
    }

    /** Cheap existence check (no SAF work-cache copy, unlike [resolveReadableFile]). */
    suspend fun projectFileExists(
        projectId: String,
        relativePath: String,
    ): Boolean = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext false
        val folderName = resolveFolderName(masterUri, projectId) ?: return@withContext false
        masterFolderBridge.exists(masterUri, folderName, relativePath)
    }

    suspend fun writeProjectFile(
        projectId: String,
        relativePath: String,
        mimeType: String,
        sourceFile: File,
    ): Long = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        val folderName = requireFolderName(masterUri, projectId)
        masterFolderBridge.writeFile(
            masterUri = masterUri,
            projectId = projectId,
            folderName = folderName,
            relativePath = relativePath,
            mimeType = mimeType,
            sourceFile = sourceFile,
        )
    }

    suspend fun deleteProjectFile(
        projectId: String,
        relativePath: String,
    ): Long = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext 0L
        val folderName = resolveFolderName(masterUri, projectId) ?: return@withContext 0L
        masterFolderBridge.deleteFile(
            masterUri = masterUri,
            projectId = projectId,
            folderName = folderName,
            relativePath = relativePath,
        )
    }

    /**
     * Sweeps legacy hashed processed renders (`processed/page_<pageId>_<hash>.jpg`) so every page
     * maintains only a single active processed file on disk with zero storage bloat.
     */
    suspend fun cleanupLegacyProcessedFilesForPage(
        projectId: String,
        pageId: String,
        keepRelativePath: String,
    ) = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext
        val folderName = resolveFolderName(masterUri, projectId) ?: return@withContext
        val keepNorm = runCatching { MasterFolderBridge.normalizeRelativePath(keepRelativePath) }
            .getOrDefault(keepRelativePath)
        val prefix = "page_${pageId}_"
        val entries = masterFolderBridge
            .listFiles(masterUri, folderName, MasterFolderBridge.PROCESSED_DIR, recursive = false)
            .filter { !it.isDirectory && it.name.startsWith(prefix) }
        for (entry in entries) {
            val norm = MasterFolderBridge.normalizeRelativePath(entry.relativePath)
            if (!norm.equals(keepNorm, ignoreCase = true)) {
                masterFolderBridge.deleteFile(masterUri, projectId, folderName, norm)
            }
        }
    }

    suspend fun exportFileExists(
        projectId: String,
        pdfFileName: String,
    ): Boolean = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext false
        val folderName = resolveFolderName(masterUri, projectId) ?: return@withContext false
        val normalizedPdf = normalizePdfFileName(pdfFileName)
        val relativePath = "${MasterFolderBridge.OUTPUT_DIR}/$normalizedPdf"
        masterFolderBridge.exists(masterUri, folderName, relativePath)
    }

    suspend fun openOutputPdfStream(
        projectId: String,
        pdfFileName: String,
    ): OutputStream = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        val folderName = requireFolderName(masterUri, projectId)
        val normalizedPdf = normalizePdfFileName(pdfFileName)
        masterFolderBridge.openOutputStream(
            masterUri = masterUri,
            folderName = folderName,
            relativePath = "${MasterFolderBridge.OUTPUT_DIR}/$normalizedPdf",
            mimeType = MIME_PDF,
        )
    }

    suspend fun commitExportedPdf(
        projectId: String,
        tempPdfFile: File,
        pdfFileName: String,
        profile: ExportProfile,
        pageCount: Int,
    ): ExportRecord = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        val normalizedPdf = normalizePdfFileName(pdfFileName)
        val relativePath = "${MasterFolderBridge.OUTPUT_DIR}/$normalizedPdf"

        mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)

            val writtenBytes = masterFolderBridge.writeFile(
                masterUri = masterUri,
                projectId = projectId,
                folderName = folderName,
                relativePath = relativePath,
                mimeType = MIME_PDF,
                sourceFile = tempPdfFile,
            )

            val now = nowIso()
            val record = ExportRecord(
                file = relativePath,
                createdAt = now,
                profile = profile,
                pageCount = pageCount,
                sizeBytes = writtenBytes,
            )

            val filteredExports = current.exports.filterNot {
                MasterFolderBridge.normalizeRelativePath(it.file).equals(relativePath, ignoreCase = true)
            }
            val updated = current.copy(
                updatedAt = now,
                exports = filteredExports + record,
            )
            writeManifestToDisk(masterUri, folderName, updated)
            flowFor(projectId).value = updated
            notifyProjectsInvalidated()
            record
        }
    }

    suspend fun getExportPdfUri(
        projectId: String,
        pdfFileName: String,
    ): Uri? = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext null
        val folderName = resolveFolderName(masterUri, projectId) ?: return@withContext null
        val normalizedPdf = normalizePdfFileName(pdfFileName)
        val relativePath = "${MasterFolderBridge.OUTPUT_DIR}/$normalizedPdf"
        masterFolderBridge.getShareableFileUri(masterUri, folderName, relativePath)
    }

    suspend fun suggestUniquePdfFileName(
        projectId: String,
        baseName: String,
    ): String = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        val folderName = requireFolderName(masterUri, projectId)
        val existingLower = masterFolderBridge
            .listFiles(masterUri, folderName, MasterFolderBridge.OUTPUT_DIR, recursive = false)
            .filter { !it.isDirectory }
            .map { it.name.lowercase() }
            .toSet()

        val rawBase = baseName.trim().removeSuffix(".pdf").removeSuffix(".PDF")
        val sanitizedBase = MasterFolderBridge.sanitizeFileName(rawBase)
        val firstCandidate = "$sanitizedBase.pdf"
        if (firstCandidate.lowercase() !in existingLower) return@withContext firstCandidate

        var idx = 2
        var candidate = "${sanitizedBase}_$idx.pdf"
        while (candidate.lowercase() in existingLower) {
            idx++
            candidate = "${sanitizedBase}_$idx.pdf"
        }
        candidate
    }

    // ---- Granular Storage Breakdown & Clear ----

    suspend fun computeStorageBreakdown(projectId: String): StorageBreakdown =
        withContext(ioDispatcher) {
            val masterUri = requireAccessibleMasterUri()
            mutexFor(projectId).withLock {
                val folderName = requireFolderName(masterUri, projectId)
                val manifest = requireManifest(masterUri, folderName, projectId)

                val pageBySourcePath = manifest.pages.associateBy {
                    runCatching { MasterFolderBridge.normalizeRelativePath(it.sourceFile) }.getOrDefault(it.sourceFile)
                }

                // 1. Source files (files in source/ plus any manifest-referenced source outside source/)
                val diskSourceFiles = masterFolderBridge
                    .listFiles(masterUri, folderName, MasterFolderBridge.SOURCE_DIR, recursive = false)
                    .filter { !it.isDirectory && !it.name.contains(".tmp") }

                var sourceActiveBytes = 0L
                var sourceActiveCount = 0
                var sourceDeletedBytes = 0L
                var sourceDeletedCount = 0
                val countedSourcePaths = mutableSetOf<String>()

                for (entry in diskSourceFiles) {
                    val norm = MasterFolderBridge.normalizeRelativePath(entry.relativePath)
                    countedSourcePaths.add(norm)
                    val page = pageBySourcePath[norm]
                    if (page != null && !page.isDeleted) {
                        sourceActiveBytes += entry.sizeBytes
                        sourceActiveCount++
                    } else {
                        sourceDeletedBytes += entry.sizeBytes
                        sourceDeletedCount++
                    }
                }

                // Account for any auto-indexed source files living directly in project root
                for (page in manifest.pages) {
                    val norm = runCatching { MasterFolderBridge.normalizeRelativePath(page.sourceFile) }
                        .getOrNull() ?: continue
                    if (norm in countedSourcePaths) continue
                    val size = masterFolderBridge.fileSize(masterUri, folderName, norm)
                    if (size > 0L || masterFolderBridge.exists(masterUri, folderName, norm)) {
                        if (!page.isDeleted) {
                            sourceActiveBytes += size
                            sourceActiveCount++
                        } else {
                            sourceDeletedBytes += size
                            sourceDeletedCount++
                        }
                    }
                }

                // 2. Processed renders (direct files in processed/, intentionally excluding processed/masks/)
                val activeProcessedPaths = manifest.pages
                    .filter { !it.isDeleted }
                    .mapNotNull { page ->
                        page.processed.file?.let {
                            runCatching { MasterFolderBridge.normalizeRelativePath(it) }.getOrNull()
                        }
                    }
                    .toSet()

                val diskProcessedFiles = masterFolderBridge
                    .listFiles(masterUri, folderName, MasterFolderBridge.PROCESSED_DIR, recursive = false)
                    .filter { !it.isDirectory && !it.name.contains(".tmp") }

                var processedActiveBytes = 0L
                var processedActiveCount = 0
                var processedDeletedBytes = 0L
                var processedDeletedCount = 0

                for (entry in diskProcessedFiles) {
                    val norm = MasterFolderBridge.normalizeRelativePath(entry.relativePath)
                    if (norm in activeProcessedPaths) {
                        processedActiveBytes += entry.sizeBytes
                        processedActiveCount++
                    } else {
                        processedDeletedBytes += entry.sizeBytes
                        processedDeletedCount++
                    }
                }

                // 3. Exported PDFs in output/
                val exportRecordByPath = manifest.exports.associateBy {
                    runCatching { MasterFolderBridge.normalizeRelativePath(it.file) }
                        .getOrDefault(it.file)
                        .lowercase()
                }

                val diskPdfFiles = masterFolderBridge
                    .listFiles(masterUri, folderName, MasterFolderBridge.OUTPUT_DIR, recursive = false)
                    .filter { !it.isDirectory && it.name.lowercase().endsWith(".pdf") }

                val pdfs = diskPdfFiles.map { entry ->
                    val norm = MasterFolderBridge.normalizeRelativePath(entry.relativePath)
                    val rec = exportRecordByPath[norm.lowercase()]
                    PdfFileInfo(
                        fileName = entry.name,
                        relativePath = norm,
                        sizeBytes = entry.sizeBytes,
                        pageCount = rec?.pageCount,
                        createdAt = rec?.createdAt ?: formatEpochMs(entry.lastModifiedMs),
                    )
                }.sortedByDescending { parseTimestampEpoch(it.createdAt.orEmpty()) }

                val masksBytes = masterFolderBridge.computeDirectoryBytes(
                    masterUri,
                    folderName,
                    MasterFolderBridge.MASKS_DIR,
                )
                val manifestBytes = masterFolderBridge.fileSize(
                    masterUri,
                    folderName,
                    MasterFolderBridge.MANIFEST_FILE,
                )

                val totalBytes = sourceActiveBytes +
                    sourceDeletedBytes +
                    processedActiveBytes +
                    processedDeletedBytes +
                    pdfs.sumOf { it.sizeBytes } +
                    masksBytes +
                    manifestBytes

                StorageBreakdown(
                    totalBytes = totalBytes,
                    sourceActiveBytes = sourceActiveBytes,
                    sourceActiveCount = sourceActiveCount,
                    sourceDeletedBytes = sourceDeletedBytes,
                    sourceDeletedCount = sourceDeletedCount,
                    processedActiveBytes = processedActiveBytes,
                    processedActiveCount = processedActiveCount,
                    processedDeletedBytes = processedDeletedBytes,
                    processedDeletedCount = processedDeletedCount,
                    pdfs = pdfs,
                )
            }
        }

    /**
     * Mode 1: Deletes soft-deleted originals (and any orphaned files in `source/`) and purges
     * soft-deleted page entries from `project.json`.
     */
    suspend fun clearDeletedSourceImages(projectId: String): Long = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)

            var freedBytes = 0L
            val activeSourcePaths = current.pages
                .filter { !it.isDeleted }
                .mapNotNull { runCatching { MasterFolderBridge.normalizeRelativePath(it.sourceFile) }.getOrNull() }
                .toSet()

            // Delete source files for all soft-deleted pages
            for (page in current.pages.filter { it.isDeleted }) {
                val path = runCatching { MasterFolderBridge.normalizeRelativePath(page.sourceFile) }
                    .getOrNull() ?: continue
                if (path !in activeSourcePaths) {
                    freedBytes += masterFolderBridge.deleteFile(masterUri, projectId, folderName, path)
                }
            }

            // Also delete any orphaned files inside source/ not referenced by an active page
            val diskSourceFiles = masterFolderBridge
                .listFiles(masterUri, folderName, MasterFolderBridge.SOURCE_DIR, recursive = false)
                .filter { !it.isDirectory }
            for (entry in diskSourceFiles) {
                val norm = MasterFolderBridge.normalizeRelativePath(entry.relativePath)
                if (norm !in activeSourcePaths) {
                    freedBytes += masterFolderBridge.deleteFile(masterUri, projectId, folderName, norm)
                }
            }

            // Purge deleted page entries from project.json and re-index active pages
            val remainingActive = current.pages
                .filter { !it.isDeleted }
                .sortedBy { it.order }
                .mapIndexed { idx, page -> page.copy(order = idx) }

            val updated = current.copy(
                updatedAt = nowIso(),
                pages = remainingActive,
            )
            writeManifestToDisk(masterUri, folderName, updated)
            flowFor(projectId).value = updated
            notifyProjectsInvalidated()
            freedBytes
        }
    }

    /**
     * Mode 2: Deletes ALL source images (active + soft-deleted + orphaned) in `source/`.
     * Preserves `processed/`, `processed/masks/`, and `output/` PDFs intact.
     */
    suspend fun clearAllSourceImages(projectId: String): Long = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)

            var freedBytes = 0L
            val deletedPaths = mutableSetOf<String>()

            // Delete every file in source/
            val diskSourceFiles = masterFolderBridge
                .listFiles(masterUri, folderName, MasterFolderBridge.SOURCE_DIR, recursive = false)
                .filter { !it.isDirectory }
            for (entry in diskSourceFiles) {
                val norm = MasterFolderBridge.normalizeRelativePath(entry.relativePath)
                freedBytes += masterFolderBridge.deleteFile(masterUri, projectId, folderName, norm)
                deletedPaths.add(norm)
            }

            // Also delete any manifest-referenced source files that lived outside source/
            for (page in current.pages) {
                val norm = runCatching { MasterFolderBridge.normalizeRelativePath(page.sourceFile) }
                    .getOrNull() ?: continue
                if (norm !in deletedPaths) {
                    freedBytes += masterFolderBridge.deleteFile(masterUri, projectId, folderName, norm)
                    deletedPaths.add(norm)
                }
            }

            // Purge soft-deleted pages and clear sourceSizeBytes on remaining active pages
            val remainingActive = current.pages
                .filter { !it.isDeleted }
                .sortedBy { it.order }
                .mapIndexed { idx, page -> page.copy(order = idx, sourceSizeBytes = 0L) }

            val updated = current.copy(
                updatedAt = nowIso(),
                pages = remainingActive,
            )
            writeManifestToDisk(masterUri, folderName, updated)
            flowFor(projectId).value = updated
            notifyProjectsInvalidated()
            freedBytes
        }
    }

    /**
     * Mode 3: Deletes processed renders belonging to soft-deleted pages AND orphaned/stale renders
     * in `processed/`. Leaves active renders and `processed/masks/` intact.
     */
    suspend fun clearDeletedProcessedImages(projectId: String): Long = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)

            val activeProcessedPaths = current.pages
                .filter { !it.isDeleted }
                .mapNotNull { page ->
                    page.processed.file?.let {
                        runCatching { MasterFolderBridge.normalizeRelativePath(it) }.getOrNull()
                    }
                }
                .toSet()

            var freedBytes = 0L
            val diskProcessedFiles = masterFolderBridge
                .listFiles(masterUri, folderName, MasterFolderBridge.PROCESSED_DIR, recursive = false)
                .filter { !it.isDirectory }

            for (entry in diskProcessedFiles) {
                val norm = MasterFolderBridge.normalizeRelativePath(entry.relativePath)
                if (norm !in activeProcessedPaths) {
                    freedBytes += masterFolderBridge.deleteFile(masterUri, projectId, folderName, norm)
                }
            }

            val updatedPages = current.pages.map { page ->
                if (page.isDeleted && page.processed.file != null) {
                    page.copy(processed = ProcessedRecord())
                } else {
                    page
                }
            }

            val updated = current.copy(
                updatedAt = nowIso(),
                pages = updatedPages,
            )
            writeManifestToDisk(masterUri, folderName, updated)
            flowFor(projectId).value = updated
            notifyProjectsInvalidated()
            freedBytes
        }
    }

    /**
     * Mode 4: Deletes ALL rendered images directly in `processed/`, while preserving
     * `processed/masks/` intact so non-destructive finger edits remain reversible on re-render.
     */
    suspend fun clearAllProcessedImages(projectId: String): Long = withContext(ioDispatcher) {
        val masterUri = requireAccessibleMasterUri()
        mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)

            var freedBytes = 0L
            // Non-recursive listing of processed/ intentionally skips processed/masks/ subdirectory
            val diskProcessedFiles = masterFolderBridge
                .listFiles(masterUri, folderName, MasterFolderBridge.PROCESSED_DIR, recursive = false)
                .filter { !it.isDirectory }

            for (entry in diskProcessedFiles) {
                val norm = MasterFolderBridge.normalizeRelativePath(entry.relativePath)
                freedBytes += masterFolderBridge.deleteFile(masterUri, projectId, folderName, norm)
            }

            val updatedPages = current.pages.map { page ->
                if (page.processed.file != null || page.processed.sizeBytes > 0L) {
                    page.copy(processed = ProcessedRecord())
                } else {
                    page
                }
            }

            val updated = current.copy(
                updatedAt = nowIso(),
                pages = updatedPages,
            )
            writeManifestToDisk(masterUri, folderName, updated)
            flowFor(projectId).value = updated
            notifyProjectsInvalidated()
            freedBytes
        }
    }

    /**
     * Mode 5: Deletes an individual exported PDF from `output/` and removes its record
     * from `project.json`.
     */
    suspend fun deleteExportPdf(projectId: String, pdfFileName: String): Long =
        withContext(ioDispatcher) {
            val masterUri = requireAccessibleMasterUri()
            val normalizedPdf = normalizePdfFileName(pdfFileName)
            val relativePath = "${MasterFolderBridge.OUTPUT_DIR}/$normalizedPdf"

            mutexFor(projectId).withLock {
                val folderName = requireFolderName(masterUri, projectId)
                val current = flowFor(projectId).value ?: requireManifest(masterUri, folderName, projectId)

                val freedBytes = masterFolderBridge.deleteFile(
                    masterUri = masterUri,
                    projectId = projectId,
                    folderName = folderName,
                    relativePath = relativePath,
                )

                val remainingExports = current.exports.filterNot { rec ->
                    val recNorm = runCatching { MasterFolderBridge.normalizeRelativePath(rec.file) }
                        .getOrDefault(rec.file)
                    recNorm.equals(relativePath, ignoreCase = true) ||
                        recNorm.substringAfterLast('/').equals(normalizedPdf, ignoreCase = true)
                }

                val updated = current.copy(
                    updatedAt = nowIso(),
                    exports = remainingExports,
                )
                writeManifestToDisk(masterUri, folderName, updated)
                flowFor(projectId).value = updated
                notifyProjectsInvalidated()
                freedBytes
            }
        }

    // ---- Crash-Resumable Export Checkpoints ----

    suspend fun getExportCacheDir(projectId: String, configHash: String): File =
        withContext(ioDispatcher) {
            val masterUri = requireAccessibleMasterUri()
            val folderName = requireFolderName(masterUri, projectId)
            masterFolderBridge.getExportCacheDir(masterUri, projectId, folderName, configHash)
        }

    suspend fun saveExportCheckpoint(projectId: String, checkpoint: ExportCheckpoint) =
        withContext(ioDispatcher) {
            val masterUri = requireAccessibleMasterUri()
            mutexFor(projectId).withLock {
                val folderName = requireFolderName(masterUri, projectId)
                val stamped = if (checkpoint.updatedAt.isBlank()) {
                    checkpoint.copy(updatedAt = nowIso())
                } else {
                    checkpoint
                }
                val encoded = json.encodeToString(ExportCheckpoint.serializer(), stamped)
                masterFolderBridge.writeBytesAtomic(
                    masterUri = masterUri,
                    folderName = folderName,
                    relativePath = MasterFolderBridge.EXPORT_CHECKPOINT_FILE,
                    mimeType = MIME_JSON,
                    bytes = encoded.toByteArray(Charsets.UTF_8),
                )
            }
        }

    suspend fun loadExportCheckpoint(projectId: String): ExportCheckpoint? =
        withContext(ioDispatcher) {
            val masterUri = currentMasterUriOrNull() ?: return@withContext null
            mutexFor(projectId).withLock {
                val folderName = resolveFolderName(masterUri, projectId) ?: return@withLock null
                val raw = masterFolderBridge.readText(
                    masterUri = masterUri,
                    folderName = folderName,
                    relativePath = MasterFolderBridge.EXPORT_CHECKPOINT_FILE,
                    allowTmpRecovery = true,
                ) ?: return@withLock null
                runCatching {
                    json.decodeFromString(ExportCheckpoint.serializer(), raw)
                }.getOrNull()
            }
        }

    suspend fun clearExportCheckpoint(projectId: String, configHash: String? = null) =
        withContext(ioDispatcher) {
            val masterUri = currentMasterUriOrNull() ?: return@withContext
            mutexFor(projectId).withLock {
                val folderName = resolveFolderName(masterUri, projectId)
                if (folderName != null) {
                    masterFolderBridge.deleteFile(
                        masterUri = masterUri,
                        projectId = projectId,
                        folderName = folderName,
                        relativePath = MasterFolderBridge.EXPORT_CHECKPOINT_FILE,
                    )
                    masterFolderBridge.deleteFile(
                        masterUri = masterUri,
                        projectId = projectId,
                        folderName = folderName,
                        relativePath = "${MasterFolderBridge.EXPORT_CHECKPOINT_FILE}.tmp",
                    )
                    if (configHash != null) {
                        val safeHash = MasterFolderBridge.sanitizeFolderName(configHash)
                        masterFolderBridge.deleteDirectory(
                            masterUri = masterUri,
                            folderName = folderName,
                            relativeDir = "${MasterFolderBridge.EXPORT_CACHE_DIR}/$safeHash",
                        )
                    } else {
                        val entries = masterFolderBridge.listFiles(
                            masterUri = masterUri,
                            folderName = folderName,
                            relativeDir = MasterFolderBridge.EXPORT_CACHE_DIR,
                            recursive = false,
                        )
                        for (entry in entries) {
                            if (entry.isDirectory) {
                                masterFolderBridge.deleteDirectory(masterUri, folderName, entry.relativePath)
                            } else {
                                masterFolderBridge.deleteFile(masterUri, projectId, folderName, entry.relativePath)
                            }
                        }
                    }
                }
                masterFolderBridge.clearLocalExportCache(masterUri, projectId, configHash)
            }
        }

    /**
     * Deletes stale export `.pgstream` cache subdirectories in both `files/export_cache/<projectId>/`
     * and the project's `.export_cache/` folder whose config hash differs from [keepConfigHash].
     */
    suspend fun pruneStaleExportCaches(projectId: String, keepConfigHash: String? = null) =
        withContext(ioDispatcher) {
            mutexFor(projectId).withLock {
                val masterUri = currentMasterUriOrNull() ?: return@withContext
                masterFolderBridge.pruneLocalExportCache(masterUri, projectId, keepConfigHash)
                val folderName = resolveFolderName(masterUri, projectId) ?: return@withContext
                val keepDirName = keepConfigHash?.let { MasterFolderBridge.sanitizeFolderName(it) }
                val entries = masterFolderBridge.listFiles(
                    masterUri = masterUri,
                    folderName = folderName,
                    relativeDir = MasterFolderBridge.EXPORT_CACHE_DIR,
                    recursive = false,
                )
                for (entry in entries) {
                    if (entry.isDirectory && (keepDirName == null || entry.name != keepDirName)) {
                        masterFolderBridge.deleteDirectory(masterUri, folderName, entry.relativePath)
                    }
                }
            }
        }

    // ---- PC Link ----

    data class LinkProjectRecord(
        val projectId: String,
        val folderName: String,
        val manifest: ProjectManifest,
    )

    /** File operations for the PC Link, always against the Primary master folder. */
    val linkFileStore: MasterFolderLinkStore by lazy {
        MasterFolderLinkStore(masterFolderBridge) { cachedPrimaryMasterUri ?: cachedMasterUri }
    }

    /** Every scan with its manifest on Primary, read fresh from disk (the PC must see the true state). */
    suspend fun listLinkProjects(): List<LinkProjectRecord> = withContext(ioDispatcher) {
        val masterUri = primaryMasterUriOrNull() ?: return@withContext emptyList()
        if (!masterFolderBridge.isAccessible(masterUri)) return@withContext emptyList()
        val isActiveRoot = (_activeSourceOverrideUri.value == null)
        masterFolderBridge.listProjectFolderEntries(masterUri).mapNotNull { entry ->
            if (masterFolderBridge.exists(masterUri, entry.folderName, MasterFolderBridge.COPY_IN_PROGRESS_MARKER)) {
                return@mapNotNull null
            }
            val manifest = readManifestFromDisk(masterUri, entry.folderName) ?: return@mapNotNull null
            if (isActiveRoot) {
                projectIdToFolderName[manifest.projectId] = entry.folderName
            }
            LinkProjectRecord(manifest.projectId, entry.folderName, manifest)
        }
    }

    suspend fun findLinkProject(projectId: String): LinkProjectRecord? = withContext(ioDispatcher) {
        val masterUri = primaryMasterUriOrNull() ?: return@withContext null
        if (!masterFolderBridge.isAccessible(masterUri)) return@withContext null
        val folderName = resolveFolderName(masterUri, projectId) ?: return@withContext null
        val manifest = readManifestFromDisk(masterUri, folderName) ?: return@withContext null
        LinkProjectRecord(projectId, folderName, manifest)
    }

    /**
     * Read-modify-write of `project.json` under the project's lock, where [block] may do suspend
     * file work before the swap. [block] returns the manifest to write (null = leave it) and a result.
     */
    suspend fun <T> transactManifest(
        projectId: String,
        block: suspend (ProjectManifest) -> Pair<ProjectManifest?, T>,
    ): T = withContext(ioDispatcher) {
        val masterUri = primaryMasterUriOrNull()
            ?: throw IOException("Master folder is not configured")
        if (!masterFolderBridge.isAccessible(masterUri)) {
            throw IOException("Master folder is not accessible: $masterUri")
        }
        val isActiveRoot = (currentMasterUriOrNull() == masterUri)
        val result = mutexFor(projectId).withLock {
            val folderName = requireFolderName(masterUri, projectId)
            val current = requireManifest(masterUri, folderName, projectId)
            val (write, value) = block(current)
            if (write != null) {
                val updated = write.copy(projectId = current.projectId, updatedAt = nowIso())
                writeManifestToDisk(masterUri, folderName, updated)
                if (isActiveRoot) {
                    flowFor(projectId).value = updated
                }
            }
            value
        }
        if (isActiveRoot) {
            notifyProjectsInvalidated()
        }
        result
    }

    /** "Take back on phone": drops the PC's lease. A later PC check-in then lands as a new scan if edited here. */
    suspend fun clearHostLease(projectId: String): ProjectManifest =
        updateManifest(projectId) { it.copy(hostLease = null) }

    /** After the PC replaced files of a scan: drop every cached copy and re-read the manifest. */
    suspend fun refreshAfterExternalChange(projectId: String) = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull()
        if (masterUri != null) {
            masterFolderBridge.evictWorkCache(masterUri, projectId)
            projectIdToFolderName[projectId]?.let { invalidateHomeIndexFolder(masterUri, it) }
        } else {
            masterFolderBridge.evictWorkCache(projectId)
        }
        masterFolderBridge.clearCaches()
        loadManifest(projectId)
        notifyProjectsInvalidated()
    }

    suspend fun getProjectFolderName(projectId: String): String? = withContext(ioDispatcher) {
        val masterUri = currentMasterUriOrNull() ?: return@withContext null
        resolveFolderName(masterUri, projectId)
    }

    // ---- Internal Helpers ----

    private suspend fun primaryMasterUriOrNull(): String? {
        val uri = settingsRepository.getCurrentSettings().masterFolderUri
        cachedPrimaryMasterUri = uri
        return uri
    }

    private suspend fun currentMasterUriOrNull(): String? {
        val primary = primaryMasterUriOrNull()
        val uri = _activeSourceOverrideUri.value ?: primary
        if (uri != cachedMasterUri) {
            resetCachedMappings(uri)
        }
        return uri
    }

    private suspend fun requireAccessibleMasterUri(): String {
        val uri = currentMasterUriOrNull()
            ?: throw IOException("Master folder is not configured")
        if (!masterFolderBridge.isAccessible(uri)) {
            throw IOException("Master folder is not accessible: $uri")
        }
        return uri
    }

    private fun notifyProjectsInvalidated() {
        _projectsInvalidated.tryEmit(Unit)
    }

    private fun resetCachedMappings(newMasterUri: String?) {
        cachedMasterUri = newMasterUri
        projectIdToFolderName.clear()
        manifestFlows.values.forEach { it.value = null }
        masterFolderBridge.clearCaches()
        synchronized(homeIndexLock) {
            homeIndexMutationEpoch.incrementAndGet()
            mutatedFoldersSinceEpoch.clear()
            loadedHomeIndexUri = null
            loadedHomeIndex.clear()
        }
    }

    private fun invalidateHomeIndexFolder(masterUri: String, folderName: String) {
        synchronized(homeIndexLock) {
            homeIndexMutationEpoch.incrementAndGet()
            mutatedFoldersSinceEpoch.add(folderName)
            if (loadedHomeIndexUri == masterUri) {
                loadedHomeIndex.remove(folderName)
            }
        }
    }

    private fun homeIndexFileFor(masterUri: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(masterUri.toByteArray(Charsets.UTF_8))
        val hex = digest.take(8).joinToString("") { "%02x".format(it) }
        return File(context.filesDir, "home_index_$hex.json")
    }

    private fun ensureHomeIndexLoadedLocked(masterUri: String) {
        if (loadedHomeIndexUri == masterUri) return
        loadedHomeIndexUri = masterUri
        loadedHomeIndex.clear()
        val indexFile = homeIndexFileFor(masterUri)
        if (!indexFile.isFile) return
        val parsed = runCatching {
            json.decodeFromString(HomeSummaryIndex.serializer(), indexFile.readText(Charsets.UTF_8))
        }.getOrNull()
        if (parsed != null && parsed.masterUri == masterUri) {
            loadedHomeIndex.putAll(parsed.entries)
        }
    }

    private fun persistHomeIndexAfterScan(
        masterUri: String,
        scannedEntries: Map<String, CachedSummaryEntry>,
        scanStartEpoch: Long,
    ) {
        val snapshotToWrite: HomeSummaryIndex
        synchronized(homeIndexLock) {
            if (loadedHomeIndexUri != masterUri) return
            val filtered = HashMap(scannedEntries)
            if (homeIndexMutationEpoch.get() != scanStartEpoch) {
                for (dirtyFolder in mutatedFoldersSinceEpoch) {
                    filtered.remove(dirtyFolder)
                }
            }
            loadedHomeIndex.clear()
            loadedHomeIndex.putAll(filtered)
            snapshotToWrite = HomeSummaryIndex(
                masterUri = masterUri,
                entries = HashMap(loadedHomeIndex),
            )
        }
        runCatching {
            val target = homeIndexFileFor(masterUri)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp.${randomHex(6)}")
            tmp.writeText(json.encodeToString(HomeSummaryIndex.serializer(), snapshotToWrite), Charsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
    }

    private fun mutexFor(projectId: String): Mutex =
        projectMutexes.computeIfAbsent(projectId) { Mutex() }

    private fun flowFor(projectId: String): MutableStateFlow<ProjectManifest?> =
        manifestFlows.computeIfAbsent(projectId) { MutableStateFlow(null) }

    private fun resolveFolderName(masterUri: String, projectId: String): String? {
        val cached = projectIdToFolderName[projectId]
        if (cached != null &&
            masterFolderBridge.exists(masterUri, cached, MasterFolderBridge.MANIFEST_FILE)
        ) {
            return cached
        }

        val indexedFolder = synchronized(homeIndexLock) {
            ensureHomeIndexLoadedLocked(masterUri)
            loadedHomeIndex.values.firstOrNull { it.projectId == projectId }?.folderName
        }
        if (indexedFolder != null &&
            masterFolderBridge.exists(masterUri, indexedFolder, MasterFolderBridge.MANIFEST_FILE)
        ) {
            projectIdToFolderName[projectId] = indexedFolder
            return indexedFolder
        }

        // Fallback scan in case folder was renamed externally or cache hasn't been populated yet
        val isSaf = masterFolderBridge.isSafUri(masterUri)
        val treeUri = if (isSaf) Uri.parse(masterUri) else null
        for (entry in masterFolderBridge.listProjectFolderEntries(masterUri)) {
            if (entry.folderName.startsWith(".")) continue
            val manifest = if (isSaf && entry.safDocId != null && treeUri != null) {
                val (mChild, copyInProgress) = masterFolderBridge.queryManifestAndCopyMarker(treeUri, entry.safDocId)
                if (copyInProgress) continue
                val rawBytes = mChild?.let { masterFolderBridge.readSafFileByDocId(treeUri, it.documentId) }
                rawBytes?.toString(Charsets.UTF_8)?.let { raw ->
                    runCatching { json.decodeFromString(ProjectManifest.serializer(), raw) }.getOrNull()
                } ?: readManifestFromDisk(masterUri, entry.folderName)
            } else {
                if (masterFolderBridge.exists(masterUri, entry.folderName, MasterFolderBridge.COPY_IN_PROGRESS_MARKER)) {
                    continue
                }
                readManifestFromDisk(masterUri, entry.folderName)
            } ?: continue
            if (masterUri == cachedMasterUri) {
                projectIdToFolderName[manifest.projectId] = entry.folderName
            }
            if (manifest.projectId == projectId) {
                return entry.folderName
            }
        }
        return null
    }

    private fun requireFolderName(masterUri: String, projectId: String): String {
        return resolveFolderName(masterUri, projectId)
            ?: throw NoSuchElementException("Project not found: $projectId")
    }

    private fun readManifestFromDisk(masterUri: String, folderName: String): ProjectManifest? {
        val raw = masterFolderBridge.readText(
            masterUri = masterUri,
            folderName = folderName,
            relativePath = MasterFolderBridge.MANIFEST_FILE,
            allowTmpRecovery = true,
        ) ?: return null

        val primary = runCatching {
            json.decodeFromString(ProjectManifest.serializer(), raw)
        }.getOrNull()
        if (primary != null) return primary

        // If primary project.json was corrupted, try .tmp backup explicitly
        val backupRaw = masterFolderBridge.readText(
            masterUri = masterUri,
            folderName = folderName,
            relativePath = "${MasterFolderBridge.MANIFEST_FILE}.tmp",
            allowTmpRecovery = false,
        ) ?: return null
        return runCatching {
            json.decodeFromString(ProjectManifest.serializer(), backupRaw)
        }.getOrNull()
    }

    private fun requireManifest(
        masterUri: String,
        folderName: String,
        projectId: String,
    ): ProjectManifest {
        return readManifestFromDisk(masterUri, folderName)
            ?: throw IllegalStateException("Manifest missing or corrupted for project $projectId ($folderName)")
    }

    private fun writeManifestToDisk(
        masterUri: String,
        folderName: String,
        manifest: ProjectManifest,
    ) {
        val encoded = json.encodeToString(ProjectManifest.serializer(), manifest)
        val stat = masterFolderBridge.writeBytesAtomicWithStat(
            masterUri = masterUri,
            folderName = folderName,
            relativePath = MasterFolderBridge.MANIFEST_FILE,
            mimeType = MIME_JSON,
            bytes = encoded.toByteArray(Charsets.UTF_8),
        )
        updateHomeIndexEntry(masterUri, folderName, manifest, stat)
    }

    private fun updateHomeIndexEntry(
        masterUri: String,
        folderName: String,
        manifest: ProjectManifest,
        stat: MasterFolderBridge.AtomicWriteStat,
    ) {
        synchronized(homeIndexLock) {
            ensureHomeIndexLoadedLocked(masterUri)
            val existing = loadedHomeIndex[folderName]
            val firstActive = manifest.activePages().firstOrNull()
            val thumbSourceKey = firstActive?.let { it.processed.file ?: it.sourceFile }
            val summary = buildProjectSummaryFromManifestOnly(
                masterUri = masterUri,
                folderName = folderName,
                manifest = manifest,
                manifestSizeBytes = stat.bytesWritten,
                cachedThumbnailPath = existing?.thumbnailPath,
                cachedThumbnailSourceKey = existing?.thumbnailSourceKey,
            )
            if (stat.lastModifiedMs > 0L) {
                loadedHomeIndex[folderName] = CachedSummaryEntry.fromSummary(
                    manifestLastModifiedMs = stat.lastModifiedMs,
                    manifestSizeBytes = stat.bytesWritten,
                    summary = summary,
                    thumbnailSourceKey = thumbSourceKey,
                )
                mutatedFoldersSinceEpoch.remove(folderName)
            } else {
                homeIndexMutationEpoch.incrementAndGet()
                mutatedFoldersSinceEpoch.add(folderName)
                loadedHomeIndex.remove(folderName)
            }
        }
    }

    private data class FolderScanResult(
        val summary: ProjectSummary,
        val cacheEntry: CachedSummaryEntry?,
        val manifest: ProjectManifest?,
    )

    private data class LocalDirStats(
        val count: Int,
        val totalBytes: Long,
    )

    private fun scanLocalSourceImageDir(dir: File): LocalDirStats {
        if (!dir.exists() || !dir.isDirectory) return LocalDirStats(0, 0L)
        val files = dir.listFiles() ?: return LocalDirStats(0, 0L)
        var count = 0
        var bytes = 0L
        for (f in files) {
            if (f.isFile && !f.name.contains(".tmp")) {
                bytes += f.length()
                if (isSupportedImageName(f.name)) count++
            }
        }
        return LocalDirStats(count, bytes)
    }

    private fun scanLocalNonTmpFiles(dir: File): LocalDirStats {
        if (!dir.exists() || !dir.isDirectory) return LocalDirStats(0, 0L)
        val files = dir.listFiles() ?: return LocalDirStats(0, 0L)
        var count = 0
        var bytes = 0L
        for (f in files) {
            if (f.isFile && !f.name.contains(".tmp")) {
                count++
                bytes += f.length()
            }
        }
        return LocalDirStats(count, bytes)
    }

    private fun scanLocalPdfDir(dir: File): LocalDirStats {
        if (!dir.exists() || !dir.isDirectory) return LocalDirStats(0, 0L)
        val files = dir.listFiles() ?: return LocalDirStats(0, 0L)
        var count = 0
        var bytes = 0L
        for (f in files) {
            if (f.isFile && f.name.lowercase().endsWith(".pdf")) {
                count++
                bytes += f.length()
            }
        }
        return LocalDirStats(count, bytes)
    }

    private fun isThumbnailRefValid(
        thumbnailPath: String?,
        activeSourceCount: Int,
        masterUri: String,
    ): Boolean {
        if (thumbnailPath.isNullOrBlank()) {
            return activeSourceCount == 0
        }
        if (masterFolderBridge.isSafUri(thumbnailPath) ||
            (masterFolderBridge.isSafUri(masterUri) && thumbnailPath.startsWith("content://", ignoreCase = true))
        ) {
            return true
        }
        val f = File(thumbnailPath)
        return f.isFile && f.length() > 0L
    }

    private fun processFolderEntryForSummary(
        masterUri: String,
        isSaf: Boolean,
        treeUri: Uri?,
        entry: ProjectFolderEntry,
        cached: CachedSummaryEntry?,
    ): FolderScanResult? {
        if (isSaf && treeUri != null) {
            val (manifestChild, copyInProgress) = entry.safDocId?.let { docId ->
                masterFolderBridge.queryManifestAndCopyMarker(treeUri, docId)
            } ?: (null to false)
            if (copyInProgress) return null
            if (manifestChild != null) {
                if (cached != null &&
                    manifestChild.lastModified > 0L &&
                    cached.manifestLastModifiedMs == manifestChild.lastModified &&
                    cached.manifestSizeBytes == manifestChild.sizeBytes &&
                    isThumbnailRefValid(cached.thumbnailPath, cached.activeSourceCount, masterUri)
                ) {
                    return FolderScanResult(
                        summary = cached.toProjectSummary(),
                        cacheEntry = cached,
                        manifest = null,
                    )
                }

                val rawBytes = masterFolderBridge.readSafFileByDocId(treeUri, manifestChild.documentId)
                val manifest = rawBytes?.toString(Charsets.UTF_8)?.let { raw ->
                    runCatching { json.decodeFromString(ProjectManifest.serializer(), raw) }.getOrNull()
                } ?: readManifestFromDisk(masterUri, entry.folderName) ?: return null

                val summary = buildProjectSummaryFromManifestOnly(
                    masterUri = masterUri,
                    folderName = entry.folderName,
                    manifest = manifest,
                    manifestSizeBytes = manifestChild.sizeBytes,
                )
                val thumbSourceKey = manifest.activePages().firstOrNull()?.let { it.processed.file ?: it.sourceFile }
                val cacheEntry = CachedSummaryEntry.fromSummary(
                    manifestLastModifiedMs = manifestChild.lastModified,
                    manifestSizeBytes = manifestChild.sizeBytes,
                    summary = summary,
                    thumbnailSourceKey = thumbSourceKey,
                )
                return FolderScanResult(summary, cacheEntry, manifest)
            }

            // No project.json yet (externally dropped folder) or provider fallback
            val manifest = loadOrReconcileFolderManifest(masterUri, entry.folderName) ?: return null
            val postChild = entry.safDocId?.let { masterFolderBridge.queryManifestChild(treeUri, it) }
            val manifestSize = postChild?.sizeBytes
                ?: masterFolderBridge.fileSize(masterUri, entry.folderName, MasterFolderBridge.MANIFEST_FILE)
            val summary = buildProjectSummaryFromManifestOnly(
                masterUri = masterUri,
                folderName = entry.folderName,
                manifest = manifest,
                manifestSizeBytes = manifestSize,
            )
            val cacheEntry = if (postChild != null && postChild.lastModified > 0L) {
                CachedSummaryEntry.fromSummary(postChild.lastModified, postChild.sizeBytes, summary)
            } else {
                null
            }
            return FolderScanResult(summary, cacheEntry, manifest)
        }

        // Local file:// backend: fast directory stat check preserves external-drop reconciliation
        val projectDir = masterFolderBridge.resolveLocalProjectDirOrNull(masterUri, entry.folderName)
        if (projectDir != null &&
            entry.manifestLastModifiedMs != null &&
            entry.manifestSizeBytes != null &&
            cached != null &&
            entry.manifestLastModifiedMs > 0L &&
            cached.manifestLastModifiedMs == entry.manifestLastModifiedMs &&
            cached.manifestSizeBytes == entry.manifestSizeBytes
        ) {
            val srcStats = scanLocalSourceImageDir(File(projectDir, MasterFolderBridge.SOURCE_DIR))
            val procStats = scanLocalNonTmpFiles(File(projectDir, MasterFolderBridge.PROCESSED_DIR))
            val pdfStats = scanLocalPdfDir(File(projectDir, MasterFolderBridge.OUTPUT_DIR))
            if (cached.localSourceFileCount == srcStats.count &&
                cached.localSourceBytes == srcStats.totalBytes &&
                cached.processedCount == procStats.count &&
                cached.localProcessedBytes == procStats.totalBytes &&
                cached.pdfCount == pdfStats.count &&
                cached.localOutputBytes == pdfStats.totalBytes &&
                isThumbnailRefValid(cached.thumbnailPath, cached.activeSourceCount, masterUri)
            ) {
                return FolderScanResult(
                    summary = cached.toProjectSummary(),
                    cacheEntry = cached,
                    manifest = null,
                )
            }
        }

        val manifest = loadOrReconcileFolderManifest(masterUri, entry.folderName) ?: return null
        val summary = buildProjectSummary(masterUri, entry.folderName, manifest)
        val cacheEntry = if (projectDir != null) {
            val manifestFile = File(projectDir, MasterFolderBridge.MANIFEST_FILE)
            val srcStats = scanLocalSourceImageDir(File(projectDir, MasterFolderBridge.SOURCE_DIR))
            val procStats = scanLocalNonTmpFiles(File(projectDir, MasterFolderBridge.PROCESSED_DIR))
            val pdfStats = scanLocalPdfDir(File(projectDir, MasterFolderBridge.OUTPUT_DIR))
            CachedSummaryEntry.fromSummary(
                manifestLastModifiedMs = manifestFile.lastModified(),
                manifestSizeBytes = manifestFile.length(),
                summary = summary,
                localSourceFileCount = srcStats.count,
                localSourceBytes = srcStats.totalBytes,
                localProcessedBytes = procStats.totalBytes,
                localOutputBytes = pdfStats.totalBytes,
            )
        } else {
            null
        }
        return FolderScanResult(summary, cacheEntry, manifest)
    }

    private fun buildProjectSummaryFromManifestOnly(
        masterUri: String,
        folderName: String,
        manifest: ProjectManifest,
        manifestSizeBytes: Long,
        cachedThumbnailPath: String? = null,
        cachedThumbnailSourceKey: String? = null,
    ): ProjectSummary {
        var activeSourceCount = 0
        var deletedSourceCount = 0
        var sourceBytes = 0L
        var processedCount = 0
        var processedBytes = 0L

        for (page in manifest.pages) {
            if (page.sourceSizeBytes > 0L) {
                sourceBytes += page.sourceSizeBytes
                if (!page.isDeleted) activeSourceCount++ else deletedSourceCount++
            }
            if (!page.processed.file.isNullOrBlank() || page.processed.sizeBytes > 0L) {
                processedCount++
                processedBytes += page.processed.sizeBytes.coerceAtLeast(0L)
            }
        }
        val sourceCount = activeSourceCount + deletedSourceCount
        val pdfCount = manifest.exports.size
        val outputBytes = manifest.exports.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val totalBytes = sourceBytes + processedBytes + outputBytes + manifestSizeBytes.coerceAtLeast(0L)

        val firstActive = manifest.activePages().firstOrNull()
        val thumbSourceKey = firstActive?.let { it.processed.file ?: it.sourceFile }
        val thumbnailPath = if (firstActive != null &&
            cachedThumbnailPath != null &&
            cachedThumbnailSourceKey == thumbSourceKey &&
            isThumbnailRefValid(cachedThumbnailPath, activeSourceCount, masterUri)
        ) {
            cachedThumbnailPath
        } else {
            firstActive?.let { page ->
                val processedThumb = page.processed.file?.let { procPath ->
                    masterFolderBridge.resolveThumbnailRef(masterUri, manifest.projectId, folderName, procPath)
                }
                processedThumb ?: if (page.sourceSizeBytes > 0L) {
                    masterFolderBridge.resolveThumbnailRef(
                        masterUri,
                        manifest.projectId,
                        folderName,
                        page.sourceFile,
                    )
                } else {
                    null
                }
            }
        }

        return ProjectSummary(
            projectId = manifest.projectId,
            folderName = folderName,
            name = manifest.name,
            totalBytes = totalBytes,
            sourceCount = sourceCount,
            activeSourceCount = activeSourceCount,
            deletedSourceCount = deletedSourceCount,
            processedCount = processedCount,
            pdfCount = pdfCount,
            thumbnailPath = thumbnailPath,
            updatedAt = manifest.updatedAt,
            hostLease = manifest.hostLease,
        )
    }

    private fun loadOrReconcileFolderManifest(
        masterUri: String,
        folderName: String,
    ): ProjectManifest? {
        if (folderName.startsWith(".")) return null
        if (masterFolderBridge.exists(masterUri, folderName, MasterFolderBridge.COPY_IN_PROGRESS_MARKER)) {
            return null
        }
        val existing = readManifestFromDisk(masterUri, folderName)
        if (existing != null) {
            return reconcileExternalSourceAdditions(masterUri, folderName, existing)
        }

        // Auto-index externally dropped folders that contain images (in source/ or root) or PDFs
        val sourceImages = masterFolderBridge
            .listFiles(masterUri, folderName, MasterFolderBridge.SOURCE_DIR, recursive = false)
            .filter { !it.isDirectory && isSupportedImageName(it.name) }
            .sortedBy { it.name.lowercase() }

        val rootImages = masterFolderBridge
            .listFiles(masterUri, folderName, "", recursive = false)
            .filter { !it.isDirectory && isSupportedImageName(it.name) }
            .sortedBy { it.name.lowercase() }

        val pdfFiles = masterFolderBridge
            .listFiles(masterUri, folderName, MasterFolderBridge.OUTPUT_DIR, recursive = false)
            .filter { !it.isDirectory && it.name.lowercase().endsWith(".pdf") }

        val candidateImages = sourceImages + rootImages
        if (candidateImages.isEmpty() && pdfFiles.isEmpty()) {
            return null
        }

        masterFolderBridge.ensureProjectSubdirs(masterUri, folderName)
        val projectId = generateProjectId()
        val now = nowIso()

        val pages = candidateImages.mapIndexed { idx, entry ->
            val readable = masterFolderBridge.resolveReadableFile(
                masterUri,
                projectId,
                folderName,
                entry.relativePath,
            )
            val meta = readable?.let { ImageMetadataReader.read(it) } ?: ImageMetadata(0, 0, 0)
            val seqStr = (idx + 1).toString().padStart(4, '0')
            PageEntry(
                pageId = "pg_${seqStr}_${randomHex(6)}",
                order = idx,
                isDeleted = false,
                sourceFile = MasterFolderBridge.normalizeRelativePath(entry.relativePath),
                sourceWidth = meta.width,
                sourceHeight = meta.height,
                sourceSizeBytes = entry.sizeBytes,
                capturedOrigin = CaptureOrigin.IMPORT,
                rotationDegrees = meta.rotationDegrees,
            )
        }

        val exports = pdfFiles.map { entry ->
            ExportRecord(
                file = MasterFolderBridge.normalizeRelativePath(entry.relativePath),
                createdAt = formatEpochMs(entry.lastModifiedMs),
                profile = ExportProfile.CUSTOM,
                pageCount = pages.size,
                sizeBytes = entry.sizeBytes,
            )
        }

        val autoManifest = ProjectManifest(
            schemaVersion = 1,
            projectId = projectId,
            name = folderName.replace('_', ' '),
            createdAt = now,
            updatedAt = now,
            pages = pages,
            exports = exports,
        )
        writeManifestToDisk(masterUri, folderName, autoManifest)
        return autoManifest
    }

    private fun reconcileExternalSourceAdditions(
        masterUri: String,
        folderName: String,
        manifest: ProjectManifest,
    ): ProjectManifest {
        val knownSources = manifest.pages
            .mapNotNull { runCatching { MasterFolderBridge.normalizeRelativePath(it.sourceFile) }.getOrNull() }
            .toSet()

        val diskSources = masterFolderBridge
            .listFiles(masterUri, folderName, MasterFolderBridge.SOURCE_DIR, recursive = false)
            .filter { !it.isDirectory && isSupportedImageName(it.name) && !it.name.contains(".tmp") }
            .sortedBy { it.name.lowercase() }

        val untracked = diskSources.filter { entry ->
            MasterFolderBridge.normalizeRelativePath(entry.relativePath) !in knownSources
        }
        if (untracked.isEmpty()) return manifest

        var nextSeq = nextPageSequenceNumber(manifest)
        var nextOrder = (manifest.activePages().maxOfOrNull { it.order } ?: -1) + 1
        val addedPages = untracked.map { entry ->
            val norm = MasterFolderBridge.normalizeRelativePath(entry.relativePath)
            val readable = masterFolderBridge.resolveReadableFile(
                masterUri,
                manifest.projectId,
                folderName,
                norm,
            )
            val meta = readable?.let { ImageMetadataReader.read(it) } ?: ImageMetadata(0, 0, 0)
            val seqStr = (nextSeq++).toString().padStart(4, '0')
            PageEntry(
                pageId = "pg_${seqStr}_${randomHex(6)}",
                order = nextOrder++,
                isDeleted = false,
                sourceFile = norm,
                sourceWidth = meta.width,
                sourceHeight = meta.height,
                sourceSizeBytes = entry.sizeBytes,
                capturedOrigin = CaptureOrigin.IMPORT,
                rotationDegrees = meta.rotationDegrees,
            )
        }

        val updated = manifest.copy(
            updatedAt = nowIso(),
            pages = manifest.pages + addedPages,
        )
        writeManifestToDisk(masterUri, folderName, updated)
        return updated
    }

    private fun buildProjectSummary(
        masterUri: String,
        folderName: String,
        manifest: ProjectManifest,
    ): ProjectSummary {
        val sourceEntries = masterFolderBridge
            .listFiles(masterUri, folderName, MasterFolderBridge.SOURCE_DIR, recursive = false)
            .filter { !it.isDirectory && !it.name.contains(".tmp") }
        val sourcePathSet = sourceEntries
            .map { MasterFolderBridge.normalizeRelativePath(it.relativePath) }
            .toSet()

        var activeSourceCount = 0
        var deletedSourceCount = 0
        for (page in manifest.pages) {
            val norm = runCatching { MasterFolderBridge.normalizeRelativePath(page.sourceFile) }
                .getOrNull() ?: continue
            val exists = norm in sourcePathSet || masterFolderBridge.exists(masterUri, folderName, norm)
            if (exists) {
                if (!page.isDeleted) activeSourceCount++ else deletedSourceCount++
            }
        }
        val sourceCount = activeSourceCount + deletedSourceCount

        val processedEntries = masterFolderBridge
            .listFiles(masterUri, folderName, MasterFolderBridge.PROCESSED_DIR, recursive = false)
            .filter { !it.isDirectory && !it.name.contains(".tmp") }
        val processedCount = processedEntries.size

        val pdfEntries = masterFolderBridge
            .listFiles(masterUri, folderName, MasterFolderBridge.OUTPUT_DIR, recursive = false)
            .filter { !it.isDirectory && it.name.lowercase().endsWith(".pdf") }
        val pdfCount = pdfEntries.size

        val sourceBytes = masterFolderBridge.computeDirectoryBytes(masterUri, folderName, MasterFolderBridge.SOURCE_DIR)
        val processedBytes = masterFolderBridge.computeDirectoryBytes(masterUri, folderName, MasterFolderBridge.PROCESSED_DIR)
        val outputBytes = masterFolderBridge.computeDirectoryBytes(masterUri, folderName, MasterFolderBridge.OUTPUT_DIR)
        val manifestBytes = masterFolderBridge.fileSize(masterUri, folderName, MasterFolderBridge.MANIFEST_FILE)
        val rootSourceExtraBytes = manifest.pages
            .mapNotNull { runCatching { MasterFolderBridge.normalizeRelativePath(it.sourceFile) }.getOrNull() }
            .filter { !it.startsWith("${MasterFolderBridge.SOURCE_DIR}/") }
            .sumOf { masterFolderBridge.fileSize(masterUri, folderName, it) }

        val totalBytes = sourceBytes + rootSourceExtraBytes + processedBytes + outputBytes + manifestBytes

        val firstActive = manifest.activePages().firstOrNull()
        val thumbnailPath = firstActive?.let { page ->
            val processedThumb = page.processed.file?.let { procPath ->
                masterFolderBridge.resolveThumbnailRef(masterUri, manifest.projectId, folderName, procPath)
            }
            processedThumb ?: masterFolderBridge.resolveThumbnailRef(
                masterUri,
                manifest.projectId,
                folderName,
                page.sourceFile,
            )
        }

        return ProjectSummary(
            projectId = manifest.projectId,
            folderName = folderName,
            name = manifest.name,
            totalBytes = totalBytes,
            sourceCount = sourceCount,
            activeSourceCount = activeSourceCount,
            deletedSourceCount = deletedSourceCount,
            processedCount = processedCount,
            pdfCount = pdfCount,
            thumbnailPath = thumbnailPath,
            updatedAt = manifest.updatedAt,
            hostLease = manifest.hostLease,
        )
    }

    private fun reindexPages(
        manifest: ProjectManifest,
        pages: List<PageEntry>,
    ): ProjectManifest {
        val active = pages.filter { !it.isDeleted }
            .sortedBy { it.order }
            .mapIndexed { idx, p -> p.copy(order = idx) }
        val deleted = pages.filter { it.isDeleted }
            .sortedBy { it.order }
            .mapIndexed { idx, p -> p.copy(order = active.size + idx) }
        return manifest.copy(pages = active + deleted)
    }

    private fun copyUriToFile(uri: Uri, dest: File): Boolean {
        val input: InputStream = runCatching {
            if (uri.scheme.equals("file", ignoreCase = true)) {
                val file = runCatching { File(URI.create(uri.toString())) }
                    .getOrElse {
                        val p = uri.path.orEmpty()
                        val fixed = if (p.length >= 3 && p[0] == '/' && p[2] == ':') p.substring(1) else p
                        File(fixed)
                    }
                if (file.exists() && file.isFile) FileInputStream(file) else null
            } else {
                context.contentResolver.openInputStream(uri)
            }
        }.getOrNull() ?: return false

        return runCatching {
            input.use { src ->
                FileOutputStream(dest).use { dst ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = src.read(buf)
                        if (read < 0) break
                        if (read > 0) dst.write(buf, 0, read)
                    }
                    dst.flush()
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun resolveExtensionForUri(uri: Uri, copiedFile: File): String {
        // 1. Check MIME type from ContentResolver
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()?.lowercase()
        val fromMime = when (mime) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            "image/bmp", "image/x-ms-bmp" -> "bmp"
            else -> null
        }
        if (fromMime != null) return fromMime

        // 2. Check OpenableColumns.DISPLAY_NAME if content URI
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val displayName = runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()
            extractKnownImageExtension(displayName)?.let { return it }
        }

        // 3. Check URI path / lastPathSegment
        extractKnownImageExtension(uri.lastPathSegment)?.let { return it }

        // 4. Sniff file magic bytes
        ImageMetadataReader.sniffExtension(copiedFile)?.let { return it }

        return "jpg"
    }

    private fun extractKnownImageExtension(name: String?): String? {
        if (name.isNullOrBlank() || !name.contains('.')) return null
        val ext = name.substringAfterLast('.').lowercase()
        return when (ext) {
            "jpeg" -> "jpg"
            "jpg", "png", "webp", "heic", "heif", "bmp" -> ext
            else -> null
        }
    }

    private fun normalizeImageExtension(raw: String): String {
        val cleaned = raw.trim().trimStart('.').lowercase()
        return when (cleaned) {
            "", "jpeg" -> "jpg"
            else -> cleaned.replace(Regex("[^a-z0-9]"), "").ifBlank { "jpg" }
        }
    }

    private fun normalizePdfFileName(raw: String): String {
        val baseOnly = raw.replace('\\', '/').substringAfterLast('/')
        val withoutExt = baseOnly.removeSuffix(".pdf").removeSuffix(".PDF")
        val safe = MasterFolderBridge.sanitizeFileName(withoutExt)
        return "$safe.pdf"
    }

    private fun nextPageSequenceNumber(manifest: ProjectManifest): Int {
        var maxSeq = manifest.pages.size
        for (page in manifest.pages) {
            val match = PAGE_SEQ_REGEX.find(page.pageId)
            val seq = match?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (seq != null && seq > maxSeq) maxSeq = seq
        }
        return maxSeq + 1
    }

    private fun buildDesiredFolderName(displayName: String): String {
        val sanitized = MasterFolderBridge.sanitizeFolderName(displayName)
        return if (DATE_PREFIX_REGEX.containsMatchIn(sanitized)) {
            sanitized
        } else {
            "${LocalDate.now()}_$sanitized"
        }
    }

    private fun defaultProjectName(): String {
        val stamp = OffsetDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        return "Scan $stamp"
    }

    private fun isSupportedImageName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in SUPPORTED_IMAGE_EXTENSIONS
    }

    private fun generateProjectId(): String =
        "proj_${System.currentTimeMillis().toString(36)}_${randomHex(8)}"

    private fun randomHex(length: Int): String =
        UUID.randomUUID().toString().replace("-", "").take(length)

    private fun nowIso(): String =
        OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    private fun formatEpochMs(epochMs: Long): String {
        if (epochMs <= 0L) return nowIso()
        return Instant.ofEpochMilli(epochMs)
            .atZone(ZoneId.systemDefault())
            .toOffsetDateTime()
            .truncatedTo(ChronoUnit.SECONDS)
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }

    private fun parseTimestampEpoch(iso: String): Long {
        if (iso.isBlank()) return 0L
        return runCatching { OffsetDateTime.parse(iso).toInstant().toEpochMilli() }
            .getOrDefault(0L)
    }

    private data class StagedImport(
        val tempFile: File,
        val extension: String,
        val metadata: ImageMetadata,
    )

    @Serializable
    private data class CachedSummaryEntry(
        val manifestLastModifiedMs: Long,
        val manifestSizeBytes: Long,
        val projectId: String,
        val folderName: String,
        val name: String,
        val totalBytes: Long,
        val sourceCount: Int,
        val activeSourceCount: Int,
        val deletedSourceCount: Int,
        val processedCount: Int,
        val pdfCount: Int,
        val thumbnailPath: String? = null,
        val updatedAt: String,
        val localSourceFileCount: Int = -1,
        val localSourceBytes: Long = -1L,
        val localProcessedBytes: Long = -1L,
        val localOutputBytes: Long = -1L,
        val hostLease: HostLease? = null,
        val thumbnailSourceKey: String? = null,
    ) {
        fun toProjectSummary(): ProjectSummary = ProjectSummary(
            projectId = projectId,
            folderName = folderName,
            name = name,
            totalBytes = totalBytes,
            sourceCount = sourceCount,
            activeSourceCount = activeSourceCount,
            deletedSourceCount = deletedSourceCount,
            processedCount = processedCount,
            pdfCount = pdfCount,
            thumbnailPath = thumbnailPath,
            updatedAt = updatedAt,
            hostLease = hostLease,
        )

        companion object {
            fun fromSummary(
                manifestLastModifiedMs: Long,
                manifestSizeBytes: Long,
                summary: ProjectSummary,
                localSourceFileCount: Int = -1,
                localSourceBytes: Long = -1L,
                localProcessedBytes: Long = -1L,
                localOutputBytes: Long = -1L,
                thumbnailSourceKey: String? = null,
            ): CachedSummaryEntry = CachedSummaryEntry(
                manifestLastModifiedMs = manifestLastModifiedMs,
                manifestSizeBytes = manifestSizeBytes,
                projectId = summary.projectId,
                folderName = summary.folderName,
                name = summary.name,
                totalBytes = summary.totalBytes,
                sourceCount = summary.sourceCount,
                activeSourceCount = summary.activeSourceCount,
                deletedSourceCount = summary.deletedSourceCount,
                processedCount = summary.processedCount,
                pdfCount = summary.pdfCount,
                thumbnailPath = summary.thumbnailPath,
                updatedAt = summary.updatedAt,
                localSourceFileCount = localSourceFileCount,
                localSourceBytes = localSourceBytes,
                localProcessedBytes = localProcessedBytes,
                localOutputBytes = localOutputBytes,
                hostLease = summary.hostLease,
                thumbnailSourceKey = thumbnailSourceKey,
            )
        }
    }

    @Serializable
    private data class HomeSummaryIndex(
        val masterUri: String,
        val entries: Map<String, CachedSummaryEntry> = emptyMap(),
    )

    companion object {
        private const val MIME_JSON = "application/json"
        private const val MIME_PDF = "application/pdf"
        private val DATE_PREFIX_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}_")
        private val PAGE_SEQ_REGEX = Regex("^pg_(\\d+)")
        private val SUPPORTED_IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "bmp")
    }
}
