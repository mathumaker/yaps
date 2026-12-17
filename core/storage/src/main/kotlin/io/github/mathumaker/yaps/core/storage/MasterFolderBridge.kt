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
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.ByteArrayOutputStream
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class FolderFileEntry(
    val name: String,
    val relativePath: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val isDirectory: Boolean,
)

data class SafChildEntry(
    val documentId: String,
    val uri: Uri,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val lastModified: Long,
) {
    val isDirectory: Boolean get() = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
}

data class ProjectFolderEntry(
    val folderName: String,
    val safDocId: String? = null,
    val manifestLastModifiedMs: Long? = null,
    val manifestSizeBytes: Long? = null,
)

/**
 * Dual-backend bridge supporting both:
 * 1. Android Storage Access Framework (SAF) Tree URIs (`content://...`) on Internal Storage or SD Cards,
 *    backed by a fast local work-cache in `cacheDir/work/<projectId>/` for native C++ CV & Coil.
 * 2. Direct filesystem URIs / paths (`file://...` or `<externalFilesDir>/YAPS`) for instant
 *    local storage and zero-overhead JVM / Robolectric / emulator testing.
 */
class MasterFolderBridge(
    private val context: Context,
) {
    private val safDirCache = ConcurrentHashMap<String, DocumentFile>()
    private val safDocIdCache = ConcurrentHashMap<String, String>()
    private val safAtomicFileDocIdCache = ConcurrentHashMap<String, String>()
    private val freshWorkCacheMeta = ConcurrentHashMap<String, FreshWorkCacheEntry>()
    private val workCacheTrimLock = Any()
    private val estimatedWorkCacheBytes = AtomicLong(-1L)
    private val workCacheRoot: File
        get() = File(context.cacheDir, "work")
    private val localExportCacheRoot: File
        get() = File(context.filesDir, "export_cache")

    internal data class AtomicWriteStat(
        val bytesWritten: Long,
        val lastModifiedMs: Long,
    )

    private data class FreshWorkCacheEntry(
        val projectId: String,
        val sizeBytes: Long,
        val cacheLastModifiedMs: Long,
    )

    fun getDefaultLocalMasterFolder(): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, DEFAULT_MASTER_FOLDER_NAME)
    }

    fun ensureDefaultLocalMasterFolder(): File {
        return getDefaultLocalMasterFolder().apply { mkdirs() }
    }

    fun getDefaultLocalMasterFolderUri(): String {
        val dir = ensureDefaultLocalMasterFolder()
        return Uri.fromFile(dir).toString()
    }

    /**
     * Persists read/write SAF tree permissions when the user selects a folder via
     * `ACTION_OPEN_DOCUMENT_TREE`. Returns true for non-SAF (`file://`) URIs or when
     * persistable permission succeeded.
     */
    fun takePersistablePermission(uri: Uri): Boolean {
        if (!isSafUri(uri.toString())) return true
        return runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(uri, flags)
            true
        }.getOrElse {
            // Even if the provider doesn't support persistable grants (e.g., synthetic test URI),
            // verify whether we can still access the tree right now.
            isAccessible(uri.toString())
        }
    }

    fun hasPersistedPermission(uri: Uri): Boolean {
        if (!isSafUri(uri.toString())) return true
        return runCatching {
            context.contentResolver.persistedUriPermissions.any { perm ->
                perm.uri == uri && perm.isReadPermission && perm.isWritePermission
            }
        }.getOrDefault(false)
    }

    fun formatDisplayPath(uri: Uri, usbLabel: String? = null): String {
        val raw = uri.toString()
        if (isSafUri(raw)) {
            return runCatching {
                val docId = DocumentsContract.getTreeDocumentId(uri)
                val colonIdx = docId.indexOf(':')
                if (colonIdx > 0) {
                    val volume = docId.substring(0, colonIdx)
                    val subPath = docId.substring(colonIdx + 1)
                        .split('/')
                        .filter { it.isNotBlank() }
                        .joinToString(" / ")
                    val volumeLabel = when {
                        !usbLabel.isNullOrBlank() -> usbLabel
                        volume.equals("primary", ignoreCase = true) -> "Internal"
                        else -> "SD Card ($volume)"
                    }
                    if (subPath.isBlank()) volumeLabel else "$volumeLabel / $subPath"
                } else {
                    usbLabel?.takeIf { it.isNotBlank() } ?: docId
                }
            }.getOrElse {
                usbLabel?.takeIf { it.isNotBlank() } ?: (uri.lastPathSegment ?: raw)
            }
        }

        val file = resolveLocalDirectory(raw)
        return if (file != null) {
            val defaultDir = getDefaultLocalMasterFolder()
            if (file.absolutePath == defaultDir.absolutePath) {
                "Internal / $DEFAULT_MASTER_FOLDER_NAME"
            } else {
                file.absolutePath
            }
        } else {
            raw
        }
    }

    fun extractVolumeUuid(uriString: String?): String? {
        if (uriString.isNullOrBlank()) return null
        if (isSafUri(uriString)) {
            return runCatching {
                val uri = Uri.parse(uriString)
                if (uri.authority != EXTERNAL_STORAGE_AUTHORITY) return@runCatching null
                val docId = DocumentsContract.getTreeDocumentId(uri)
                val colonIdx = docId.indexOf(':')
                if (colonIdx <= 0) return@runCatching null
                val vol = docId.substring(0, colonIdx)
                if (vol.isBlank() || vol.equals("primary", ignoreCase = true)) null else vol
            }.getOrNull()
        }
        val path = resolveLocalDirectory(uriString)?.absolutePath?.replace('\\', '/') ?: return null
        if (!path.startsWith("/storage/")) return null
        val vol = path.removePrefix("/storage/").substringBefore('/')
        return if (vol.isBlank() || vol.equals("emulated", ignoreCase = true) || vol.equals("self", ignoreCase = true)) {
            null
        } else {
            vol
        }
    }

    fun isAccessible(masterUri: String?): Boolean {
        if (masterUri.isNullOrBlank()) return false
        return if (isSafUri(masterUri)) {
            isSafAccessible(Uri.parse(masterUri))
        } else {
            val dir = resolveLocalDirectory(masterUri) ?: return false
            dir.exists() && dir.isDirectory && dir.canRead() && dir.canWrite()
        }
    }

    fun getAvailableSpaceBytes(masterUri: String?): Long? {
        if (masterUri.isNullOrBlank()) return null
        return runCatching {
            if (isSafUri(masterUri)) {
                val treeUri = Uri.parse(masterUri)
                val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                val vol = treeDocId?.substringBefore(':', "")?.takeIf { it.isNotBlank() }

                if (treeUri.authority == EXTERNAL_STORAGE_AUTHORITY && vol != null) {
                    if (vol.equals("primary", ignoreCase = true)) {
                        @Suppress("DEPRECATION")
                        val extDir = Environment.getExternalStorageDirectory()
                        val bytes = statFsAvailableIfValid(extDir)
                        if (bytes != null) return@runCatching bytes
                    } else {
                        val storageDir = File("/storage/$vol")
                        if (storageDir.exists()) {
                            val bytes = statFsAvailableIfValid(storageDir)
                            if (bytes != null) return@runCatching bytes
                        }
                    }
                }

                // Try DocumentsContract root COLUMN_AVAILABLE_BYTES before falling back to app externalFilesDir
                treeUri.authority?.let { authority ->
                    val rootsUri = DocumentsContract.buildRootsUri(authority)
                    val rootAvail = runCatching {
                        context.contentResolver.query(
                            rootsUri,
                            arrayOf(
                                DocumentsContract.Root.COLUMN_ROOT_ID,
                                DocumentsContract.Root.COLUMN_DOCUMENT_ID,
                                DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
                            ),
                            null,
                            null,
                            null,
                        )?.use { cursor ->
                            val idIdx = cursor.getColumnIndex(DocumentsContract.Root.COLUMN_ROOT_ID)
                            val docIdx = cursor.getColumnIndex(DocumentsContract.Root.COLUMN_DOCUMENT_ID)
                            val availIdx = cursor.getColumnIndex(DocumentsContract.Root.COLUMN_AVAILABLE_BYTES)
                            if (availIdx < 0) return@use null
                            var fallbackAvail: Long? = null
                            while (cursor.moveToNext()) {
                                if (cursor.isNull(availIdx)) continue
                                val avail = cursor.getLong(availIdx)
                                if (avail < 0L) continue
                                val rootId = if (idIdx >= 0 && !cursor.isNull(idIdx)) cursor.getString(idIdx) else null
                                val rootDocId = if (docIdx >= 0 && !cursor.isNull(docIdx)) cursor.getString(docIdx) else null
                                if (vol != null && (vol.equals(rootId, ignoreCase = true) ||
                                        (rootDocId != null && rootDocId.startsWith("$vol:", ignoreCase = true)))
                                ) {
                                    return@use avail
                                }
                                if (fallbackAvail == null) fallbackAvail = avail
                            }
                            if (vol == null) fallbackAvail else null
                        }
                    }.getOrNull()
                    if (rootAvail != null && rootAvail >= 0L) return@runCatching rootAvail
                }

                val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
                statFsAvailableIfValid(baseDir) ?: baseDir.usableSpace.takeIf { it > 0L }
            } else {
                val dir = resolveLocalDirectory(masterUri) ?: return null
                if (!dir.exists()) return null
                dir.usableSpace.takeIf { it > 0L } ?: statFsAvailableIfValid(dir)
            }
        }.getOrNull()
    }

    private fun statFsAvailableIfValid(dir: File): Long? {
        return runCatching {
            val st = StatFs(dir.absolutePath)
            if (st.totalBytes > 0L) st.availableBytes else null
        }.getOrNull()
    }

    fun clearCaches() {
        safDirCache.clear()
        safDocIdCache.clear()
        safAtomicFileDocIdCache.clear()
        freshWorkCacheMeta.clear()
    }

    /**
     * Fast single-IPC DocumentsContract child listing for a SAF parent document.
     * Returns `null` if the provider does not support child cursor queries or throws.
     */
    fun querySafChildren(treeUri: Uri, parentDocId: String): List<SafChildEntry>? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        return runCatching {
            context.contentResolver.query(
                childrenUri,
                SAF_CHILD_PROJECTION,
                null,
                null,
                null,
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                if (idIdx < 0 || nameIdx < 0) return@use null

                val out = ArrayList<SafChildEntry>(cursor.count.coerceAtLeast(0))
                while (cursor.moveToNext()) {
                    if (cursor.isNull(idIdx) || cursor.isNull(nameIdx)) continue
                    val docId = cursor.getString(idIdx) ?: continue
                    val name = cursor.getString(nameIdx) ?: continue
                    val mime = if (mimeIdx >= 0 && !cursor.isNull(mimeIdx)) cursor.getString(mimeIdx).orEmpty() else ""
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx).coerceAtLeast(0L) else 0L
                    val mod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx).coerceAtLeast(0L) else 0L
                    out.add(
                        SafChildEntry(
                            documentId = docId,
                            uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                            name = name,
                            mimeType = mime,
                            sizeBytes = size,
                            lastModified = mod,
                        ),
                    )
                }
                out
            }
        }.getOrNull()
    }

    fun queryManifestChild(treeUri: Uri, folderDocId: String): SafChildEntry? {
        return querySafChildren(treeUri, folderDocId)?.firstOrNull { it.name == MANIFEST_FILE }
    }

    /**
     * Single-IPC lookup of `project.json` AND `.yaps_copy_in_progress` inside a SAF folder.
     * Returns `(manifestChild, hasCopyInProgressMarker)`.
     */
    fun queryManifestAndCopyMarker(treeUri: Uri, folderDocId: String): Pair<SafChildEntry?, Boolean> {
        val children = querySafChildren(treeUri, folderDocId) ?: return null to false
        var manifestChild: SafChildEntry? = null
        var copyInProgress = false
        for (child in children) {
            if (child.name == MANIFEST_FILE) {
                manifestChild = child
            } else if (child.name == COPY_IN_PROGRESS_MARKER) {
                copyInProgress = true
            }
        }
        return manifestChild to copyInProgress
    }

    fun readSafFileByDocId(treeUri: Uri, docId: String): ByteArray? {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return runCatching {
            context.contentResolver.openInputStream(docUri)?.use { input ->
                val buffer = ByteArrayOutputStream()
                copyStream(input, buffer)
                buffer.toByteArray()
            }
        }.getOrNull()
    }

    fun listProjectFolderEntries(masterUri: String): List<ProjectFolderEntry> {
        if (isSafUri(masterUri)) {
            val treeUri = Uri.parse(masterUri)
            val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            if (rootDocId != null) {
                val children = querySafChildren(treeUri, rootDocId)
                if (children != null) {
                    val entries = ArrayList<ProjectFolderEntry>(children.size)
                    for (child in children) {
                        if (child.isDirectory && child.name.isNotBlank() && !child.name.startsWith(".")) {
                            safDocIdCache[safCacheKey(masterUri, child.name, "")] = child.documentId
                            entries.add(ProjectFolderEntry(folderName = child.name, safDocId = child.documentId))
                        }
                    }
                    entries.sortBy { it.folderName }
                    return entries
                }
            }
            val root = getSafRoot(masterUri) ?: return emptyList()
            return runCatching {
                root.listFiles()
                    .filter { doc ->
                        doc.isDirectory &&
                            !doc.name.isNullOrBlank() &&
                            !doc.name!!.startsWith(".")
                    }
                    .mapNotNull { doc ->
                        val name = doc.name ?: return@mapNotNull null
                        val docId = runCatching { DocumentsContract.getDocumentId(doc.uri) }.getOrNull()
                        if (docId != null) safDocIdCache[safCacheKey(masterUri, name, "")] = docId
                        ProjectFolderEntry(folderName = name, safDocId = docId)
                    }
                    .sortedBy { it.folderName }
            }.getOrDefault(emptyList())
        }

        val rootDir = resolveLocalDirectory(masterUri) ?: return emptyList()
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        return rootDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") && !File(it, COPY_IN_PROGRESS_MARKER).exists() }
            ?.map { dir ->
                val manifestFile = File(dir, MANIFEST_FILE)
                val hasManifest = manifestFile.exists() && manifestFile.isFile
                ProjectFolderEntry(
                    folderName = dir.name,
                    safDocId = null,
                    manifestLastModifiedMs = if (hasManifest) manifestFile.lastModified() else null,
                    manifestSizeBytes = if (hasManifest) manifestFile.length() else null,
                )
            }
            ?.sortedBy { it.folderName }
            .orEmpty()
    }

    fun listProjectFolders(masterUri: String): List<String> {
        return listProjectFolderEntries(masterUri).map { it.folderName }
    }

    fun createProjectFolder(masterUri: String, desiredName: String): String {
        val baseName = sanitizeFolderName(desiredName)
        if (isSafUri(masterUri)) {
            val root = requireSafRoot(masterUri)
            val existingNames = listProjectFolders(masterUri).map { it.lowercase() }.toSet()
            val uniqueName = makeUniqueName(baseName, existingNames)
            val projectDir = root.createDirectory(uniqueName)
                ?: throw IOException("Unable to create SAF project folder: $uniqueName")
            safDirCache[safCacheKey(masterUri, uniqueName, "")] = projectDir
            runCatching { DocumentsContract.getDocumentId(projectDir.uri) }.getOrNull()?.let { docId ->
                safDocIdCache[safCacheKey(masterUri, uniqueName, "")] = docId
            }
            ensureProjectSubdirs(masterUri, uniqueName)
            return uniqueName
        }

        val rootDir = requireLocalRoot(masterUri)
        val existingNames = rootDir.listFiles()?.map { it.name.lowercase() }?.toSet().orEmpty()
        val uniqueName = makeUniqueName(baseName, existingNames)
        val projectDir = File(rootDir, uniqueName)
        if (!projectDir.mkdirs() && !projectDir.isDirectory) {
            throw IOException("Unable to create project folder: ${projectDir.absolutePath}")
        }
        ensureProjectSubdirs(masterUri, uniqueName)
        return uniqueName
    }

    fun ensureProjectSubdirs(masterUri: String, folderName: String) {
        val subdirs = listOf(SOURCE_DIR, PROCESSED_DIR, MASKS_DIR, OUTPUT_DIR, EXPORT_CACHE_DIR)
        if (isSafUri(masterUri)) {
            for (sub in subdirs) {
                resolveSafDirectory(masterUri, folderName, sub, createIfMissing = true)
            }
            return
        }

        val projectDir = resolveLocalProjectDir(masterUri, folderName)
        for (sub in subdirs) {
            File(projectDir, sub).mkdirs()
        }
    }

    fun renameProjectFolder(
        masterUri: String,
        oldFolderName: String,
        newDesiredName: String,
    ): String {
        val sanitized = sanitizeFolderName(newDesiredName)
        if (sanitized == oldFolderName) return oldFolderName

        if (isSafUri(masterUri)) {
            val existing = listProjectFolders(masterUri)
                .filter { !it.equals(oldFolderName, ignoreCase = true) }
                .map { it.lowercase() }
                .toSet()
            val targetName = makeUniqueName(sanitized, existing)
            val oldDir = resolveSafDirectory(masterUri, oldFolderName, "", createIfMissing = false)
                ?: throw IOException("Project folder not found: $oldFolderName")
            if (!oldDir.renameTo(targetName)) {
                throw IOException("Failed to rename SAF project folder $oldFolderName to $targetName")
            }
            invalidateSafCachePrefix(masterUri, oldFolderName)
            invalidateSafCachePrefix(masterUri, targetName)
            return targetName
        }

        val rootDir = requireLocalRoot(masterUri)
        val oldDir = File(rootDir, oldFolderName)
        if (!oldDir.exists() || !oldDir.isDirectory) {
            throw IOException("Project folder not found: ${oldDir.absolutePath}")
        }
        val existing = rootDir.listFiles()
            ?.filter { !it.name.equals(oldFolderName, ignoreCase = true) }
            ?.map { it.name.lowercase() }
            ?.toSet()
            .orEmpty()
        val targetName = makeUniqueName(sanitized, existing)
        val newDir = File(rootDir, targetName)
        try {
            Files.move(oldDir.toPath(), newDir.toPath())
        } catch (_: IOException) {
            if (!oldDir.renameTo(newDir)) {
                throw IOException("Failed to rename ${oldDir.absolutePath} to ${newDir.absolutePath}")
            }
        }
        return targetName
    }

    fun duplicateProjectFolder(
        masterUri: String,
        sourceFolderName: String,
        newDesiredName: String,
    ): String {
        val targetFolderName = createProjectFolder(masterUri, newDesiredName)
        if (isSafUri(masterUri)) {
            val sourceDir = resolveSafDirectory(masterUri, sourceFolderName, "", createIfMissing = false)
                ?: throw IOException("Source project folder not found: $sourceFolderName")
            val targetDir = resolveSafDirectory(masterUri, targetFolderName, "", createIfMissing = true)
                ?: throw IOException("Target project folder not created: $targetFolderName")
            copySafDirectoryRecursive(sourceDir, targetDir)
            ensureProjectSubdirs(masterUri, targetFolderName)
            return targetFolderName
        }

        val rootDir = requireLocalRoot(masterUri)
        val sourceDir = File(rootDir, sourceFolderName)
        val targetDir = File(rootDir, targetFolderName)
        if (!sourceDir.exists() || !sourceDir.isDirectory) {
            throw IOException("Source project folder not found: ${sourceDir.absolutePath}")
        }
        copyLocalDirectoryRecursive(sourceDir, targetDir)
        ensureProjectSubdirs(masterUri, targetFolderName)
        return targetFolderName
    }

    fun deleteProjectFolder(masterUri: String, folderName: String): Boolean {
        if (isSafUri(masterUri)) {
            val dir = resolveSafDirectory(masterUri, folderName, "", createIfMissing = false)
                ?: return false
            val deleted = runCatching { dir.delete() }.getOrDefault(false)
            invalidateSafCachePrefix(masterUri, folderName)
            return deleted
        }

        val projectDir = resolveLocalProjectDirOrNull(masterUri, folderName) ?: return false
        if (!projectDir.exists()) return false
        return projectDir.deleteRecursively()
    }

    fun readBytes(
        masterUri: String,
        folderName: String,
        relativePath: String,
        allowTmpRecovery: Boolean = false,
    ): ByteArray? {
        val normalized = normalizeRelativePath(relativePath)
        val primary = readBytesDirect(masterUri, folderName, normalized)
        if (primary != null && primary.isNotEmpty()) return primary
        if (allowTmpRecovery) {
            val backup = readBytesDirect(masterUri, folderName, "$normalized.tmp")
            if (backup != null && backup.isNotEmpty()) return backup
        }
        return primary
    }

    fun readText(
        masterUri: String,
        folderName: String,
        relativePath: String,
        allowTmpRecovery: Boolean = false,
    ): String? {
        return readBytes(masterUri, folderName, relativePath, allowTmpRecovery)
            ?.toString(Charsets.UTF_8)
    }

    fun writeBytesAtomic(
        masterUri: String,
        folderName: String,
        relativePath: String,
        mimeType: String,
        bytes: ByteArray,
    ): Long {
        return writeBytesAtomicWithStat(masterUri, folderName, relativePath, mimeType, bytes).bytesWritten
    }

    internal fun writeBytesAtomicWithStat(
        masterUri: String,
        folderName: String,
        relativePath: String,
        mimeType: String,
        bytes: ByteArray,
    ): AtomicWriteStat {
        val normalized = normalizeRelativePath(relativePath)
        if (isSafUri(masterUri)) {
            return writeSafBytesAtomic(masterUri, folderName, normalized, mimeType, bytes)
        }

        val projectDir = resolveLocalProjectDir(masterUri, folderName)
        val targetFile = File(projectDir, normalized)
        val parentDir = targetFile.parentFile ?: projectDir
        parentDir.mkdirs()

        val tempFile = File(parentDir, "${targetFile.name}.tmp.${shortRandomId()}")
        try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            moveFileAtomic(tempFile, targetFile)
            return AtomicWriteStat(
                bytesWritten = bytes.size.toLong(),
                lastModifiedMs = targetFile.lastModified().coerceAtLeast(0L),
            )
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    fun writeFile(
        masterUri: String,
        projectId: String?,
        folderName: String,
        relativePath: String,
        mimeType: String,
        sourceFile: File,
        assumeNewFile: Boolean = false,
    ): Long {
        val normalized = normalizeRelativePath(relativePath)
        if (!sourceFile.exists() || !sourceFile.isFile) {
            throw IOException("Source file does not exist: ${sourceFile.absolutePath}")
        }

        if (isSafUri(masterUri)) {
            val (parentPath, fileName) = splitParentAndName(normalized)
            val targetUri = createOrResolveSafWriteUri(
                masterUri = masterUri,
                folderName = folderName,
                parentPath = parentPath,
                fileName = fileName,
                normalized = normalized,
                mimeType = mimeType,
                assumeNewFile = assumeNewFile,
            )
            val bytesWritten = openSafOutputStream(targetUri).use { out ->
                FileInputStream(sourceFile).use { input ->
                    copyStream(input, out)
                }
            }
            if (projectId != null) {
                val cached = workCacheFileFor(masterUri, projectId, normalized)
                runCatching {
                    cached.parentFile?.mkdirs()
                    val tmp = File(cached.parentFile, "${cached.name}.tmp.${shortRandomId()}")
                    FileInputStream(sourceFile).use { input ->
                        FileOutputStream(tmp).use { out -> copyStream(input, out) }
                    }
                    moveFileAtomic(tmp, cached)
                    if (!cached.exists() || !cached.isFile || cached.length() <= 0L) {
                        cached.delete()
                        freshWorkCacheMeta.remove(workCacheMetaKey(masterUri, folderName, projectId, normalized))
                    } else {
                        freshWorkCacheMeta[workCacheMetaKey(masterUri, folderName, projectId, normalized)] =
                            FreshWorkCacheEntry(
                                projectId = projectId,
                                sizeBytes = bytesWritten,
                                cacheLastModifiedMs = cached.lastModified(),
                            )
                        addEstimatedWorkCacheBytes(bytesWritten)
                    }
                }
            } else {
                invalidateWorkCacheMetaForPath(masterUri, folderName, normalized)
            }
            return bytesWritten
        }

        val projectDir = resolveLocalProjectDir(masterUri, folderName)
        val targetFile = File(projectDir, normalized)
        val parentDir = targetFile.parentFile ?: projectDir
        parentDir.mkdirs()

        val tempFile = File(parentDir, "${targetFile.name}.tmp.${shortRandomId()}")
        try {
            val bytesWritten = FileOutputStream(tempFile).use { fos ->
                FileInputStream(sourceFile).use { input ->
                    val written = copyStream(input, fos)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                    written
                }
            }
            moveFileAtomic(tempFile, targetFile)
            return bytesWritten
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    fun openInputStream(
        masterUri: String,
        folderName: String,
        relativePath: String,
    ): InputStream? {
        val normalized = normalizeRelativePath(relativePath)
        if (isSafUri(masterUri)) {
            return when (val res = findSafChildEntryFast(masterUri, folderName, normalized)) {
                is SafLookupResult.Found -> {
                    if (res.entry.isDirectory) null
                    else runCatching { context.contentResolver.openInputStream(res.entry.uri) }.getOrNull()
                }
                SafLookupResult.NotFound -> null
                SafLookupResult.Unsupported -> {
                    val doc = findSafFile(masterUri, folderName, normalized) ?: return null
                    runCatching { context.contentResolver.openInputStream(doc.uri) }.getOrNull()
                }
            }
        }

        val file = File(resolveLocalProjectDir(masterUri, folderName), normalized)
        return if (file.exists() && file.isFile) FileInputStream(file) else null
    }

    /**
     * Calls [block] with an input stream for each of [relativePaths] (null when missing) in order.
     * On SAF each directory is listed ONCE and files are opened by their document URI, instead of
     * one directory listing per file ([openInputStream]): the check of 92 staged files after a PC
     * Link send took ~24 s on an SD card that way.
     */
    fun openEach(
        masterUri: String,
        folderName: String,
        relativePaths: List<String>,
        block: (relativePath: String, input: InputStream?) -> Unit,
    ) {
        if (!isSafUri(masterUri)) {
            val dir = resolveLocalProjectDir(masterUri, folderName)
            for (rel in relativePaths) {
                val f = File(dir, normalizeRelativePath(rel))
                block(rel, if (f.isFile) FileInputStream(f) else null)
            }
            return
        }
        val treeUri = Uri.parse(masterUri)
        val listings = HashMap<String, Map<String, SafChildEntry>?>()
        for (rel in relativePaths) {
            val (parent, name) = splitParentAndName(normalizeRelativePath(rel))
            val children = listings.getOrPut(parent) {
                when (val dir = resolveSafDocIdFast(masterUri, folderName, parent)) {
                    is SafDirLookupResult.Found -> querySafChildren(treeUri, dir.docId)?.associateBy { it.name }
                    else -> null
                }
            }
            val input = if (children == null) {
                // Provider without fast queries: the per-file path.
                openInputStream(masterUri, folderName, rel)
            } else {
                children[name]?.takeIf { !it.isDirectory }?.let { entry ->
                    runCatching { context.contentResolver.openInputStream(entry.uri) }.getOrNull()
                }
            }
            block(rel, input)
        }
    }

    fun openOutputStream(
        masterUri: String,
        folderName: String,
        relativePath: String,
        mimeType: String,
    ): OutputStream {
        val normalized = normalizeRelativePath(relativePath)
        if (isSafUri(masterUri)) {
            val (parentPath, fileName) = splitParentAndName(normalized)
            val parentDir = resolveSafDirectory(masterUri, folderName, parentPath, createIfMissing = true)
                ?: throw IOException("Unable to create SAF parent dir: $folderName/$parentPath")
            val doc = parentDir.findFile(fileName)
                ?: parentDir.createFile(mimeType, fileName)
                ?: throw IOException("Unable to create SAF file: $folderName/$normalized")
            return openSafOutputStream(doc.uri)
        }

        val projectDir = resolveLocalProjectDir(masterUri, folderName)
        val targetFile = File(projectDir, normalized)
        targetFile.parentFile?.mkdirs()
        return FileOutputStream(targetFile)
    }

    fun deleteFile(
        masterUri: String,
        projectId: String?,
        folderName: String,
        relativePath: String,
    ): Long {
        val normalized = normalizeRelativePath(relativePath)
        if (projectId != null) {
            freshWorkCacheMeta.remove(workCacheMetaKey(masterUri, folderName, projectId, normalized))
            runCatching {
                val cacheFile = workCacheFileFor(masterUri, projectId, normalized)
                if (cacheFile.exists()) {
                    val len = cacheFile.length()
                    if (cacheFile.delete()) {
                        addEstimatedWorkCacheBytes(-len)
                    }
                }
            }
        } else {
            invalidateWorkCacheMetaForPath(masterUri, folderName, normalized)
        }
        safAtomicFileDocIdCache.remove(safCacheKey(masterUri, folderName, normalized))

        if (isSafUri(masterUri)) {
            val doc = findSafFile(masterUri, folderName, normalized) ?: return 0L
            val size = doc.length().coerceAtLeast(0L)
            return if (runCatching { doc.delete() }.getOrDefault(false)) size else 0L
        }

        val file = File(resolveLocalProjectDir(masterUri, folderName), normalized)
        if (!file.exists() || !file.isFile) return 0L
        val size = file.length().coerceAtLeast(0L)
        return if (file.delete()) size else 0L
    }

    fun deleteDirectory(
        masterUri: String,
        folderName: String,
        relativeDir: String,
    ): Long {
        val normalized = normalizeRelativePath(relativeDir)
        if (isSafUri(masterUri)) {
            val dir = resolveSafDirectory(masterUri, folderName, normalized, createIfMissing = false)
                ?: return 0L
            val bytes = computeSafDocumentBytes(dir)
            runCatching { dir.delete() }
            invalidateSafCachePrefix(masterUri, folderName)
            return bytes
        }

        val dir = File(resolveLocalProjectDir(masterUri, folderName), normalized)
        if (!dir.exists()) return 0L
        val bytes = computeLocalBytes(dir)
        dir.deleteRecursively()
        return bytes
    }

    fun exists(masterUri: String, folderName: String, relativePath: String): Boolean {
        val normalized = normalizeRelativePath(relativePath)
        if (isSafUri(masterUri)) {
            return when (findSafChildEntryFast(masterUri, folderName, normalized)) {
                is SafLookupResult.Found -> true
                SafLookupResult.NotFound -> false
                SafLookupResult.Unsupported -> {
                    val doc = findSafFile(masterUri, folderName, normalized)
                    doc != null && doc.exists()
                }
            }
        }
        return File(resolveLocalProjectDir(masterUri, folderName), normalized).exists()
    }

    fun fileSize(masterUri: String, folderName: String, relativePath: String): Long {
        val normalized = normalizeRelativePath(relativePath)
        if (isSafUri(masterUri)) {
            return when (val res = findSafChildEntryFast(masterUri, folderName, normalized)) {
                is SafLookupResult.Found -> if (res.entry.isDirectory) 0L else res.entry.sizeBytes
                SafLookupResult.NotFound -> 0L
                SafLookupResult.Unsupported -> {
                    val doc = findSafFile(masterUri, folderName, normalized) ?: return 0L
                    if (doc.isFile) doc.length().coerceAtLeast(0L) else 0L
                }
            }
        }
        val file = File(resolveLocalProjectDir(masterUri, folderName), normalized)
        return if (file.exists() && file.isFile) file.length().coerceAtLeast(0L) else 0L
    }

    fun listFiles(
        masterUri: String,
        folderName: String,
        relativeDir: String = "",
        recursive: Boolean = false,
    ): List<FolderFileEntry> {
        val normalizedDir = if (relativeDir.isBlank()) "" else normalizeRelativePath(relativeDir)
        if (isSafUri(masterUri)) {
            val treeUri = Uri.parse(masterUri)
            when (val dirRes = resolveSafDocIdFast(masterUri, folderName, normalizedDir)) {
                SafDirLookupResult.NotFound -> return emptyList()
                is SafDirLookupResult.Found -> {
                    val out = mutableListOf<FolderFileEntry>()
                    if (collectSafEntriesFast(masterUri, folderName, normalizedDir, treeUri, dirRes.docId, normalizedDir, recursive, out)) {
                        return out
                    }
                    // Cached docId may have been deleted externally; evict and try once more
                    invalidateSafCachePrefix(masterUri, folderName)
                    val retryRes = resolveSafDocIdFast(masterUri, folderName, normalizedDir)
                    if (retryRes is SafDirLookupResult.Found) {
                        out.clear()
                        if (collectSafEntriesFast(masterUri, folderName, normalizedDir, treeUri, retryRes.docId, normalizedDir, recursive, out)) {
                            return out
                        }
                    } else if (retryRes is SafDirLookupResult.NotFound) {
                        return emptyList()
                    }
                }
                SafDirLookupResult.Unsupported -> Unit
            }

            val dir = resolveSafDirectory(masterUri, folderName, normalizedDir, createIfMissing = false)
                ?: return emptyList()
            val out = mutableListOf<FolderFileEntry>()
            collectSafEntries(dir, normalizedDir, recursive, out)
            return out
        }

        val projectDir = resolveLocalProjectDir(masterUri, folderName)
        val targetDir = if (normalizedDir.isEmpty()) projectDir else File(projectDir, normalizedDir)
        if (!targetDir.exists() || !targetDir.isDirectory) return emptyList()
        val out = mutableListOf<FolderFileEntry>()
        collectLocalEntries(targetDir, normalizedDir, recursive, out)
        return out
    }

    fun computeDirectoryBytes(
        masterUri: String,
        folderName: String,
        relativeDir: String = "",
    ): Long {
        val normalizedDir = if (relativeDir.isBlank()) "" else normalizeRelativePath(relativeDir)
        if (isSafUri(masterUri)) {
            val treeUri = Uri.parse(masterUri)
            when (val dirRes = resolveSafDocIdFast(masterUri, folderName, normalizedDir)) {
                SafDirLookupResult.NotFound -> return 0L
                is SafDirLookupResult.Found -> {
                    val fastTotal = computeSafDocBytesFast(treeUri, dirRes.docId)
                    if (fastTotal >= 0L) return fastTotal
                }
                SafDirLookupResult.Unsupported -> Unit
            }
            val dir = resolveSafDirectory(masterUri, folderName, normalizedDir, createIfMissing = false)
                ?: return 0L
            return computeSafDocumentBytes(dir)
        }
        val projectDir = resolveLocalProjectDir(masterUri, folderName)
        val target = if (normalizedDir.isEmpty()) projectDir else File(projectDir, normalizedDir)
        return computeLocalBytes(target)
    }

    /**
     * Fast Local Work-Cache Bridge:
     * - For File backend: returns the canonical `File` directly with zero copy.
     * - For SAF backend: synchronizes a cached copy into `cacheDir/work/<projectId>/<relativePath>`
     *   so native C++ CV pipelines and Coil read at full local filesystem speed.
     */
    fun resolveReadableFile(
        masterUri: String,
        projectId: String,
        folderName: String,
        relativePath: String,
    ): File? {
        val normalized = normalizeRelativePath(relativePath)
        if (!isSafUri(masterUri)) {
            val file = File(resolveLocalProjectDir(masterUri, folderName), normalized)
            return if (file.exists() && file.isFile && file.length() > 0L) file else null
        }

        val metaKey = workCacheMetaKey(masterUri, folderName, projectId, normalized)
        freshWorkCacheMeta[metaKey]?.let { meta ->
            val cacheFile = workCacheFileFor(masterUri, projectId, normalized)
            if (cacheFile.exists() &&
                cacheFile.isFile &&
                meta.sizeBytes > 0L &&
                cacheFile.length() == meta.sizeBytes &&
                cacheFile.lastModified() == meta.cacheLastModifiedMs
            ) {
                return cacheFile
            }
            freshWorkCacheMeta.remove(metaKey)
        }

        val docUri: Uri
        val docSize: Long
        val docMod: Long
        when (val res = findSafChildEntryFast(masterUri, folderName, normalized)) {
            is SafLookupResult.Found -> {
                if (res.entry.isDirectory) {
                    workCacheFileFor(masterUri, projectId, normalized).let { if (it.exists()) it.delete() }
                    return null
                }
                docUri = res.entry.uri
                docSize = res.entry.sizeBytes
                docMod = res.entry.lastModified
            }
            SafLookupResult.NotFound -> {
                workCacheFileFor(masterUri, projectId, normalized).let { if (it.exists()) it.delete() }
                return null
            }
            SafLookupResult.Unsupported -> {
                val doc = findSafFile(masterUri, folderName, normalized)
                if (doc == null || !doc.exists() || !doc.isFile) {
                    workCacheFileFor(masterUri, projectId, normalized).let { if (it.exists()) it.delete() }
                    return null
                }
                docUri = doc.uri
                docSize = doc.length()
                docMod = doc.lastModified()
            }
        }

        val cacheFile = workCacheFileFor(masterUri, projectId, normalized)
        if (cacheFile.exists() &&
            cacheFile.isFile &&
            cacheFile.length() > 0L &&
            docSize > 0L &&
            cacheFile.length() == docSize &&
            (docMod <= 0L || cacheFile.lastModified() >= docMod)
        ) {
            return cacheFile
        }

        cacheFile.parentFile?.mkdirs()
        val tempFile = File(cacheFile.parentFile, "${cacheFile.name}.tmp.${shortRandomId()}")
        return try {
            context.contentResolver.openInputStream(docUri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    copyStream(input, output)
                    output.flush()
                }
            } ?: run {
                tempFile.delete()
                return null
            }
            moveFileAtomic(tempFile, cacheFile)
            if (!cacheFile.exists() || !cacheFile.isFile || cacheFile.length() <= 0L) {
                cacheFile.delete()
                return null
            }
            if (docMod > 0L) {
                cacheFile.setLastModified(docMod)
            }
            val finalLen = cacheFile.length()
            addEstimatedWorkCacheBytes(finalLen)
            trimWorkCacheIfNeeded(keepFile = cacheFile)
            cacheFile
        } catch (_: Throwable) {
            tempFile.delete()
            null
        }
    }

    /**
     * Lightweight thumbnail path/URI resolver for project listing without forcing a full-res copy
     * on SAF trees. Returns an absolute file path for File backend (or existing SAF work-cache hit)
     * or a `content://` URI string for SAF entries so Coil can decode subsampled directly.
     */
    fun resolveThumbnailRef(
        masterUri: String,
        projectId: String,
        folderName: String,
        relativePath: String,
    ): String? {
        val normalized = normalizeRelativePath(relativePath)
        if (!isSafUri(masterUri)) {
            val file = File(resolveLocalProjectDir(masterUri, folderName), normalized)
            return if (file.exists() && file.isFile) file.absolutePath else null
        }

        val cached = workCacheFileFor(masterUri, projectId, normalized)
        if (cached.exists() && cached.isFile && cached.length() > 0L) {
            return cached.absolutePath
        }
        return when (val res = findSafChildEntryFast(masterUri, folderName, normalized)) {
            is SafLookupResult.Found -> if (!res.entry.isDirectory) res.entry.uri.toString() else null
            SafLookupResult.NotFound -> null
            SafLookupResult.Unsupported -> {
                val doc = findSafFile(masterUri, folderName, normalized) ?: return null
                if (doc.exists() && doc.isFile) doc.uri.toString() else null
            }
        }
    }

    fun getShareableFileUri(
        masterUri: String,
        folderName: String,
        relativePath: String,
    ): Uri? {
        val normalized = normalizeRelativePath(relativePath)
        if (isSafUri(masterUri)) {
            return when (val res = findSafChildEntryFast(masterUri, folderName, normalized)) {
                is SafLookupResult.Found -> if (!res.entry.isDirectory) res.entry.uri else null
                SafLookupResult.NotFound -> null
                SafLookupResult.Unsupported -> {
                    val doc = findSafFile(masterUri, folderName, normalized) ?: return null
                    if (doc.exists() && doc.isFile) doc.uri else null
                }
            }
        }

        val file = File(resolveLocalProjectDir(masterUri, folderName), normalized)
        if (!file.exists() || !file.isFile) return null
        return runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()
    }

    fun getExportCacheDir(
        masterUri: String,
        projectId: String,
        folderName: String,
        configHash: String,
    ): File {
        val safeHash = sanitizeFolderName(configHash)
        val safeProjectId = safeCacheSegment(projectId)
        val dir = if (isSafUri(masterUri)) {
            File(localExportCacheRoot, "${rootHash(masterUri)}/$safeProjectId/$safeHash")
        } else {
            File(resolveLocalProjectDir(masterUri, folderName), "$EXPORT_CACHE_DIR/$safeHash")
        }
        dir.mkdirs()
        return dir
    }

    fun clearLocalExportCache(masterUri: String, projectId: String, configHash: String? = null) {
        val safeProjectId = safeCacheSegmentOrNull(projectId) ?: return
        val rootDir = File(localExportCacheRoot, rootHash(masterUri))
        val target = if (configHash != null) {
            File(rootDir, "$safeProjectId/${sanitizeFolderName(configHash)}")
        } else {
            File(rootDir, safeProjectId)
        }
        if (target.exists()) {
            target.deleteRecursively()
        }
    }

    fun clearLocalExportCache(projectId: String, configHash: String? = null) {
        val safeProjectId = safeCacheSegmentOrNull(projectId) ?: return
        val rootChildren = localExportCacheRoot.listFiles() ?: return
        for (rootSub in rootChildren) {
            if (!rootSub.isDirectory) continue
            val target = if (configHash != null) {
                File(rootSub, "$safeProjectId/${sanitizeFolderName(configHash)}")
            } else {
                File(rootSub, safeProjectId)
            }
            if (target.exists()) {
                target.deleteRecursively()
            }
        }
        // Clean legacy un-namespaced path if present
        val legacy = if (configHash != null) {
            File(localExportCacheRoot, "$safeProjectId/${sanitizeFolderName(configHash)}")
        } else {
            File(localExportCacheRoot, safeProjectId)
        }
        if (legacy.exists()) legacy.deleteRecursively()
    }

    fun pruneLocalExportCache(masterUri: String, projectId: String, keepConfigHash: String? = null) {
        val safeProjectId = safeCacheSegmentOrNull(projectId) ?: return
        val projectRoot = File(localExportCacheRoot, "${rootHash(masterUri)}/$safeProjectId")
        if (!projectRoot.exists() || !projectRoot.isDirectory) return
        val keepDirName = keepConfigHash?.let { sanitizeFolderName(it) }
        projectRoot.listFiles()?.forEach { child ->
            if (child.isDirectory && (keepDirName == null || child.name != keepDirName)) {
                child.deleteRecursively()
            }
        }
    }

    fun pruneLocalExportCache(projectId: String, keepConfigHash: String? = null) {
        val safeProjectId = safeCacheSegmentOrNull(projectId) ?: return
        val keepDirName = keepConfigHash?.let { sanitizeFolderName(it) }
        localExportCacheRoot.listFiles()?.forEach { rootSub ->
            if (!rootSub.isDirectory) return@forEach
            val projectRoot = File(rootSub, safeProjectId)
            if (projectRoot.isDirectory) {
                projectRoot.listFiles()?.forEach { child ->
                    if (child.isDirectory && (keepDirName == null || child.name != keepDirName)) {
                        child.deleteRecursively()
                    }
                }
            }
        }
    }

    /**
     * Moves one file inside the master folder (possibly across scan folders), replacing the target.
     * SAF uses `DocumentsContract.moveDocument` (a rename on the same volume) and falls back to
     * copy + delete for providers without move support. Used by the PC Link check-in commit.
     */
    fun moveFile(
        masterUri: String,
        fromFolder: String,
        fromRelativePath: String,
        toFolder: String,
        toRelativePath: String,
    ) {
        val fromNorm = normalizeRelativePath(fromRelativePath)
        val toNorm = normalizeRelativePath(toRelativePath)
        if (!isSafUri(masterUri)) {
            val source = File(resolveLocalProjectDir(masterUri, fromFolder), fromNorm)
            if (!source.isFile) throw IOException("No such file: $fromFolder/$fromNorm")
            val target = File(resolveLocalProjectDir(masterUri, toFolder), toNorm)
            target.parentFile?.mkdirs()
            moveFileAtomic(source, target)
            return
        }

        val (fromParentPath, fromName) = splitParentAndName(fromNorm)
        val (toParentPath, toName) = splitParentAndName(toNorm)
        val sourceParent = resolveSafDirectory(masterUri, fromFolder, fromParentPath, createIfMissing = false)
            ?: throw IOException("No such dir: $fromFolder/$fromParentPath")
        val sourceDoc = sourceParent.findFile(fromName)
            ?: throw IOException("No such file: $fromFolder/$fromNorm")
        val targetParent = resolveSafDirectory(masterUri, toFolder, toParentPath, createIfMissing = true)
            ?: throw IOException("Unable to create dir: $toFolder/$toParentPath")
        try {
            targetParent.findFile(toName)?.delete()
            val moved = runCatching {
                DocumentsContract.moveDocument(
                    context.contentResolver,
                    sourceDoc.uri,
                    sourceParent.uri,
                    targetParent.uri,
                )
            }.getOrNull()
            if (moved != null) {
                if (fromName != toName) {
                    DocumentsContract.renameDocument(context.contentResolver, moved, toName)
                        ?: throw IOException("Unable to rename moved file to $toName")
                }
                return
            }
            // Provider without move support: copy, then delete the source.
            val targetDoc = targetParent.createFile(guessMimeTypeFromName(toName), toName)
                ?: throw IOException("Unable to create SAF file: $toFolder/$toNorm")
            context.contentResolver.openInputStream(sourceDoc.uri).use { input ->
                input ?: throw IOException("Unable to read $fromFolder/$fromNorm")
                openSafOutputStream(targetDoc.uri).use { out -> copyStream(input, out) }
            }
            sourceDoc.delete()
        } finally {
            invalidateSafCachePrefix(masterUri, fromFolder)
            invalidateSafCachePrefix(masterUri, toFolder)
        }
    }

    /**
     * Moves many files (`from` -> `to`, relative paths) from [fromFolder] to [toFolder], replacing
     * targets; sources that no longer exist are skipped. On SAF each directory is resolved and
     * listed ONCE: [moveFile] re-walks the tree and calls `DocumentFile.findFile` (one provider
     * query per directory entry) for every file, which cost ~2.5 s per file on an SD-card scan
     * of 90 pages (a PC Link check-in of 272 files took ~11 minutes).
     */
    fun moveFiles(
        masterUri: String,
        fromFolder: String,
        moves: List<Pair<String, String>>,
        toFolder: String,
    ) {
        if (moves.isEmpty()) return
        if (!isSafUri(masterUri)) {
            for ((from, to) in moves) {
                val source = File(resolveLocalProjectDir(masterUri, fromFolder), normalizeRelativePath(from))
                if (!source.isFile) continue
                val target = File(resolveLocalProjectDir(masterUri, toFolder), normalizeRelativePath(to))
                target.parentFile?.mkdirs()
                moveFileAtomic(source, target)
            }
            return
        }

        val resolver = context.contentResolver
        val treeUri = Uri.parse(masterUri)

        class ListedDir(val uri: Uri, val children: MutableMap<String, SafChildEntry>)

        fun listed(dir: DocumentFile): ListedDir? {
            val docId = runCatching { DocumentsContract.getDocumentId(dir.uri) }.getOrNull() ?: return null
            val kids = querySafChildren(treeUri, docId) ?: return null
            return ListedDir(dir.uri, kids.associateBy { it.name }.toMutableMap())
        }

        val sourceDirs = HashMap<String, ListedDir?>()
        val targetDirs = HashMap<String, ListedDir>()
        try {
            for ((from, to) in moves) {
                val fromNorm = normalizeRelativePath(from)
                val toNorm = normalizeRelativePath(to)
                val (fromParent, fromName) = splitParentAndName(fromNorm)
                val (toParent, toName) = splitParentAndName(toNorm)
                val src = sourceDirs.getOrPut(fromParent) {
                    resolveSafDirectory(masterUri, fromFolder, fromParent, createIfMissing = false)?.let { listed(it) }
                } ?: continue
                val entry = src.children[fromName] ?: continue // already moved
                val dst = targetDirs.getOrPut(toParent) {
                    val dir = resolveSafDirectory(masterUri, toFolder, toParent, createIfMissing = true)
                        ?: throw IOException("Unable to create dir: $toFolder/$toParent")
                    listed(dir) ?: throw IOException("Unable to list dir: $toFolder/$toParent")
                }
                dst.children.remove(toName)?.let { old -> DocumentsContract.deleteDocument(resolver, old.uri) }
                val moved = runCatching { DocumentsContract.moveDocument(resolver, entry.uri, src.uri, dst.uri) }.getOrNull()
                if (moved != null) {
                    if (fromName != toName) {
                        DocumentsContract.renameDocument(resolver, moved, toName)
                            ?: throw IOException("Unable to rename moved file to $toName")
                    }
                } else {
                    // Provider without move support: copy, then delete the source.
                    val created = DocumentsContract.createDocument(resolver, dst.uri, guessMimeTypeFromName(toName), toName)
                        ?: throw IOException("Unable to create SAF file: $toFolder/$toNorm")
                    resolver.openInputStream(entry.uri).use { input ->
                        input ?: throw IOException("Unable to read $fromFolder/$fromNorm")
                        openSafOutputStream(created).use { out -> copyStream(input, out) }
                    }
                    DocumentsContract.deleteDocument(resolver, entry.uri)
                }
                src.children.remove(fromName)
            }
        } finally {
            invalidateSafCachePrefix(masterUri, fromFolder)
            invalidateSafCachePrefix(masterUri, toFolder)
        }
    }

    /**
     * Absolute filesystem path of `<folder>/<relativePath>` as `adb` sees it, or null when the
     * master folder lives in a provider without a filesystem path (cloud / Downloads providers).
     * SAF trees from ExternalStorageProvider map `primary:<p>` to the shared storage root and
     * `<UUID>:<p>` to `/storage/<UUID>/<p>` (SD cards, USB drives).
     */
    fun resolveAbsolutePath(masterUri: String, folderName: String, relativePath: String = ""): String? {
        val rel = if (relativePath.isBlank()) "" else normalizeRelativePath(relativePath)
        val base: String = if (!isSafUri(masterUri)) {
            resolveLocalProjectDirOrNull(masterUri, folderName)?.absolutePath?.replace('\\', '/') ?: return null
        } else {
            val uri = Uri.parse(masterUri)
            if (uri.authority != EXTERNAL_STORAGE_AUTHORITY) return null
            val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
            val colon = treeDocId.indexOf(':')
            if (colon <= 0) return null
            val volume = treeDocId.substring(0, colon)
            val subPath = treeDocId.substring(colon + 1).trim('/')
            @Suppress("DEPRECATION")
            val volumeRoot = if (volume.equals("primary", ignoreCase = true)) {
                android.os.Environment.getExternalStorageDirectory().absolutePath
            } else {
                "/storage/$volume"
            }
            listOf(volumeRoot.trimEnd('/'), subPath, folderName).filter { it.isNotEmpty() }.joinToString("/")
        }
        return if (rel.isEmpty()) base else "$base/$rel"
    }

    fun evictWorkCache(masterUri: String, projectId: String) {
        val prefix = "$masterUri|"
        val iter = freshWorkCacheMeta.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (e.key.startsWith(prefix) && e.value.projectId == projectId) {
                iter.remove()
            }
        }
        val safeProjectId = safeCacheSegmentOrNull(projectId) ?: return
        val dir = File(File(workCacheRoot, rootHash(masterUri)), safeProjectId)
        if (dir.exists()) {
            dir.deleteRecursively()
            estimatedWorkCacheBytes.set(-1L)
        }
    }

    fun evictWorkCache(projectId: String) {
        val iter = freshWorkCacheMeta.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().value.projectId == projectId) {
                iter.remove()
            }
        }
        val safeProjectId = safeCacheSegmentOrNull(projectId) ?: return
        var deletedAny = false
        workCacheRoot.listFiles()?.forEach { rootSub ->
            if (rootSub.isDirectory) {
                val target = File(rootSub, safeProjectId)
                if (target.exists() && target.deleteRecursively()) {
                    deletedAny = true
                }
            }
        }
        val legacy = File(workCacheRoot, safeProjectId)
        if (legacy.exists() && legacy.deleteRecursively()) {
            deletedAny = true
        }
        if (deletedAny) {
            estimatedWorkCacheBytes.set(-1L)
        }
    }

    /**
     * Batch stream write using cached directory listings (NO per-file `findFile`).
     */
    fun writeFilesBatch(
        masterUri: String,
        folderName: String,
        files: List<Pair<String, () -> InputStream>>,
        assumeNewFiles: Boolean = false,
        onBytes: (Long) -> Unit = {},
    ) {
        if (files.isEmpty()) return
        val buf = ByteArray(IO_BUFFER_SIZE)
        if (!isSafUri(masterUri)) {
            val projectDir = resolveLocalProjectDir(masterUri, folderName)
            for ((rawRel, openStream) in files) {
                val norm = normalizeRelativePath(rawRel)
                val target = File(projectDir, norm)
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, "${target.name}.tmp.${shortRandomId()}")
                try {
                    openStream().use { input ->
                        FileOutputStream(tmp).use { fos ->
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                if (read > 0) {
                                    fos.write(buf, 0, read)
                                    onBytes(read.toLong())
                                }
                            }
                            fos.flush()
                            runCatching { fos.fd.sync() }
                        }
                    }
                    moveFileAtomic(tmp, target)
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                }
            }
            return
        }

        val treeUri = Uri.parse(masterUri)
        val resolver = context.contentResolver
        val parentCache = HashMap<String, Pair<Uri, MutableMap<String, SafChildEntry>?>>()

        fun resolveParent(parentPath: String): Pair<Uri, MutableMap<String, SafChildEntry>?> {
            return parentCache.getOrPut(parentPath) {
                val docId = when (val res = resolveSafDocIdFast(masterUri, folderName, parentPath)) {
                    is SafDirLookupResult.Found -> res.docId
                    SafDirLookupResult.NotFound, SafDirLookupResult.Unsupported -> {
                        val dir = resolveSafDirectory(masterUri, folderName, parentPath, createIfMissing = true)
                            ?: throw IOException("Unable to resolve SAF directory: $folderName/$parentPath")
                        DocumentsContract.getDocumentId(dir.uri)
                    }
                }
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                val existing = if (assumeNewFiles) {
                    null
                } else {
                    querySafChildren(treeUri, docId)?.associateBy { it.name }?.toMutableMap()
                }
                parentUri to existing
            }
        }

        try {
            for ((rawRel, openStream) in files) {
                val norm = normalizeRelativePath(rawRel)
                val (parentPath, fileName) = splitParentAndName(norm)
                val (parentUri, existingMap) = resolveParent(parentPath)
                val mime = guessMimeTypeFromName(fileName)

                val targetUri: Uri = if (existingMap != null) {
                    val existing = existingMap[fileName]
                    if (existing != null && !existing.isDirectory) {
                        existing.uri
                    } else {
                        DocumentsContract.createDocument(resolver, parentUri, mime, fileName)
                            ?: throw IOException("Unable to create SAF file: $folderName/$norm")
                    }
                } else {
                    DocumentsContract.createDocument(resolver, parentUri, mime, fileName)
                        ?: resolveSafDirectory(masterUri, folderName, parentPath, createIfMissing = true)
                            ?.let { dir -> (dir.findFile(fileName) ?: dir.createFile(mime, fileName))?.uri }
                        ?: throw IOException("Unable to create SAF file: $folderName/$norm")
                }

                openSafOutputStream(targetUri).use { out ->
                    openStream().use { input ->
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            if (read > 0) {
                                out.write(buf, 0, read)
                                onBytes(read.toLong())
                            }
                        }
                    }
                    out.flush()
                }
            }
        } finally {
            invalidateSafCachePrefix(masterUri, folderName)
        }
    }

    /**
     * Batch delete using single directory listing per parent folder on SAF.
     */
    fun deleteFilesBatch(
        masterUri: String,
        folderName: String,
        relativePaths: List<String>,
    ) {
        if (relativePaths.isEmpty()) return
        if (!isSafUri(masterUri)) {
            val projectDir = resolveLocalProjectDir(masterUri, folderName)
            for (rawRel in relativePaths) {
                val norm = normalizeRelativePath(rawRel)
                File(projectDir, norm).delete()
            }
            return
        }

        val treeUri = Uri.parse(masterUri)
        val resolver = context.contentResolver
        val byParent = HashMap<String, MutableList<String>>()
        for (rawRel in relativePaths) {
            val norm = normalizeRelativePath(rawRel)
            val (parentPath, fileName) = splitParentAndName(norm)
            byParent.getOrPut(parentPath) { ArrayList() }.add(fileName)
        }

        try {
            for ((parentPath, names) in byParent) {
                val dirRes = resolveSafDocIdFast(masterUri, folderName, parentPath)
                if (dirRes is SafDirLookupResult.Found) {
                    val children = querySafChildren(treeUri, dirRes.docId)?.associateBy { it.name }
                    if (children != null) {
                        for (name in names) {
                            val child = children[name] ?: continue
                            if (!child.isDirectory) {
                                runCatching { DocumentsContract.deleteDocument(resolver, child.uri) }
                            }
                        }
                        continue
                    }
                }
                val parentDir = resolveSafDirectory(masterUri, folderName, parentPath, createIfMissing = false)
                    ?: continue
                for (name in names) {
                    runCatching { parentDir.findFile(name)?.delete() }
                }
            }
        } finally {
            invalidateSafCachePrefix(masterUri, folderName)
        }
    }

    /**
     * Creates a hidden staging folder (`.yaps_xfer_<token>`) containing `.yaps_copy_in_progress`.
     */
    fun createStagingProjectFolder(masterUri: String): String {
        val stagedName = "${XFER_STAGING_PREFIX}${shortRandomId()}"
        if (isSafUri(masterUri)) {
            val root = requireSafRoot(masterUri)
            val stagedDir = root.createDirectory(stagedName)
                ?: throw IOException("Unable to create SAF staging folder: $stagedName")
            safDirCache[safCacheKey(masterUri, stagedName, "")] = stagedDir
            runCatching { DocumentsContract.getDocumentId(stagedDir.uri) }.getOrNull()?.let { docId ->
                safDocIdCache[safCacheKey(masterUri, stagedName, "")] = docId
            }
            writeBytesAtomic(masterUri, stagedName, COPY_IN_PROGRESS_MARKER, "application/octet-stream", byteArrayOf(1))
            return stagedName
        }

        val rootDir = requireLocalRoot(masterUri)
        val stagedDir = File(rootDir, stagedName)
        if (!stagedDir.mkdirs() && !stagedDir.isDirectory) {
            throw IOException("Unable to create staging folder: ${stagedDir.absolutePath}")
        }
        File(stagedDir, COPY_IN_PROGRESS_MARKER).writeBytes(byteArrayOf(1))
        return stagedName
    }

    /**
     * Removes `.yaps_copy_in_progress` and promotes [stagedFolderName] to a unique final folder name.
     */
    fun promoteStagedProjectFolder(
        masterUri: String,
        stagedFolderName: String,
        desiredFinalFolderName: String,
    ): String {
        deleteFile(masterUri, null, stagedFolderName, COPY_IN_PROGRESS_MARKER)
        val sanitized = sanitizeFolderName(desiredFinalFolderName)
        if (isSafUri(masterUri)) {
            val treeUri = Uri.parse(masterUri)
            val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            val existingLower = if (rootDocId != null) {
                querySafChildren(treeUri, rootDocId)
                    ?.filter { !it.name.equals(stagedFolderName, ignoreCase = true) }
                    ?.map { it.name.lowercase() }
                    ?.toSet()
                    ?: listProjectFolders(masterUri).map { it.lowercase() }.toSet()
            } else {
                listProjectFolders(masterUri).map { it.lowercase() }.toSet()
            }
            val targetName = makeUniqueName(sanitized, existingLower)
            val stagedDir = resolveSafDirectory(masterUri, stagedFolderName, "", createIfMissing = false)
                ?: throw IOException("Staged SAF folder not found: $stagedFolderName")
            val renamed = runCatching {
                DocumentsContract.renameDocument(context.contentResolver, stagedDir.uri, targetName) != null
            }.getOrDefault(false) || runCatching { stagedDir.renameTo(targetName) }.getOrDefault(false)
            if (!renamed) {
                throw IOException("Failed to promote SAF staged folder $stagedFolderName to $targetName")
            }
            invalidateSafCachePrefix(masterUri, stagedFolderName)
            invalidateSafCachePrefix(masterUri, targetName)
            return targetName
        }

        val rootDir = requireLocalRoot(masterUri)
        val stagedDir = File(rootDir, stagedFolderName)
        if (!stagedDir.exists() || !stagedDir.isDirectory) {
            throw IOException("Staged folder not found: ${stagedDir.absolutePath}")
        }
        val existingLower = rootDir.listFiles()
            ?.filter { !it.name.equals(stagedFolderName, ignoreCase = true) }
            ?.map { it.name.lowercase() }
            ?.toSet()
            .orEmpty()
        val targetName = makeUniqueName(sanitized, existingLower)
        val targetDir = File(rootDir, targetName)
        try {
            Files.move(stagedDir.toPath(), targetDir.toPath())
        } catch (_: IOException) {
            if (!stagedDir.renameTo(targetDir)) {
                throw IOException("Failed to promote ${stagedDir.absolutePath} to ${targetDir.absolutePath}")
            }
        }
        return targetName
    }

    fun isSafUri(uriString: String): Boolean {
        return uriString.startsWith("content://", ignoreCase = true)
    }

    // ---- Internal helpers ----

    private fun readBytesDirect(
        masterUri: String,
        folderName: String,
        normalizedPath: String,
    ): ByteArray? {
        if (isSafUri(masterUri)) {
            val treeUri = Uri.parse(masterUri)
            when (val res = findSafChildEntryFast(masterUri, folderName, normalizedPath)) {
                is SafLookupResult.Found -> {
                    if (res.entry.isDirectory) return null
                    return readSafFileByDocId(treeUri, res.entry.documentId)
                }
                SafLookupResult.NotFound -> return null
                SafLookupResult.Unsupported -> Unit
            }
            val doc = findSafFile(masterUri, folderName, normalizedPath) ?: return null
            if (!doc.exists() || !doc.isFile) return null
            return runCatching {
                context.contentResolver.openInputStream(doc.uri)?.use { input ->
                    val buffer = ByteArrayOutputStream()
                    copyStream(input, buffer)
                    buffer.toByteArray()
                }
            }.getOrNull()
        }

        val file = File(resolveLocalProjectDir(masterUri, folderName), normalizedPath)
        if (!file.exists() || !file.isFile) return null
        return runCatching { file.readBytes() }.getOrNull()
    }

    private fun createOrResolveSafWriteUri(
        masterUri: String,
        folderName: String,
        parentPath: String,
        fileName: String,
        normalized: String,
        mimeType: String,
        assumeNewFile: Boolean,
    ): Uri {
        val treeUri = Uri.parse(masterUri)
        if (assumeNewFile) {
            val fastParentDocId = when (val dirRes = resolveSafDocIdFast(masterUri, folderName, parentPath)) {
                is SafDirLookupResult.Found -> dirRes.docId
                else -> null
            }
            if (fastParentDocId != null) {
                val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, fastParentDocId)
                val created = runCatching {
                    DocumentsContract.createDocument(context.contentResolver, parentDocUri, mimeType, fileName)
                }.getOrNull()
                if (created != null) {
                    return created
                }
                safDocIdCache.remove(safCacheKey(masterUri, folderName, parentPath))
            }
        }

        val parentDir = resolveSafDirectory(masterUri, folderName, parentPath, createIfMissing = true)
            ?: throw IOException("Unable to resolve SAF parent dir: $folderName/$parentPath")
        val targetDoc = if (assumeNewFile) {
            parentDir.createFile(mimeType, fileName)
                ?: parentDir.findFile(fileName)
        } else {
            parentDir.findFile(fileName)
                ?: parentDir.createFile(mimeType, fileName)
        } ?: throw IOException("Unable to create SAF file: $folderName/$normalized")
        return targetDoc.uri
    }

    private fun writeSafBytesAtomic(
        masterUri: String,
        folderName: String,
        normalizedPath: String,
        mimeType: String,
        bytes: ByteArray,
    ): AtomicWriteStat {
        val (parentPath, fileName) = splitParentAndName(normalizedPath)
        val treeUri = Uri.parse(masterUri)
        val resolver = context.contentResolver

        var parentDocId = when (val res = resolveSafDocIdFast(masterUri, folderName, parentPath)) {
            is SafDirLookupResult.Found -> res.docId
            SafDirLookupResult.NotFound -> {
                val createdDir = resolveSafDirectory(masterUri, folderName, parentPath, createIfMissing = true)
                    ?: throw IOException("Unable to resolve SAF directory: $folderName/$parentPath")
                runCatching { DocumentsContract.getDocumentId(createdDir.uri) }.getOrNull()
                    ?.also { safDocIdCache[safCacheKey(masterUri, folderName, parentPath)] = it }
            }
            SafDirLookupResult.Unsupported -> null
        }

        if (parentDocId == null) {
            return writeSafBytesAtomicLegacy(masterUri, folderName, parentPath, fileName, mimeType, bytes)
        }

        val targetKey = safCacheKey(masterUri, folderName, normalizedPath)
        val tmpPath = "$normalizedPath.tmp"
        val tmpKey = safCacheKey(masterUri, folderName, tmpPath)
        val tmpName = "$fileName.tmp"

        if (!safAtomicFileDocIdCache.containsKey(targetKey)) {
            val children = querySafChildren(treeUri, parentDocId)
                ?: return writeSafBytesAtomicLegacy(masterUri, folderName, parentPath, fileName, mimeType, bytes)
            children.firstOrNull { it.name == fileName && !it.isDirectory }?.let { existing ->
                safAtomicFileDocIdCache[targetKey] = existing.documentId
            }
            children.firstOrNull { it.name == tmpName && !it.isDirectory }?.let { staleTmp ->
                runCatching { DocumentsContract.deleteDocument(resolver, staleTmp.uri) }
            }
            safAtomicFileDocIdCache.remove(tmpKey)
        } else {
            safAtomicFileDocIdCache.remove(tmpKey)?.let { staleTmpDocId ->
                val staleTmpUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, staleTmpDocId)
                runCatching { DocumentsContract.deleteDocument(resolver, staleTmpUri) }
            }
        }

        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val tmpUri = runCatching {
            DocumentsContract.createDocument(resolver, parentDocUri, "application/octet-stream", tmpName)
        }.getOrNull() ?: run {
            invalidateSafCachePrefix(masterUri, folderName)
            return writeSafBytesAtomicLegacy(masterUri, folderName, parentPath, fileName, mimeType, bytes)
        }
        runCatching { DocumentsContract.getDocumentId(tmpUri) }.getOrNull()?.let { tmpDocId ->
            safAtomicFileDocIdCache[tmpKey] = tmpDocId
        }

        // Step 1: Write complete payload to <fileName>.tmp first as crash-safe backup.
        try {
            openSafOutputStream(tmpUri).use { out ->
                out.write(bytes)
                out.flush()
            }
        } catch (t: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, tmpUri) }
            safAtomicFileDocIdCache.remove(tmpKey)
            throw t
        }

        // Step 2: Single-write commit via delete(old) + rename(.tmp -> target) when supported;
        // fallback to overwriting existing target or create+write if provider rejects renameDocument.
        val existingDocId = safAtomicFileDocIdCache[targetKey]
        if (existingDocId != null) {
            val existingUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existingDocId)
            val deletedOld = runCatching { DocumentsContract.deleteDocument(resolver, existingUri) }.getOrDefault(false)
            if (deletedOld) {
                safAtomicFileDocIdCache.remove(targetKey)
                val renamedUri = runCatching {
                    DocumentsContract.renameDocument(resolver, tmpUri, fileName)
                }.getOrNull()
                if (renamedUri != null) {
                    safAtomicFileDocIdCache.remove(tmpKey)
                    runCatching { DocumentsContract.getDocumentId(renamedUri) }.getOrNull()?.let { newDocId ->
                        safAtomicFileDocIdCache[targetKey] = newDocId
                    }
                    return AtomicWriteStat(
                        bytesWritten = bytes.size.toLong(),
                        lastModifiedMs = querySingleDocLastModified(renamedUri),
                    )
                }
            } else {
                // Cached existingDocId may be stale or provider disallowed delete; check actual children.
                safAtomicFileDocIdCache.remove(targetKey)
                val existingEntry = querySafChildren(treeUri, parentDocId)
                    ?.firstOrNull { it.name == fileName && !it.isDirectory }
                if (existingEntry != null) {
                    openSafOutputStream(existingEntry.uri).use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                    safAtomicFileDocIdCache[targetKey] = existingEntry.documentId
                    runCatching { DocumentsContract.deleteDocument(resolver, tmpUri) }
                    safAtomicFileDocIdCache.remove(tmpKey)
                    return AtomicWriteStat(
                        bytesWritten = bytes.size.toLong(),
                        lastModifiedMs = querySingleDocLastModified(existingEntry.uri),
                    )
                }
            }
        } else {
            val renamedUri = runCatching {
                DocumentsContract.renameDocument(resolver, tmpUri, fileName)
            }.getOrNull()
            if (renamedUri != null) {
                safAtomicFileDocIdCache.remove(tmpKey)
                runCatching { DocumentsContract.getDocumentId(renamedUri) }.getOrNull()?.let { newDocId ->
                    safAtomicFileDocIdCache[targetKey] = newDocId
                }
                return AtomicWriteStat(
                    bytesWritten = bytes.size.toLong(),
                    lastModifiedMs = querySingleDocLastModified(renamedUri),
                )
            }
        }

        // Provider did not support renameDocument (or delete+rename): create/write target and clean up .tmp.
        val createdTargetUri = runCatching {
            DocumentsContract.createDocument(resolver, parentDocUri, mimeType, fileName)
        }.getOrNull() ?: run {
            val parentDir = resolveSafDirectory(masterUri, folderName, parentPath, createIfMissing = true)
                ?: throw IOException("Unable to resolve SAF directory: $folderName/$parentPath")
            (parentDir.findFile(fileName) ?: parentDir.createFile(mimeType, fileName))?.uri
                ?: throw IOException("Unable to create SAF target file: $fileName")
        }
        openSafOutputStream(createdTargetUri).use { out ->
            out.write(bytes)
            out.flush()
        }
        runCatching { DocumentsContract.getDocumentId(createdTargetUri) }.getOrNull()?.let { docId ->
            safAtomicFileDocIdCache[targetKey] = docId
        }
        runCatching { DocumentsContract.deleteDocument(resolver, tmpUri) }
        safAtomicFileDocIdCache.remove(tmpKey)
        return AtomicWriteStat(
            bytesWritten = bytes.size.toLong(),
            lastModifiedMs = querySingleDocLastModified(createdTargetUri),
        )
    }

    private fun writeSafBytesAtomicLegacy(
        masterUri: String,
        folderName: String,
        parentPath: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
    ): AtomicWriteStat {
        val parentDir = resolveSafDirectory(masterUri, folderName, parentPath, createIfMissing = true)
            ?: throw IOException("Unable to resolve SAF directory: $folderName/$parentPath")

        // Step 1: Write complete payload to <fileName>.tmp first as crash-safe backup.
        val tmpName = "$fileName.tmp"
        parentDir.findFile(tmpName)?.delete()
        val tmpDoc = parentDir.createFile("application/octet-stream", tmpName)
            ?: throw IOException("Unable to create SAF temp file: $tmpName")
        openSafOutputStream(tmpDoc.uri).use { out ->
            out.write(bytes)
            out.flush()
        }

        // Step 2: Commit to target file.
        var lastModifiedMs = 0L
        val existingTarget = parentDir.findFile(fileName)
        if (existingTarget != null) {
            openSafOutputStream(existingTarget.uri).use { out ->
                out.write(bytes)
                out.flush()
            }
            lastModifiedMs = existingTarget.lastModified().coerceAtLeast(0L)
            runCatching { tmpDoc.delete() }
        } else {
            val renamed = runCatching { tmpDoc.renameTo(fileName) }.getOrDefault(false)
            val renamedDoc = if (renamed) parentDir.findFile(fileName) else null
            if (renamedDoc != null) {
                lastModifiedMs = renamedDoc.lastModified().coerceAtLeast(0L)
            } else {
                val targetDoc = parentDir.createFile(mimeType, fileName)
                    ?: throw IOException("Unable to create SAF target file: $fileName")
                openSafOutputStream(targetDoc.uri).use { out ->
                    out.write(bytes)
                    out.flush()
                }
                lastModifiedMs = targetDoc.lastModified().coerceAtLeast(0L)
                runCatching { tmpDoc.delete() }
            }
        }
        return AtomicWriteStat(bytes.size.toLong(), lastModifiedMs)
    }

    private fun querySingleDocLastModified(uri: Uri): Long {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    cursor.getLong(0).coerceAtLeast(0L)
                } else {
                    0L
                }
            } ?: 0L
        }.getOrDefault(0L)
    }

    private fun openSafOutputStream(uri: Uri): OutputStream {
        return try {
            context.contentResolver.openOutputStream(uri, "wt")
                ?: context.contentResolver.openOutputStream(uri, "w")
                ?: throw IOException("ContentResolver returned null OutputStream for $uri")
        } catch (_: IllegalArgumentException) {
            // Some custom providers only accept "w" instead of "wt"
            context.contentResolver.openOutputStream(uri, "w")
                ?: throw IOException("ContentResolver returned null OutputStream for $uri")
        }
    }

    private fun isSafAccessible(treeUri: Uri): Boolean {
        return runCatching {
            val root = DocumentFile.fromTreeUri(context, treeUri) ?: return false
            if (!root.exists() || !root.isDirectory || !root.canRead() || !root.canWrite()) {
                return false
            }
            // Probe provider via ContentResolver to catch unmounted SD cards & revoked permissions
            context.contentResolver.query(
                root.uri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null,
            )?.use { cursor ->
                cursor.moveToFirst()
            } ?: false
        }.getOrDefault(false)
    }

    private fun getSafRoot(masterUri: String): DocumentFile? {
        return runCatching {
            val root = DocumentFile.fromTreeUri(context, Uri.parse(masterUri))
            if (root != null && root.exists() && root.isDirectory) root else null
        }.getOrNull()
    }

    private fun requireSafRoot(masterUri: String): DocumentFile {
        return getSafRoot(masterUri)
            ?: throw IOException("Master SAF folder is inaccessible: $masterUri")
    }

    private fun resolveSafDirectory(
        masterUri: String,
        folderName: String,
        relativeDir: String,
        createIfMissing: Boolean,
    ): DocumentFile? {
        val cacheKey = safCacheKey(masterUri, folderName, relativeDir)
        safDirCache[cacheKey]?.let { cached ->
            if (runCatching { cached.exists() && cached.isDirectory }.getOrDefault(false)) {
                return cached
            } else {
                safDirCache.remove(cacheKey)
            }
        }

        val root = getSafRoot(masterUri) ?: return null
        val segments = buildList {
            if (folderName.isNotBlank()) add(folderName)
            if (relativeDir.isNotBlank()) {
                addAll(relativeDir.split('/').filter { it.isNotBlank() })
            }
        }

        var current: DocumentFile = root
        val pathSoFar = StringBuilder()
        for ((index, segment) in segments.withIndex()) {
            val next = current.findFile(segment)
                ?: if (createIfMissing) current.createDirectory(segment) else null
            if (next == null || !next.isDirectory) return null
            current = next
            val docId = runCatching { DocumentsContract.getDocumentId(current.uri) }.getOrNull()
            if (index == 0) {
                val key = safCacheKey(masterUri, segment, "")
                safDirCache[key] = current
                if (docId != null) safDocIdCache[key] = docId
            } else {
                if (pathSoFar.isNotEmpty()) pathSoFar.append('/')
                pathSoFar.append(segment)
                val key = safCacheKey(masterUri, segments[0], pathSoFar.toString())
                safDirCache[key] = current
                if (docId != null) safDocIdCache[key] = docId
            }
        }
        safDirCache[cacheKey] = current
        runCatching { DocumentsContract.getDocumentId(current.uri) }.getOrNull()?.let {
            safDocIdCache[cacheKey] = it
        }
        return current
    }

    private fun findSafFile(
        masterUri: String,
        folderName: String,
        normalizedPath: String,
    ): DocumentFile? {
        val (parentPath, fileName) = splitParentAndName(normalizedPath)
        val parentDir = resolveSafDirectory(masterUri, folderName, parentPath, createIfMissing = false)
            ?: return null
        return parentDir.findFile(fileName)
    }

    private sealed interface SafLookupResult {
        data class Found(val entry: SafChildEntry) : SafLookupResult
        data object NotFound : SafLookupResult
        data object Unsupported : SafLookupResult
    }

    private sealed interface SafDirLookupResult {
        data class Found(val docId: String) : SafDirLookupResult
        data object NotFound : SafDirLookupResult
        data object Unsupported : SafDirLookupResult
    }

    private fun resolveSafDocIdFast(
        masterUri: String,
        folderName: String,
        relativeDir: String,
    ): SafDirLookupResult {
        val cacheKey = safCacheKey(masterUri, folderName, relativeDir)
        safDocIdCache[cacheKey]?.let { return SafDirLookupResult.Found(it) }

        val treeUri = Uri.parse(masterUri)
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return SafDirLookupResult.Unsupported

        var curDocId: String = rootDocId
        val segments = buildList {
            if (folderName.isNotBlank()) add(folderName)
            if (relativeDir.isNotBlank()) {
                addAll(relativeDir.split('/').filter { it.isNotBlank() })
            }
        }
        var startIdx = 0
        if (folderName.isNotBlank() && segments.size > 1) {
            val folderDocId = safDocIdCache[safCacheKey(masterUri, folderName, "")]
            if (folderDocId != null) {
                curDocId = folderDocId
                startIdx = 1
            }
        }

        val pathSoFar = StringBuilder()
        for (index in startIdx until segments.size) {
            val segment = segments[index]
            val children = querySafChildren(treeUri, curDocId)
            if (children == null) {
                // If we started from a stale cached docId, invalidate and retry from root once.
                if (startIdx > 0) {
                    invalidateSafCachePrefix(masterUri, folderName)
                    return resolveSafDocIdFast(masterUri, folderName, relativeDir)
                }
                return SafDirLookupResult.Unsupported
            }
            val match = children.firstOrNull { it.name == segment && it.isDirectory }
                ?: return SafDirLookupResult.NotFound
            curDocId = match.documentId
            if (index == 0) {
                safDocIdCache[safCacheKey(masterUri, segment, "")] = curDocId
            } else {
                if (pathSoFar.isNotEmpty()) pathSoFar.append('/')
                pathSoFar.append(segment)
                safDocIdCache[safCacheKey(masterUri, folderName, pathSoFar.toString())] = curDocId
            }
        }
        safDocIdCache[cacheKey] = curDocId
        return SafDirLookupResult.Found(curDocId)
    }

    private fun findSafChildEntryFast(
        masterUri: String,
        folderName: String,
        normalizedPath: String,
    ): SafLookupResult {
        val (parentPath, fileName) = splitParentAndName(normalizedPath)
        val treeUri = Uri.parse(masterUri)
        return when (val dirRes = resolveSafDocIdFast(masterUri, folderName, parentPath)) {
            SafDirLookupResult.NotFound -> SafLookupResult.NotFound
            SafDirLookupResult.Unsupported -> SafLookupResult.Unsupported
            is SafDirLookupResult.Found -> {
                var children = querySafChildren(treeUri, dirRes.docId)
                if (children == null) {
                    invalidateSafCachePrefix(masterUri, folderName)
                    val retryDir = resolveSafDocIdFast(masterUri, folderName, parentPath)
                    if (retryDir is SafDirLookupResult.Found) {
                        children = querySafChildren(treeUri, retryDir.docId)
                    } else if (retryDir is SafDirLookupResult.NotFound) {
                        return SafLookupResult.NotFound
                    }
                }
                if (children == null) return SafLookupResult.Unsupported
                val found = children.firstOrNull { it.name == fileName }
                if (found != null) SafLookupResult.Found(found) else SafLookupResult.NotFound
            }
        }
    }

    private fun collectSafEntriesFast(
        masterUri: String,
        folderName: String,
        dirRelativePath: String,
        treeUri: Uri,
        dirDocId: String,
        prefix: String,
        recursive: Boolean,
        out: MutableList<FolderFileEntry>,
    ): Boolean {
        val children = querySafChildren(treeUri, dirDocId) ?: return false
        for (child in children) {
            val relPath = if (prefix.isEmpty()) child.name else "${prefix}/${child.name}"
            if (child.isDirectory) {
                val childDirRel = if (dirRelativePath.isEmpty()) child.name else "$dirRelativePath/${child.name}"
                safDocIdCache[safCacheKey(masterUri, folderName, childDirRel)] = child.documentId
            }
            out.add(
                FolderFileEntry(
                    name = child.name,
                    relativePath = relPath,
                    sizeBytes = if (child.isDirectory) 0L else child.sizeBytes,
                    lastModifiedMs = child.lastModified,
                    isDirectory = child.isDirectory,
                ),
            )
            if (recursive && child.isDirectory) {
                val childDirRel = if (dirRelativePath.isEmpty()) child.name else "$dirRelativePath/${child.name}"
                if (!collectSafEntriesFast(masterUri, folderName, childDirRel, treeUri, child.documentId, relPath, true, out)) {
                    return false
                }
            }
        }
        return true
    }

    private fun computeSafDocBytesFast(treeUri: Uri, dirDocId: String): Long {
        val children = querySafChildren(treeUri, dirDocId) ?: return -1L
        var total = 0L
        for (child in children) {
            if (child.isDirectory) {
                val sub = computeSafDocBytesFast(treeUri, child.documentId)
                if (sub < 0L) return -1L
                total += sub
            } else {
                total += child.sizeBytes
            }
        }
        return total
    }

    private fun safCacheKey(masterUri: String, folderName: String, relativeDir: String): String {
        return "$masterUri|$folderName|$relativeDir"
    }

    private fun invalidateSafCachePrefix(masterUri: String, folderName: String) {
        val prefix = "$masterUri|$folderName|"
        val iterator = safDirCache.keys.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().startsWith(prefix)) {
                iterator.remove()
            }
        }
        val docIdIter = safDocIdCache.keys.iterator()
        while (docIdIter.hasNext()) {
            if (docIdIter.next().startsWith(prefix)) {
                docIdIter.remove()
            }
        }
        val atomicIter = safAtomicFileDocIdCache.keys.iterator()
        while (atomicIter.hasNext()) {
            if (atomicIter.next().startsWith(prefix)) {
                atomicIter.remove()
            }
        }
        val metaIter = freshWorkCacheMeta.keys.iterator()
        while (metaIter.hasNext()) {
            if (metaIter.next().startsWith(prefix)) {
                metaIter.remove()
            }
        }
    }

    private fun workCacheMetaKey(
        masterUri: String,
        folderName: String,
        projectId: String,
        normalizedPath: String,
    ): String = "$masterUri|$folderName|$projectId|$normalizedPath"

    private fun invalidateWorkCacheMetaForPath(
        masterUri: String,
        folderName: String,
        normalizedPath: String,
    ) {
        val prefix = "$masterUri|$folderName|"
        val suffix = "|$normalizedPath"
        val iter = freshWorkCacheMeta.keys.iterator()
        while (iter.hasNext()) {
            val k = iter.next()
            if (k.startsWith(prefix) && k.endsWith(suffix)) {
                iter.remove()
            }
        }
    }

    private fun collectSafEntries(
        dir: DocumentFile,
        prefix: String,
        recursive: Boolean,
        out: MutableList<FolderFileEntry>,
    ) {
        val children = runCatching { dir.listFiles() }.getOrDefault(emptyArray())
        for (child in children) {
            val name = child.name ?: continue
            val rel = if (prefix.isEmpty()) name else "$prefix/$name"
            val isDir = child.isDirectory
            out.add(
                FolderFileEntry(
                    name = name,
                    relativePath = rel,
                    sizeBytes = if (isDir) 0L else child.length().coerceAtLeast(0L),
                    lastModifiedMs = child.lastModified(),
                    isDirectory = isDir,
                ),
            )
            if (recursive && isDir) {
                collectSafEntries(child, rel, true, out)
            }
        }
    }

    private fun collectLocalEntries(
        dir: File,
        prefix: String,
        recursive: Boolean,
        out: MutableList<FolderFileEntry>,
    ) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
            val isDir = child.isDirectory
            out.add(
                FolderFileEntry(
                    name = child.name,
                    relativePath = rel,
                    sizeBytes = if (isDir) 0L else child.length().coerceAtLeast(0L),
                    lastModifiedMs = child.lastModified(),
                    isDirectory = isDir,
                ),
            )
            if (recursive && isDir) {
                collectLocalEntries(child, rel, true, out)
            }
        }
    }

    private fun computeSafDocumentBytes(doc: DocumentFile): Long {
        if (!doc.exists()) return 0L
        if (doc.isFile) return doc.length().coerceAtLeast(0L)
        var total = 0L
        val children = runCatching { doc.listFiles() }.getOrDefault(emptyArray())
        for (child in children) {
            total += computeSafDocumentBytes(child)
        }
        return total
    }

    private fun computeLocalBytes(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length().coerceAtLeast(0L)
        var total = 0L
        val children = file.listFiles() ?: return 0L
        for (child in children) {
            total += computeLocalBytes(child)
        }
        return total
    }

    private fun copySafDirectoryRecursive(source: DocumentFile, target: DocumentFile) {
        val children = runCatching { source.listFiles() }.getOrDefault(emptyArray())
        for (child in children) {
            val name = child.name ?: continue
            if (name == EXPORT_CACHE_DIR || name.contains(".tmp")) continue
            if (child.isDirectory) {
                val destSub = target.findFile(name) ?: target.createDirectory(name) ?: continue
                copySafDirectoryRecursive(child, destSub)
            } else if (child.isFile) {
                val mime = child.type ?: guessMimeTypeFromName(name)
                val destFile = target.findFile(name) ?: target.createFile(mime, name) ?: continue
                context.contentResolver.openInputStream(child.uri)?.use { input ->
                    openSafOutputStream(destFile.uri).use { output ->
                        copyStream(input, output)
                    }
                }
            }
        }
    }

    private fun copyLocalDirectoryRecursive(source: File, target: File) {
        val children = source.listFiles() ?: return
        for (child in children) {
            if (child.name == EXPORT_CACHE_DIR || child.name.contains(".tmp")) continue
            val dest = File(target, child.name)
            if (child.isDirectory) {
                dest.mkdirs()
                copyLocalDirectoryRecursive(child, dest)
            } else if (child.isFile) {
                dest.parentFile?.mkdirs()
                FileInputStream(child).use { input ->
                    FileOutputStream(dest).use { output ->
                        copyStream(input, output)
                    }
                }
            }
        }
    }

    private fun safeCacheSegmentOrNull(segment: String): String? =
        if (io.github.mathumaker.yaps.core.link.LinkPaths.isSafeId(segment)) segment else null

    private fun safeCacheSegment(segment: String): String =
        io.github.mathumaker.yaps.core.link.LinkPaths.requireSafeId(segment, "projectId")

    internal fun resolveLocalProjectDirOrNull(masterUri: String, folderName: String): File? {
        val rootDir = resolveLocalDirectory(masterUri) ?: return null
        if (!io.github.mathumaker.yaps.core.link.LinkPaths.isSafeId(folderName)) {
            return null
        }
        return File(rootDir, folderName)
    }

    private fun resolveLocalDirectory(uriString: String): File? {
        if (uriString.isBlank() || isSafUri(uriString)) return null
        if (uriString.startsWith("file://", ignoreCase = true)) {
            runCatching { return File(URI.create(uriString)) }
            val path = Uri.parse(uriString).path ?: return null
            // Handle Windows file:///C:/... URIs in JVM/Robolectric tests
            val fixedPath = if (path.length >= 3 && path[0] == '/' && path[2] == ':') {
                path.substring(1)
            } else {
                path
            }
            return File(fixedPath)
        }
        return File(uriString)
    }

    private fun requireLocalRoot(masterUri: String): File {
        val dir = resolveLocalDirectory(masterUri)
            ?: throw IOException("Invalid local master folder URI: $masterUri")
        if (!dir.exists() || !dir.isDirectory) {
            throw IOException("Master folder does not exist: ${dir.absolutePath}")
        }
        return dir
    }

    private fun resolveLocalProjectDir(masterUri: String, folderName: String): File {
        require(io.github.mathumaker.yaps.core.link.LinkPaths.isSafeId(folderName)) {
            "Invalid project folder name: $folderName"
        }
        return File(requireLocalRoot(masterUri), folderName)
    }

    private fun rootHash(masterUri: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(masterUri.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun workCacheFileFor(masterUri: String, projectId: String, normalizedPath: String): File {
        return File(File(File(workCacheRoot, rootHash(masterUri)), safeCacheSegment(projectId)), normalizedPath)
    }

    private fun addEstimatedWorkCacheBytes(delta: Long) {
        while (true) {
            val cur = estimatedWorkCacheBytes.get()
            if (cur < 0L) return
            val next = (cur + delta).coerceAtLeast(0L)
            if (estimatedWorkCacheBytes.compareAndSet(cur, next)) return
        }
    }

    private fun trimWorkCacheIfNeeded(keepFile: File) {
        val estimated = estimatedWorkCacheBytes.get()
        if (estimated in 0L until MAX_WORK_CACHE_BYTES) return
        synchronized(workCacheTrimLock) {
            val recheck = estimatedWorkCacheBytes.get()
            if (recheck in 0L until MAX_WORK_CACHE_BYTES) return
            val root = workCacheRoot
            if (!root.exists()) {
                estimatedWorkCacheBytes.set(0L)
                return
            }
            val files = root.walkTopDown().filter { it.isFile }.toList()
            var totalBytes = files.sumOf { it.length() }
            if (totalBytes <= MAX_WORK_CACHE_BYTES) {
                estimatedWorkCacheBytes.set(totalBytes)
                return
            }
            val sortedOldestFirst = files.sortedBy { it.lastModified() }
            for (candidate in sortedOldestFirst) {
                if (totalBytes <= WORK_CACHE_TARGET_BYTES) break
                if (candidate.absolutePath == keepFile.absolutePath) continue
                val len = candidate.length()
                if (candidate.delete()) {
                    totalBytes -= len
                }
            }
            estimatedWorkCacheBytes.set(totalBytes.coerceAtLeast(0L))
        }
    }

    private fun moveFileAtomic(source: File, target: File) {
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

    private fun splitParentAndName(normalizedPath: String): Pair<String, String> {
        val idx = normalizedPath.lastIndexOf('/')
        return if (idx < 0) {
            "" to normalizedPath
        } else {
            normalizedPath.substring(0, idx) to normalizedPath.substring(idx + 1)
        }
    }

    private fun makeUniqueName(baseName: String, existingLower: Set<String>): String {
        if (baseName.lowercase() !in existingLower) return baseName
        var suffix = 2
        while (true) {
            val candidate = "${baseName}_$suffix"
            if (candidate.lowercase() !in existingLower) return candidate
            suffix++
        }
    }

    private fun copyStream(input: InputStream, output: OutputStream): Long {
        val buf = ByteArray(IO_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read < 0) break
            if (read > 0) {
                output.write(buf, 0, read)
                total += read
            }
        }
        return total
    }

    private fun shortRandomId(): String = UUID.randomUUID().toString().replace("-", "").take(8)

    companion object {
        const val DEFAULT_MASTER_FOLDER_NAME = "YAPS"
        const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        const val MANIFEST_FILE = "project.json"
        const val SOURCE_DIR = "source"
        const val PROCESSED_DIR = "processed"
        const val MASKS_DIR = "processed/masks"
        const val OUTPUT_DIR = "output"
        const val EXPORT_CACHE_DIR = ".export_cache"
        const val EXPORT_CHECKPOINT_FILE = ".export_cache/export_checkpoint.json"
        const val COPY_IN_PROGRESS_MARKER = ".yaps_copy_in_progress"
        const val XFER_STAGING_PREFIX = ".yaps_xfer_"

        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val MAX_WORK_CACHE_BYTES = 512L * 1024L * 1024L
        private const val WORK_CACHE_TARGET_BYTES = 384L * 1024L * 1024L

        private val SAF_CHILD_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        fun sanitizeFolderName(raw: String): String {
            val cleaned = raw.trim()
                .replace(Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]"), "_")
                .replace(Regex("\\s+"), "_")
                .replace(Regex("_+"), "_")
                .trim('.', '_', ' ')
                .take(80)
            return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "Scan" else cleaned
        }

        fun sanitizeFileName(raw: String): String {
            val cleaned = raw.trim()
                .replace(Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]"), "_")
                .replace(Regex("\\s+"), "_")
                .replace(Regex("_+"), "_")
                .trim('.', '_', ' ')
                .take(120)
            return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "document" else cleaned
        }

        fun normalizeRelativePath(relativePath: String): String {
            val normalized = relativePath
                .replace('\\', '/')
                .trim()
                .trimStart('/')
            require(normalized.isNotBlank()) { "Relative path must not be blank" }
            val segments = normalized.split('/')
            require(segments.none { it.isBlank() || it == "." || it == ".." || it.contains(':') }) {
                "Unsafe relative path: $relativePath"
            }
            return segments.joinToString("/")
        }

        fun guessMimeTypeFromName(name: String): String {
            return when (name.substringAfterLast('.', "").lowercase()) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "heic" -> "image/heic"
                "heif" -> "image/heif"
                "bmp" -> "image/bmp"
                "pdf" -> "application/pdf"
                "json" -> "application/json"
                else -> "application/octet-stream"
            }
        }
    }
}
