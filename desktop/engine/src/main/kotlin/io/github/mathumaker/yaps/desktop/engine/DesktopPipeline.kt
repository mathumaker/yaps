package io.github.mathumaker.yaps.desktop.engine

import android.content.Context
import io.github.mathumaker.yaps.core.cv.DocumentBoxDetector
import io.github.mathumaker.yaps.core.cv.DocumentFilterEngine
import io.github.mathumaker.yaps.core.cv.FingerRemovalEngine
import io.github.mathumaker.yaps.core.cv.MrcCodecEngine
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.cv.TextUnskewEngine
import io.github.mathumaker.yaps.core.model.AsyncStageStatus
import io.github.mathumaker.yaps.core.model.ExportRecord
import io.github.mathumaker.yaps.core.model.PageWorkStage
import io.github.mathumaker.yaps.core.pdf.ExportPhase
import io.github.mathumaker.yaps.core.pdf.ExportRequest
import io.github.mathumaker.yaps.core.pdf.FileExportCheckpointStore
import io.github.mathumaker.yaps.core.pdf.ResumablePdfExporter
import io.github.mathumaker.yaps.core.pipeline.PageProcessingScheduler
import io.github.mathumaker.yaps.core.pipeline.PageWorkTask
import io.github.mathumaker.yaps.core.storage.ProjectRepository
import io.github.mathumaker.yaps.domain.AndroidPdfPageEncoder
import io.github.mathumaker.yaps.domain.PagePipelineOrchestrator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.temporal.ChronoUnit

data class ProcessOptions(
    /** Re-run Text Unskew on every page (the phone's "Unskew All"). Off: keep the phone's crop choice. */
    val straightenAll: Boolean = false,
    /** Detect fingers on every page, keeping masks the user painted by hand. */
    val detectFingersAll: Boolean = false,
    /** Write the PDF with the scan's saved export settings. */
    val exportPdf: Boolean = true,
)

data class ProcessProgress(
    /** Same emoji labels as the phone's editor badge. */
    val label: String,
    val done: Int,
    val total: Int,
    /** PDF only: pages are being written into the file (after every page was encoded). */
    val assembling: Boolean = false,
)

data class ProcessResult(
    val pagesRendered: Int,
    val pdf: File?,
    val stageMillis: Map<String, Long>,
)

/**
 * "Process all" on the PC: the phone's own PagePipelineOrchestrator + PDF encoder, unchanged,
 * running over a scan folder on disk (a PC Link working copy). Pages run [pageConcurrency] at a
 * time; inside a page the C++ passes already use every core.
 */
class DesktopPipeline(
    appDir: File,
    private val scanDir: (projectId: String) -> File?,
    val pageConcurrency: Int = System.getenv("YAPS_PAGE_CONCURRENCY")?.toIntOrNull()?.coerceIn(1, 32)
        // The GPU takes the tone pass, so pages overlap well: roughly one page per core.
        ?: Runtime.getRuntime().availableProcessors().coerceIn(2, 8),
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val context = Context(
        filesDir = File(appDir, "files").apply { mkdirs() },
        cacheDir = File(appDir, "cache").apply { mkdirs() },
    )
    val repository = ProjectRepository(scanDir)
    private val scheduler = PageProcessingScheduler(scope, Dispatchers.Default, pageConcurrency, allowActivePageBurst = false)
    val orchestrator = PagePipelineOrchestrator(
        context = context,
        projectRepository = repository,
        scheduler = scheduler,
        boxDetector = DocumentBoxDetector(),
        warpEngine = PerspectiveWarpEngine(),
        textUnskewEngine = TextUnskewEngine(),
        fingerEngine = FingerRemovalEngine(),
        filterEngine = DocumentFilterEngine(),
    )
    val pdfEncoder = AndroidPdfPageEncoder(repository, orchestrator, MrcCodecEngine())

    init {
        check(NativeCvBridge.ensureInitialized()) {
            "yaps_native.dll did not load (java.library.path=${System.getProperty("java.library.path")})"
        }
        check(NativeCvBridge.isOpenCvAvailable) { "OpenCV did not load" }
    }

    suspend fun processAll(
        projectId: String,
        options: ProcessOptions = ProcessOptions(),
        progress: (ProcessProgress) -> Unit = {},
    ): ProcessResult {
        val timings = linkedMapOf<String, Long>()
        suspend fun stage(name: String, enqueue: suspend () -> Unit) {
            val t = System.currentTimeMillis()
            enqueue()
            awaitIdle(name, progress)
            timings[name] = System.currentTimeMillis() - t
        }

        // Only real work: the phone's enqueuePendingBoxesForProject / enqueueProgressiveProcessedWarmup
        // also re-render pages whose 420 px editor thumbnail is missing, which a PC never has.
        stage("📐 Crop") {
            val pages = repository.loadManifest(projectId)?.activePages().orEmpty()
            for (page in pages.filter { it.crop.status != AsyncStageStatus.READY }) {
                orchestrator.enqueueAccurateBoxing(projectId, page.pageId, alsoRenderProcessed = false)
            }
        }
        if (options.straightenAll) stage("📏 Straighten") { orchestrator.enqueueTextUnskewAll(projectId, null) }
        if (options.detectFingersAll) {
            stage("🔍 Fingers") { orchestrator.enqueueFingerDetectAll(projectId, null, preserveManualMasks = true) }
        }
        var rendered = 0
        stage("🎨 Filters") {
            val tasks = repository.loadManifest(projectId)?.activePages().orEmpty().mapNotNull { page ->
                val hash = page.computePipelineHash()
                val fresh = page.processed.file != null && page.processed.pipelineHash == hash &&
                    repository.resolveReadableFile(projectId, page.processed.file!!)?.let { it.length() > 0 } == true
                if (fresh) return@mapNotNull null
                PageWorkTask(page.pageId, PageWorkStage.FILTER_RENDER, contentHash = hash) {
                    orchestrator.renderAndCommitProcessedNow(projectId, page.pageId, expectedHash = hash)
                }
            }
            rendered = tasks.size
            scheduler.enqueueBatch(tasks)
        }

        var pdf: File? = null
        if (options.exportPdf) {
            val t = System.currentTimeMillis()
            var assembleStart = 0L
            pdf = exportPdf(projectId) { p ->
                if (p.assembling && assembleStart == 0L) assembleStart = System.currentTimeMillis()
                progress(p)
            }
            val end = System.currentTimeMillis()
            timings["📄 PDF"] = end - t
            if (assembleStart > 0) timings["   of which assembling"] = end - assembleStart
        }
        orchestrator.clearEphemeralRefinedCache(projectId)
        return ProcessResult(rendered.coerceAtLeast(0), pdf, timings)
    }

    private suspend fun awaitIdle(label: String, progress: (ProcessProgress) -> Unit) {
        // enqueue* returns once tasks are queued; wait until the scheduler drains them.
        while (true) {
            val s = scheduler.activeBatchSummary.value
            val sp = s.stageProgress.values.fold(0 to 0) { acc, p -> (acc.first + p.done) to (acc.second + p.total) }
            progress(ProcessProgress(label, sp.first, sp.second))
            if (!s.isActive) break
            delay(250)
        }
        scheduler.activeBatchSummary.first { !it.isActive }
    }

    /** Same flow as the phone's Export tab: resumable, page-cached, then recorded in project.json. */
    suspend fun exportPdf(projectId: String, progress: (ProcessProgress) -> Unit = {}): File {
        val manifest = repository.loadManifest(projectId) ?: error("No project.json for $projectId")
        val pages = manifest.activePages()
        check(pages.isNotEmpty()) { "Scan has no pages" }
        val settings = manifest.defaultExportSettings
        val configHash = settings.configHash()
        val dir = scanDir(projectId) ?: error("No folder for $projectId")
        val cacheDir = File(dir, ".export_cache/$configHash").apply { mkdirs() }
        val fileName = sanitizeFileName(manifest.name) + ".pdf"
        val temp = File(context.cacheDir, "export_${projectId}_${System.nanoTime()}.pdf")
        val exporter = ResumablePdfExporter.create(
            pageEncoder = pdfEncoder.encoderForProject(projectId),
            checkpointStore = FileExportCheckpointStore(File(dir, ".export_cache")),
        )
        val request = ExportRequest(
            exportId = "exp_${projectId}_$configHash",
            pages = pages,
            settings = settings,
            cacheDir = cacheDir,
            outputFile = temp,
            documentTitle = manifest.name.ifBlank { "YAPS Document" },
            checkpointIntervalPages = 1,
            cleanCacheOnCompletion = true,
            encodeConcurrency = pageConcurrency,
        )
        exporter.export(request).collect { p ->
            progress(ProcessProgress("📄 PDF", p.completedPages, p.totalPages, assembling = p.phase == ExportPhase.ASSEMBLING_PDF))
        }
        check(temp.isFile && temp.length() > 0) { "PDF export produced no file" }
        val rel = "output/$fileName"
        val target = File(dir, rel).apply { parentFile.mkdirs() }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        repository.updateManifest(projectId) { m ->
            val record = ExportRecord(
                file = rel,
                createdAt = Instant.now().truncatedTo(ChronoUnit.MILLIS).toString(),
                profile = settings.profile,
                pageCount = pages.size,
                sizeBytes = target.length(),
            )
            m.copy(exports = m.exports.filterNot { it.file.equals(rel, ignoreCase = true) } + record)
        }
        File(dir, ".export_cache").deleteRecursively()
        return target
    }

    override fun close() {
        scope.cancel()
    }

    companion object {
        /** MasterFolderBridge.sanitizeFileName (phone naming for output/<name>.pdf). */
        fun sanitizeFileName(raw: String): String {
            val cleaned = raw.trim()
                .replace(Regex("[<>:\"/\\\\|?*\\u0000-\\u001F]"), "_")
                .replace(Regex("\\s+"), "_")
                .replace(Regex("_+"), "_")
                .trim('.', '_', ' ')
                .take(120)
            return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "document" else cleaned
        }

    }
}
