/*
 * Copyright 2026 YAPS Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.mathumaker.yaps.core.pdf

import io.github.mathumaker.yaps.core.model.ExportCheckpoint
import io.github.mathumaker.yaps.core.model.ExportSettings
import io.github.mathumaker.yaps.core.model.PageEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import javax.inject.Inject

/**
 * Encodes a single [PageEntry] into a PDF-ready [PdfPagePayload] for the requested [ExportSettings].
 * Implemented in `:app` wiring `:core:storage` and `:core:native-cv`.
 */
fun interface PdfPageEncoder {
    suspend fun encodePage(page: PageEntry, settings: ExportSettings): PdfPagePayload
}

/**
 * Persistence contract for crash-resumable [ExportCheckpoint] metadata.
 * Implemented via `:core:storage` or [FileExportCheckpointStore].
 */
interface ExportCheckpointStore {
    suspend fun loadCheckpoint(exportId: String): ExportCheckpoint?
    suspend fun saveCheckpoint(checkpoint: ExportCheckpoint)
    suspend fun clearCheckpoint(exportId: String)
}

/**
 * Atomic JSON file-backed [ExportCheckpointStore] storing checkpoints under [checkpointDir].
 */
class FileExportCheckpointStore(
    private val checkpointDir: File,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    },
) : ExportCheckpointStore {

    private fun fileFor(exportId: String): File {
        val safeId = buildString(exportId.length) {
            for (c in exportId) {
                append(if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_')
            }
        }
        return File(checkpointDir, "$safeId.checkpoint.json")
    }

    override suspend fun loadCheckpoint(exportId: String): ExportCheckpoint? {
        val file = fileFor(exportId)
        if (!file.isFile) return null
        return try {
            val content = file.readText(StandardCharsets.UTF_8)
            json.decodeFromString<ExportCheckpoint>(content)
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun saveCheckpoint(checkpoint: ExportCheckpoint) {
        checkpointDir.mkdirs()
        val target = fileFor(checkpoint.exportId)
        val temp = File(checkpointDir, "${target.name}.${System.nanoTime()}.tmp")
        try {
            val encoded = json.encodeToString(checkpoint)
            temp.writeText(encoded, StandardCharsets.UTF_8)
            try {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: IOException) {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    override suspend fun clearCheckpoint(exportId: String) {
        val file = fileFor(exportId)
        if (file.exists()) {
            file.delete()
        }
    }
}

enum class ExportPhase {
    PREPARING,
    RESUMING_CHECKPOINT,
    ENCODING_PAGES,
    ASSEMBLING_PDF,
    COMPLETED,
}

data class ExportProgress(
    val exportId: String,
    val phase: ExportPhase,
    val completedPages: Int,
    val totalPages: Int,
    val resumedFromCacheCount: Int = 0,
    val currentPageId: String? = null,
    val estimatedBytesWritten: Long = 0L,
    val outputFile: File? = null,
) {
    val fraction: Float
        get() = if (totalPages <= 0) 1f else (completedPages.toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
}

data class ExportRequest(
    val exportId: String,
    val pages: List<PageEntry>,
    val settings: ExportSettings,
    val cacheDir: File,
    val outputFile: File,
    val documentTitle: String = "YAPS Document",
    val checkpointIntervalPages: Int = 1,
    val cleanCacheOnCompletion: Boolean = false,
    /**
     * Maximum number of pages encoded at the same time in Phase 1. Each page is still encoded by
     * exactly one independent [PdfPageEncoder.encodePage] call, so the PDF bytes are identical for
     * any value; progress, checkpoints and the assembled page order stay strictly in page order.
     */
    val encodeConcurrency: Int = 1,
)

/**
 * Zero-cap, crash-resumable PDF export engine designed for 1 to 5,000+ page documents.
 *
 * Phase 1 encodes pages sequentially into atomic CRC-32 verified `.pgstream` files under
 * [ExportRequest.cacheDir] while updating [ExportCheckpointStore]. On restart after a crash
 * or process kill, previously encoded pages with matching `pipelineHash` and `configHash`
 * (including sample pages pre-warmed by [LivePdfSizeEstimator]) are skipped instantaneously.
 *
 * Phase 2 streams every cached `.pgstream` one page at a time through [StreamingPdfWriter]
 * into an atomic temp PDF before moving it into [ExportRequest.outputFile], maintaining O(1)
 * heap memory regardless of total page count.
 */
class ResumablePdfExporter private constructor(
    private val pageEncoder: PdfPageEncoder,
    private val checkpointStore: ExportCheckpointStore,
    private val ioDispatcher: CoroutineDispatcher,
) {

    @Inject
    constructor(
        pageEncoder: PdfPageEncoder,
        checkpointStore: ExportCheckpointStore,
    ) : this(pageEncoder, checkpointStore, Dispatchers.IO)

    fun export(request: ExportRequest): Flow<ExportProgress> = flow {
        require(request.pages.isNotEmpty()) { "Export requires at least one page" }
        val totalPages = request.pages.size
        val configHash = request.settings.configHash()
        val orderedPageIds = request.pages.map { it.pageId }
        val checkpointInterval = request.checkpointIntervalPages.coerceAtLeast(1)

        request.cacheDir.mkdirs()
        request.outputFile.parentFile?.mkdirs()

        emit(
            ExportProgress(
                exportId = request.exportId,
                phase = ExportPhase.PREPARING,
                completedPages = 0,
                totalPages = totalPages,
            ),
        )

        currentCoroutineContext().ensureActive()

        val existingCheckpoint = checkpointStore.loadCheckpoint(request.exportId)
            ?.takeIf { it.configHash == configHash }

        val completedSet = LinkedHashSet<String>(totalPages)
        if (existingCheckpoint != null && existingCheckpoint.completedPageIds.isNotEmpty()) {
            emit(
                ExportProgress(
                    exportId = request.exportId,
                    phase = ExportPhase.RESUMING_CHECKPOINT,
                    completedPages = 0,
                    totalPages = totalPages,
                    resumedFromCacheCount = existingCheckpoint.completedPageIds.size,
                ),
            )
        }

        // Phase 1: Page-by-page encoding into crash-safe .pgstream disk cache.
        var resumedFromCacheCount = 0
        var encodedSinceCheckpoint = 0

        suspend fun persistCheckpointNow() {
            checkpointStore.saveCheckpoint(
                ExportCheckpoint(
                    exportId = request.exportId,
                    outputFileName = request.outputFile.name,
                    settings = request.settings,
                    configHash = configHash,
                    orderedPageIds = orderedPageIds,
                    completedPageIds = completedSet.toList(),
                    updatedAt = Instant.now().toString(),
                ),
            )
        }

        val encodeConcurrency = request.encodeConcurrency.coerceAtLeast(1)
        // At most [encodeConcurrency] encodes RUN at once (the permit bounds bitmap memory), but up to
        // [lookahead] pages are queued behind the oldest uncommitted one, so one slow page no longer
        // idles the other workers (head-of-line blocking). Pages still commit strictly in order.
        val encodeGate = Semaphore(encodeConcurrency)
        val lookahead = encodeConcurrency * 4

        try {
            // Up to [encodeConcurrency] pages are encoded concurrently (each by its own encodePage
            // call writing its own .pgstream), but results are committed strictly in page order: a
            // page is only counted, checkpointed and reported after every earlier page has finished.
            coroutineScope {
                // Ordered window of (index, page, isCacheHit, encode job or null for cache hits).
                val window = ArrayDeque<PendingPage>()

                suspend fun commitOldest() {
                    val pending = window.removeFirst()
                    pending.job?.await()
                    currentCoroutineContext().ensureActive()
                    completedSet.add(pending.page.pageId)
                    if (pending.isCacheHit) {
                        resumedFromCacheCount++
                    } else {
                        encodedSinceCheckpoint++
                        if (encodedSinceCheckpoint >= checkpointInterval || pending.index == totalPages - 1) {
                            persistCheckpointNow()
                            encodedSinceCheckpoint = 0
                        }
                    }
                    emit(
                        ExportProgress(
                            exportId = request.exportId,
                            phase = ExportPhase.ENCODING_PAGES,
                            completedPages = pending.index + 1,
                            totalPages = totalPages,
                            resumedFromCacheCount = resumedFromCacheCount,
                            currentPageId = pending.page.pageId,
                        ),
                    )
                }

                for ((index, page) in request.pages.withIndex()) {
                    currentCoroutineContext().ensureActive()

                    val cacheFile = PageStreamSerializer.cacheFileFor(request.cacheDir, page.pageId)
                    val pipelineHash = page.computePipelineHash()

                    val isCacheHit = PageStreamSerializer.hasValidCache(
                        file = cacheFile,
                        expectedPipelineHash = pipelineHash,
                        expectedConfigHash = configHash,
                    )

                    val job = if (isCacheHit) {
                        null
                    } else {
                        async {
                            encodeGate.withPermit {
                                val payload = pageEncoder.encodePage(page, request.settings)
                                currentCoroutineContext().ensureActive()
                                request.cacheDir.mkdirs()
                                PageStreamSerializer.writeAtomic(
                                    targetFile = cacheFile,
                                    payload = payload,
                                    pipelineHash = pipelineHash,
                                    configHash = configHash,
                                )
                            }
                        }
                    }
                    window.addLast(PendingPage(index, page, isCacheHit, job))

                    // Commit finished cache hits immediately; otherwise keep at most [lookahead]
                    // encodes queued or running.
                    while (window.isNotEmpty() &&
                        (window.first().job == null || window.count { it.job != null } >= lookahead)
                    ) {
                        commitOldest()
                    }
                }
                while (window.isNotEmpty()) {
                    commitOldest()
                }
            }

            if (encodedSinceCheckpoint > 0) {
                persistCheckpointNow()
                encodedSinceCheckpoint = 0
            }
        } catch (t: Throwable) {
            if (encodedSinceCheckpoint > 0) {
                withContext(NonCancellable) {
                    runCatching { persistCheckpointNow() }
                }
            }
            throw t
        }

        // Phase 2: Stream cached .pgstream payloads directly through StreamingPdfWriter (O(1) RAM).
        request.outputFile.parentFile?.mkdirs()
        request.cacheDir.mkdirs()
        val tempPdfFile = File(
            request.outputFile.parentFile,
            "${request.outputFile.name}.${System.nanoTime()}.tmp",
        )
        val writeResult: PdfWriteResult = try {
            request.outputFile.parentFile?.mkdirs()
            FileOutputStream(tempPdfFile).use { fos ->
                StreamingPdfWriter(
                    outputStream = fos,
                    title = request.documentTitle,
                ).use { writer ->
                    for ((index, page) in request.pages.withIndex()) {
                        currentCoroutineContext().ensureActive()

                        val cacheFile = PageStreamSerializer.cacheFileFor(request.cacheDir, page.pageId)
                        val pipelineHash = page.computePipelineHash()
                        val payload = PageStreamSerializer.readOrNull(
                            file = cacheFile,
                            expectedPipelineHash = pipelineHash,
                            expectedConfigHash = configHash,
                        ) ?: pageEncoder.encodePage(page, request.settings).also { reencoded ->
                            currentCoroutineContext().ensureActive()
                            request.cacheDir.mkdirs()
                            PageStreamSerializer.writeAtomic(
                                targetFile = cacheFile,
                                payload = reencoded,
                                pipelineHash = pipelineHash,
                                configHash = configHash,
                            )
                        }
                        writer.addPage(payload)

                        emit(
                            ExportProgress(
                                exportId = request.exportId,
                                phase = ExportPhase.ASSEMBLING_PDF,
                                completedPages = index + 1,
                                totalPages = totalPages,
                                resumedFromCacheCount = resumedFromCacheCount,
                                currentPageId = page.pageId,
                                estimatedBytesWritten = writer.bytesWritten,
                            ),
                        )
                    }
                    writer.finish()
                }
            }
        } catch (t: Throwable) {
            tempPdfFile.delete()
            throw t
        }

        currentCoroutineContext().ensureActive()

        try {
            try {
                Files.move(
                    tempPdfFile.toPath(),
                    request.outputFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: IOException) {
                Files.move(
                    tempPdfFile.toPath(),
                    request.outputFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            tempPdfFile.delete()
            throw t
        }

        // Export succeeded — clear checkpoint and optionally clean cache files.
        withContext(NonCancellable) {
            checkpointStore.clearCheckpoint(request.exportId)
            if (request.cleanCacheOnCompletion) {
                for (page in request.pages) {
                    PageStreamSerializer.cacheFileFor(request.cacheDir, page.pageId).delete()
                }
            }
        }

        emit(
            ExportProgress(
                exportId = request.exportId,
                phase = ExportPhase.COMPLETED,
                completedPages = totalPages,
                totalPages = totalPages,
                resumedFromCacheCount = resumedFromCacheCount,
                estimatedBytesWritten = writeResult.totalBytes,
                outputFile = request.outputFile,
            ),
        )
    }.flowOn(ioDispatcher)

    private class PendingPage(
        val index: Int,
        val page: PageEntry,
        val isCacheHit: Boolean,
        val job: Deferred<Long>?,
    )

    companion object {
        fun create(
            pageEncoder: PdfPageEncoder,
            checkpointStore: ExportCheckpointStore,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): ResumablePdfExporter = ResumablePdfExporter(
            pageEncoder = pageEncoder,
            checkpointStore = checkpointStore,
            ioDispatcher = ioDispatcher,
        )
    }
}
