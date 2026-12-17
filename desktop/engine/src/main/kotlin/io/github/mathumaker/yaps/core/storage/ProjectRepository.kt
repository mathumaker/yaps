package io.github.mathumaker.yaps.core.storage

import android.net.Uri
import io.github.mathumaker.yaps.core.model.ExportCheckpoint
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportRecord
import io.github.mathumaker.yaps.core.model.PageEntry
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap

/**
 * PC stand-in for the phone's SAF ProjectRepository: the same method contracts the pipeline
 * (PagePipelineOrchestrator, AndroidPdfPageEncoder) calls, over plain scan folders on disk
 * (a PC Link working copy has the phone's exact layout). `project.json` is written with the
 * phone's JSON settings and replaced atomically.
 *
 * PC Link's lease (`hostLease`, "Editing on <PC>") is the link's business, not the editor's: every
 * manifest handed out has it cleared (so the shared editor never shows its locked state), and every
 * write keeps whatever lease is on disk.
 */
class ProjectRepository(
    private val projectDir: (projectId: String) -> File?,
) {
    internal val json: Json = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val mutexes = ConcurrentHashMap<String, Mutex>()
    private val cache = ConcurrentHashMap<String, ProjectManifest>()
    private val flows = ConcurrentHashMap<String, MutableStateFlow<ProjectManifest?>>()

    private fun flowFor(projectId: String) = flows.getOrPut(projectId) { MutableStateFlow(null) }

    private fun view(m: ProjectManifest): ProjectManifest = if (m.hostLease == null) m else m.copy(hostLease = null)

    private fun mutexFor(projectId: String) = mutexes.getOrPut(projectId) { Mutex() }

    private fun dirOf(projectId: String): File =
        projectDir(projectId)?.takeIf { it.isDirectory } ?: throw java.io.IOException("No scan folder for $projectId")

    private fun manifestFile(projectId: String) = File(dirOf(projectId), "project.json")

    private fun readManifest(projectId: String): ProjectManifest? =
        projectDir(projectId)?.let { File(it, "project.json") }?.takeIf { it.isFile }?.let {
            json.decodeFromString(ProjectManifest.serializer(), it.readText())
        }

    /** Writes [manifest] with [onDisk]'s lease; returns (and publishes) the lease-free view. */
    private fun writeManifest(projectId: String, manifest: ProjectManifest, onDisk: ProjectManifest?): ProjectManifest {
        val target = manifestFile(projectId)
        val tmp = File(target.parentFile, "project.json.tmp")
        val stored = manifest.copy(hostLease = onDisk?.hostLease)
        tmp.writeText(json.encodeToString(ProjectManifest.serializer(), stored))
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return view(stored).also {
            cache[projectId] = it
            flowFor(projectId).value = it
        }
    }

    private fun nowIso(): String = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString()

    suspend fun getCachedManifestOrLoad(projectId: String): ProjectManifest? = cache[projectId] ?: loadManifest(projectId)

    suspend fun loadManifest(projectId: String): ProjectManifest? = withContext(Dispatchers.IO) {
        mutexFor(projectId).withLock {
            readManifest(projectId)?.let(::view)?.also {
                cache[projectId] = it
                flowFor(projectId).value = it
            }
        }
    }

    /** Live manifest (lease-free), updated by every write through this repository. */
    fun observeManifest(projectId: String): StateFlow<ProjectManifest?> {
        val flow = flowFor(projectId)
        if (flow.value == null) runCatching { readManifest(projectId) }.getOrNull()?.let { flow.value = view(it) }
        return flow
    }

    /** The editor's "Take back on phone" never shows on the PC (the lease is hidden); kept for the contract. */
    suspend fun clearHostLease(projectId: String): ProjectManifest = loadManifest(projectId) ?: throw java.io.IOException("No project.json for $projectId")

    /** After PC Link replaced files (check-in / resume): drop the cached copy and re-read. */
    suspend fun refreshAfterExternalChange(projectId: String) {
        cache.remove(projectId)
        loadManifest(projectId)
    }

    suspend fun updatePage(
        projectId: String,
        pageId: String,
        transform: (PageEntry) -> PageEntry,
    ): ProjectManifest = withContext(Dispatchers.IO) {
        mutexFor(projectId).withLock {
            val current = readManifest(projectId) ?: throw java.io.IOException("No project.json for $projectId")
            var found = false
            val pages = current.pages.map { if (it.pageId == pageId) { found = true; transform(it) } else it }
            if (!found) throw NoSuchElementException("Page $pageId not found in project $projectId")
            writeManifest(projectId, current.copy(updatedAt = nowIso(), pages = pages), current)
        }
    }

    suspend fun updateManifest(
        projectId: String,
        transform: (ProjectManifest) -> ProjectManifest,
    ): ProjectManifest = withContext(Dispatchers.IO) {
        mutexFor(projectId).withLock {
            val current = readManifest(projectId) ?: throw java.io.IOException("No project.json for $projectId")
            writeManifest(projectId, transform(view(current)).copy(projectId = current.projectId, updatedAt = nowIso()), current)
        }
    }

    suspend fun resolveReadableFile(projectId: String, relativePath: String): File? = withContext(Dispatchers.IO) {
        val dir = projectDir(projectId) ?: return@withContext null
        File(dir, normalize(relativePath)).takeIf { it.isFile }
    }

    suspend fun projectFileExists(projectId: String, relativePath: String): Boolean =
        resolveReadableFile(projectId, relativePath) != null

    suspend fun writeProjectFile(
        projectId: String,
        relativePath: String,
        mimeType: String,
        sourceFile: File,
    ): Long = withContext(Dispatchers.IO) {
        val target = File(dirOf(projectId), normalize(relativePath))
        target.parentFile.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        sourceFile.copyTo(tmp, overwrite = true)
        Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        target.length()
    }

    suspend fun deleteProjectFile(projectId: String, relativePath: String): Long = withContext(Dispatchers.IO) {
        val f = File(projectDir(projectId) ?: return@withContext 0L, normalize(relativePath))
        val size = if (f.isFile) f.length() else 0L
        if (f.delete()) size else 0L
    }

    suspend fun cleanupLegacyProcessedFilesForPage(
        projectId: String,
        pageId: String,
        keepRelativePath: String,
    ) = withContext(Dispatchers.IO) {
        val dir = File(projectDir(projectId) ?: return@withContext, "processed")
        val keep = normalize(keepRelativePath).substringAfterLast('/')
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name != keep && f.name.startsWith("page_${pageId}_") && f.name.endsWith(".jpg")) f.delete()
        }
    }

    // ---- Arrange (same rules as the phone repository) --------------------------------------------

    suspend fun reorderActivePages(projectId: String, orderedActivePageIds: List<String>): ProjectManifest =
        updateManifest(projectId) { current ->
            val activeById = current.pages.filter { !it.isDeleted }.associateBy { it.pageId }
            val deletedPages = current.pages.filter { it.isDeleted }.sortedBy { it.order }
            val orderedActive = mutableListOf<PageEntry>()
            val seen = mutableSetOf<String>()
            for (id in orderedActivePageIds) {
                val page = activeById[id] ?: continue
                if (seen.add(id)) orderedActive.add(page.copy(order = orderedActive.size))
            }
            for (page in current.activePages()) {
                if (seen.add(page.pageId)) orderedActive.add(page.copy(order = orderedActive.size))
            }
            current.copy(pages = orderedActive + deletedPages.mapIndexed { i, p -> p.copy(order = orderedActive.size + i) })
        }

    suspend fun softDeletePages(projectId: String, pageIds: Set<String>): ProjectManifest = setDeleted(projectId, pageIds, true)

    suspend fun restorePages(projectId: String, pageIds: Set<String>): ProjectManifest = setDeleted(projectId, pageIds, false)

    private suspend fun setDeleted(projectId: String, pageIds: Set<String>, deleted: Boolean): ProjectManifest =
        updateManifest(projectId) { current ->
            if (pageIds.isEmpty()) return@updateManifest current
            val flagged = current.pages.map { if (it.pageId in pageIds) it.copy(isDeleted = deleted) else it }
            val active = flagged.filter { !it.isDeleted }.sortedBy { it.order }.mapIndexed { i, p -> p.copy(order = i) }
            val gone = flagged.filter { it.isDeleted }.sortedBy { it.order }.mapIndexed { i, p -> p.copy(order = active.size + i) }
            current.copy(pages = active + gone)
        }

    // ---- Export (output/ and .export_cache/ inside the scan folder, like a phone file-path master folder) --

    private fun pdfRel(pdfFileName: String) = "$OUTPUT_DIR/${normalizePdfFileName(pdfFileName)}"

    /**
     * PC Link does not copy the phone's PDFs, but the manifest still lists them: a name taken on
     * the phone counts as existing, so exporting under it asks first (it would replace the phone's
     * file on "Send back").
     */
    suspend fun exportFileExists(projectId: String, pdfFileName: String): Boolean {
        val rel = pdfRel(pdfFileName)
        return projectFileExists(projectId, rel) || rel.lowercase() in recordedExportPaths(projectId)
    }

    private suspend fun recordedExportPaths(projectId: String): Set<String> =
        loadManifest(projectId)?.exports.orEmpty()
            .mapNotNull { runCatching { normalize(it.file).lowercase() }.getOrNull() }
            .toSet()

    suspend fun commitExportedPdf(
        projectId: String,
        tempPdfFile: File,
        pdfFileName: String,
        profile: ExportProfile,
        pageCount: Int,
    ): ExportRecord {
        val rel = pdfRel(pdfFileName)
        val written = writeProjectFile(projectId, rel, "application/pdf", tempPdfFile)
        val record = ExportRecord(file = rel, createdAt = nowIso(), profile = profile, pageCount = pageCount, sizeBytes = written)
        updateManifest(projectId) { current ->
            current.copy(exports = current.exports.filterNot { normalize(it.file).equals(rel, ignoreCase = true) } + record)
        }
        return record
    }

    suspend fun getExportPdfUri(projectId: String, pdfFileName: String): Uri? =
        resolveReadableFile(projectId, pdfRel(pdfFileName))?.let(Uri::fromFile)

    suspend fun suggestUniquePdfFileName(projectId: String, baseName: String): String = withContext(Dispatchers.IO) {
        val existing = File(dirOf(projectId), OUTPUT_DIR).listFiles().orEmpty().filter { it.isFile }.map { it.name.lowercase() }.toSet() +
            recordedExportPaths(projectId).map { it.substringAfterLast('/') }
        val base = sanitizeFileName(baseName.trim().removeSuffix(".pdf").removeSuffix(".PDF"))
        var candidate = "$base.pdf"
        var idx = 2
        while (candidate.lowercase() in existing) candidate = "${base}_${idx++}.pdf"
        candidate
    }

    suspend fun getExportCacheDir(projectId: String, configHash: String): File = withContext(Dispatchers.IO) {
        File(dirOf(projectId), "$EXPORT_CACHE_DIR/${sanitizeFolderName(configHash)}").apply { mkdirs() }
    }

    suspend fun saveExportCheckpoint(projectId: String, checkpoint: ExportCheckpoint) = withContext(Dispatchers.IO) {
        mutexFor(projectId).withLock {
            val stamped = if (checkpoint.updatedAt.isBlank()) checkpoint.copy(updatedAt = nowIso()) else checkpoint
            val target = File(dirOf(projectId), EXPORT_CHECKPOINT_FILE).apply { parentFile.mkdirs() }
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeText(json.encodeToString(ExportCheckpoint.serializer(), stamped))
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    suspend fun loadExportCheckpoint(projectId: String): ExportCheckpoint? = withContext(Dispatchers.IO) {
        val dir = projectDir(projectId) ?: return@withContext null
        val f = File(dir, EXPORT_CHECKPOINT_FILE).takeIf { it.isFile } ?: File(dir, "$EXPORT_CHECKPOINT_FILE.tmp").takeIf { it.isFile }
        f?.let { runCatching { json.decodeFromString(ExportCheckpoint.serializer(), it.readText()) }.getOrNull() }
    }

    suspend fun clearExportCheckpoint(projectId: String, configHash: String? = null) = withContext(Dispatchers.IO) {
        val dir = projectDir(projectId) ?: return@withContext
        File(dir, EXPORT_CHECKPOINT_FILE).delete()
        File(dir, "$EXPORT_CHECKPOINT_FILE.tmp").delete()
        val cacheRoot = File(dir, EXPORT_CACHE_DIR)
        if (configHash != null) {
            File(cacheRoot, sanitizeFolderName(configHash)).deleteRecursively()
        } else {
            cacheRoot.listFiles().orEmpty().forEach { it.deleteRecursively() }
        }
    }

    suspend fun pruneStaleExportCaches(projectId: String, keepConfigHash: String? = null) = withContext(Dispatchers.IO) {
        val keep = keepConfigHash?.let(::sanitizeFolderName)
        File(projectDir(projectId) ?: return@withContext, EXPORT_CACHE_DIR).listFiles().orEmpty()
            .filter { it.isDirectory && it.name != keep }
            .forEach { it.deleteRecursively() }
    }

    companion object {
        const val OUTPUT_DIR = "output"
        const val EXPORT_CACHE_DIR = ".export_cache"
        const val EXPORT_CHECKPOINT_FILE = ".export_cache/export_checkpoint.json"

        fun sanitizeFolderName(raw: String): String = sanitize(raw, 80, "Scan")
        fun sanitizeFileName(raw: String): String = sanitize(raw, 120, "document")

        private fun sanitize(raw: String, max: Int, fallback: String): String {
            val cleaned = raw.trim()
                .replace(Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]"), "_")
                .replace(Regex("\\s+"), "_")
                .replace(Regex("_+"), "_")
                .trim('.', '_', ' ')
                .take(max)
            return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") fallback else cleaned
        }

        fun normalizePdfFileName(raw: String): String =
            sanitizeFileName(raw.replace('\\', '/').substringAfterLast('/').removeSuffix(".pdf").removeSuffix(".PDF")) + ".pdf"

        fun normalize(rel: String): String {
            val parts = rel.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            require(parts.none { it == ".." } && !rel.startsWith("/") && !rel.contains(':')) { "Bad relative path: $rel" }
            return parts.joinToString("/")
        }
    }
}
