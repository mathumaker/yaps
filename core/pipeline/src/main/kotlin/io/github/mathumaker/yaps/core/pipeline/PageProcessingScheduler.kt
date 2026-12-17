/*
 * Copyright 2026 YAPS Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.mathumaker.yaps.core.pipeline

import io.github.mathumaker.yaps.core.model.PageWorkStage
import io.github.mathumaker.yaps.core.model.PageWorkStatus
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Singleton

/**
 * Scheduling priority tiers for per-page background processing.
 * Lower [rank] values are always dequeued ahead of higher ranks.
 */
enum class PriorityTier(val rank: Int) {
    /** Tier 0: Currently focused/visible page in the editor viewport. */
    ACTIVE_PAGE(0),

    /** Tier 1: Immediately adjacent pages (`i - 1`, `i + 1`) for instant swipe readiness. */
    ADJACENT_PAGE(1),

    /** Tier 2: Background batch operations (e.g., Apply Filter to All 1,000 pages). */
    BACKGROUND_BATCH(2),
}

/**
 * Explicit lifecycle state of an individual page processing task.
 */
enum class PageJobState {
    QUEUED,
    RUNNING,
    READY,
    FAILED,
    CANCELLED,
}

/**
 * Detailed snapshot of a page's latest scheduling state, priority, and stage.
 */
data class PageJobSnapshot(
    val pageId: String,
    val stage: PageWorkStage,
    val state: PageJobState,
    val priority: PriorityTier,
    val revision: Long,
    val error: String? = null,
)

/**
 * Aggregate non-blocking progress summary across all queued, running, and recently finished tasks.
 */
data class BatchProgressSummary(
    val queuedCount: Int = 0,
    val runningCount: Int = 0,
    val completedCount: Int = 0,
    val failedCount: Int = 0,
    val totalCount: Int = 0,
    val activeStages: Set<PageWorkStage> = emptySet(),
    /** Per-stage counts since the scheduler last went idle (one task == one page for that stage). */
    val stageProgress: Map<PageWorkStage, StageProgress> = emptyMap(),
) {
    val isActive: Boolean get() = queuedCount > 0 || runningCount > 0

    /**
     * The stage the badge headlines: the earliest pipeline stage that still has work, so the label
     * walks Boxing -> Unskew -> Fingers -> Cleanup -> Filters -> Export as the batch progresses.
     */
    val headlineStage: PageWorkStage?
        get() = PageWorkStage.entries.firstOrNull { (stageProgress[it]?.pending ?: 0) > 0 }

    val pendingCount: Int get() = queuedCount + runningCount
    val fractionComplete: Float
        get() = if (totalCount <= 0) {
            1f
        } else {
            ((completedCount + failedCount).toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
        }
}

/** Pages finished vs total for one pipeline stage. [pending] = queued + running. */
data class StageProgress(
    val done: Int = 0,
    val failed: Int = 0,
    val pending: Int = 0,
    val running: Int = 0,
) {
    val total: Int get() = done + failed + pending
}

/**
 * Descriptor for submitting work to [PageProcessingScheduler].
 *
 * @property pageId Unique page identifier.
 * @property stage Processing stage being executed.
 * @property contentHash Optional pipeline hash for exact deduplication. If non-null and identical
 *   to an already queued or running task for `(pageId, stage)`, submission is deduplicated and the
 *   existing task's [Deferred] is returned. If null or different, any stale queued/running work
 *   for `(pageId, stage)` is cancelled and superseded.
 * @property basePriority Fallback tier when [pageId] is not currently the active or adjacent viewport page.
 * @property work Suspending processing block executed on the bounded worker pool.
 */
data class PageWorkTask(
    val pageId: String,
    val stage: PageWorkStage,
    val contentHash: String? = null,
    val basePriority: PriorityTier = PriorityTier.BACKGROUND_BATCH,
    val work: suspend () -> Unit,
)

/**
 * Cancellation exception used when an older in-flight task is replaced by a newer user edit.
 */
class TaskSupersededException(pageId: String, stage: PageWorkStage) :
    CancellationException("Superseded stale $stage task for page $pageId")

/**
 * Priority-queued, bounded-concurrency per-page asynchronous processing engine.
 *
 * Guarantees:
 * - **Strict Priority Preemption**: Tier 0 (`ACTIVE_PAGE`) always dequeues before Tier 1
 *   (`ADJACENT_PAGE`) and Tier 2 (`BACKGROUND_BATCH`).
 * - **Dynamic Priority Promotion**: [updateViewportFocus] immediately promotes the newly
 *   focused page (and its `i ± 1` neighbors) ahead of older queued batch pages.
 * - **Bounded Concurrency**: At most [maxConcurrency] workers run concurrently (default 2),
 *   preventing OOM and UI jank even on 1,000-page batches, and at most one worker runs per
 *   `pageId` at a time to prevent concurrent file races on the same page.
 * - **Failure Isolation**: An exception on one page marks only that page `FAILED` and never
 *   cancels or blocks sibling pages.
 * - **Deduplication & Supersedence**: Identical `contentHash` submissions are deduplicated;
 *   modified edits cancel stale queued or in-flight work immediately.
 */
class PageProcessingScheduler(
    private val scope: CoroutineScope,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    val allowActivePageBurst: Boolean = false,
) {
    init {
        require(maxConcurrency >= 1) { "maxConcurrency must be >= 1, got $maxConcurrency" }
    }

    private val lock = Any()

    private var sequenceCounter = 0L
    private var revisionCounter = 0L

    private var activePageId: String? = null
    private var adjacentPageIds: Set<String> = emptySet()
    // Stages the screen the user is on needs (e.g. Refine -> boxing/unskew/fingers). Empty = no preference.
    private var focusedStages: Set<PageWorkStage> = emptySet()

    private val pendingQueue = ArrayList<ScheduledTask>()
    private val runningTasks = LinkedHashMap<TaskKey, RunningEntry>()
    private val runningPageIds = HashSet<String>()
    private var activeWorkerCount = 0

    private var batchCompletedCount = 0
    private var batchFailedCount = 0
    // Distinct page ids per stage (a page re-rendered 5x during editing still counts as 1 page).
    private val stageCompletedPages = HashMap<PageWorkStage, HashSet<String>>()
    private val stageFailedPages = HashMap<PageWorkStage, HashSet<String>>()

    private val latestPageSnapshots = LinkedHashMap<String, PageJobSnapshot>()

    private val _pageStatuses = MutableStateFlow<Map<String, PageWorkStatus>>(emptyMap())
    val pageStatuses: StateFlow<Map<String, PageWorkStatus>> = _pageStatuses.asStateFlow()

    private val _pageJobStates = MutableStateFlow<Map<String, PageJobSnapshot>>(emptyMap())
    val pageJobStates: StateFlow<Map<String, PageJobSnapshot>> = _pageJobStates.asStateFlow()

    private val _activeBatchSummary = MutableStateFlow(BatchProgressSummary())
    val activeBatchSummary: StateFlow<BatchProgressSummary> = _activeBatchSummary.asStateFlow()

    private val _transitions = MutableSharedFlow<PageJobSnapshot>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Non-conflated stream of every per-page lifecycle transition (`QUEUED -> RUNNING -> READY/FAILED/CANCELLED`). */
    val transitions: SharedFlow<PageJobSnapshot> = _transitions.asSharedFlow()

    /**
     * Submits a single page processing task.
     */
    fun enqueue(
        pageId: String,
        stage: PageWorkStage,
        contentHash: String? = null,
        priority: PriorityTier = PriorityTier.BACKGROUND_BATCH,
        work: suspend () -> Unit,
    ): Deferred<Result<Unit>> = enqueue(
        PageWorkTask(
            pageId = pageId,
            stage = stage,
            contentHash = contentHash,
            basePriority = priority,
            work = work,
        ),
    )

    /**
     * Submits a single [PageWorkTask] with deduplication / mid-flight supersedence.
     */
    fun enqueue(task: PageWorkTask): Deferred<Result<Unit>> {
        return enqueueBatch(listOf(task)).first()
    }

    /**
     * Atomically enqueues a batch of [tasks] under the scheduler lock before waking workers,
     * ensuring the focused Tier-0 page is immediately selected first even when submitted in the
     * middle or end of a large batch.
     */
    fun enqueueBatch(tasks: List<PageWorkTask>): List<Deferred<Result<Unit>>> {
        if (tasks.isEmpty()) return emptyList()
        val deferreds = ArrayList<Deferred<Result<Unit>>>(tasks.size)
        val emittedSnapshots = ArrayList<PageJobSnapshot>(tasks.size)
        val jobsToCancel = ArrayList<Pair<Job, CancellationException>>()
        val jobsToStart: List<Job>

        synchronized(lock) {
            if (pendingQueue.isEmpty() && runningTasks.isEmpty()) {
                resetBatchCountersLocked()
            }

            for (task in tasks) {
                val deferred = enqueueSingleLocked(task, emittedSnapshots, jobsToCancel)
                deferreds.add(deferred)
            }

            jobsToStart = dispatchLocked()
            publishStateLocked()
        }

        for ((job, cause) in jobsToCancel) {
            job.cancel(cause)
        }
        for (snap in emittedSnapshots) {
            _transitions.tryEmit(snap)
        }
        for (job in jobsToStart) {
            job.start()
        }
        return deferreds
    }

    /**
     * Dynamically updates the viewport focus so the newly active page immediately jumps to Tier 0
     * and its adjacent neighbors (`i ± 1`) jump to Tier 1 ahead of older queued batch pages.
     */
    fun updateViewportFocus(
        activePageId: String?,
        adjacentPageIds: Set<String> = emptySet(),
    ) {
        val jobsToStart: List<Job>
        synchronized(lock) {
            this.activePageId = activePageId
            this.adjacentPageIds = if (activePageId == null) {
                adjacentPageIds.toSet()
            } else {
                adjacentPageIds - activePageId
            }

            var changed = false
            for (queued in pendingQueue) {
                val updatedPriority = resolveEffectivePriorityLocked(queued.pageId, queued.basePriority)
                if (updatedPriority != queued.effectivePriority) {
                    queued.effectivePriority = updatedPriority
                    val currentSnap = latestPageSnapshots[queued.pageId]
                    if (currentSnap != null && currentSnap.revision == queued.revision && currentSnap.state == PageJobState.QUEUED) {
                        latestPageSnapshots[queued.pageId] = currentSnap.copy(priority = updatedPriority)
                    }
                    changed = true
                }
            }
            jobsToStart = dispatchLocked()
            if (changed || jobsToStart.isNotEmpty()) {
                publishStateLocked()
            }
        }
        for (job in jobsToStart) {
            job.start()
        }
    }

    /**
     * Tells the scheduler which pipeline stages the user's current screen depends on. After the
     * current page (always first), queued work for these stages runs before every other stage, so
     * e.g. finger detection in Refine is never stuck behind a backlog of filter renders. Within a
     * class, earlier pipeline stages run first (their results invalidate later ones anyway).
     * An empty set means no stage preference.
     */
    fun updateStageFocus(stages: Set<PageWorkStage>) {
        val jobsToStart: List<Job>
        synchronized(lock) {
            if (stages == focusedStages) return
            focusedStages = stages.toSet()
            jobsToStart = dispatchLocked()
            if (jobsToStart.isNotEmpty()) publishStateLocked()
        }
        for (job in jobsToStart) {
            job.start()
        }
    }

    /**
     * Cancels queued and/or in-flight work for [pageId]. If [stage] is null, cancels all stages
     * for [pageId]; otherwise cancels only the matching [stage].
     */
    fun cancelPage(pageId: String, stage: PageWorkStage? = null) {
        val cancelledSnapshots = ArrayList<PageJobSnapshot>()
        val jobsToCancel = ArrayList<Job>()

        synchronized(lock) {
            // 1. Remove matching queued tasks.
            val iter = pendingQueue.iterator()
            while (iter.hasNext()) {
                val q = iter.next()
                if (q.pageId == pageId && (stage == null || q.stage == stage)) {
                    iter.remove()
                    q.explicitlyCancelled = true
                    q.deferred.cancel(CancellationException("Cancelled $stage for page $pageId"))
                    if (!hasOtherActiveWorkForPageLocked(pageId)) {
                        val snap = PageJobSnapshot(
                            pageId = q.pageId,
                            stage = q.stage,
                            state = PageJobState.CANCELLED,
                            priority = q.effectivePriority,
                            revision = q.revision,
                        )
                        latestPageSnapshots[q.pageId] = snap
                        cancelledSnapshots.add(snap)
                    }
                }
            }

            // 2. Cancel matching running tasks.
            for ((key, entry) in runningTasks) {
                if (key.pageId == pageId && (stage == null || key.stage == stage)) {
                    entry.task.explicitlyCancelled = true
                    jobsToCancel.add(entry.job)
                }
            }

            publishStateLocked()
        }

        for (job in jobsToCancel) {
            job.cancel(CancellationException("Cancelled page $pageId"))
        }
        for (snap in cancelledSnapshots) {
            _transitions.tryEmit(snap)
        }
    }

    /**
     * Cancels every queued and running task across all pages. The scheduler remains usable for
     * subsequent submissions.
     */
    fun cancelAll() {
        val cancelledSnapshots = ArrayList<PageJobSnapshot>()
        val jobsToCancel = ArrayList<Job>()

        synchronized(lock) {
            for (q in pendingQueue) {
                q.explicitlyCancelled = true
                q.deferred.cancel(CancellationException("Scheduler cancelled all tasks"))
                val snap = PageJobSnapshot(
                    pageId = q.pageId,
                    stage = q.stage,
                    state = PageJobState.CANCELLED,
                    priority = q.effectivePriority,
                    revision = q.revision,
                )
                latestPageSnapshots[q.pageId] = snap
                cancelledSnapshots.add(snap)
            }
            pendingQueue.clear()

            for (entry in runningTasks.values) {
                entry.task.explicitlyCancelled = true
                jobsToCancel.add(entry.job)
            }

            publishStateLocked()
        }

        for (job in jobsToCancel) {
            job.cancel(CancellationException("Scheduler cancelled all tasks"))
        }
        for (snap in cancelledSnapshots) {
            _transitions.tryEmit(snap)
        }
    }

    /**
     * Clears non-active (`READY`, `FAILED`, `CANCELLED`) page status entries while keeping
     * currently queued/running entries intact.
     */
    fun clearFinishedStatuses() {
        synchronized(lock) {
            val iter = latestPageSnapshots.entries.iterator()
            while (iter.hasNext()) {
                val state = iter.next().value.state
                if (state != PageJobState.QUEUED && state != PageJobState.RUNNING) {
                    iter.remove()
                }
            }
            if (pendingQueue.isEmpty() && runningTasks.isEmpty()) {
                resetBatchCountersLocked()
            }
            publishStateLocked()
        }
    }

    private fun resetBatchCountersLocked() {
        batchCompletedCount = 0
        batchFailedCount = 0
        stageCompletedPages.clear()
        stageFailedPages.clear()
    }

    private fun enqueueSingleLocked(
        task: PageWorkTask,
        emittedSnapshots: MutableList<PageJobSnapshot>,
        jobsToCancel: MutableList<Pair<Job, CancellationException>>,
    ): Deferred<Result<Unit>> {
        val key = TaskKey(task.pageId, task.stage)
        val effectivePriority = resolveEffectivePriorityLocked(task.pageId, task.basePriority)

        // Check queued tasks for deduplication or supersedence.
        val existingQueuedIdx = pendingQueue.indexOfFirst { it.key == key }
        if (existingQueuedIdx >= 0) {
            val existing = pendingQueue[existingQueuedIdx]
            if (task.contentHash != null && existing.contentHash == task.contentHash) {
                if (effectivePriority.rank < existing.effectivePriority.rank) {
                    existing.effectivePriority = effectivePriority
                    val snap = latestPageSnapshots[existing.pageId]
                    if (snap != null && snap.revision == existing.revision) {
                        latestPageSnapshots[existing.pageId] = snap.copy(priority = effectivePriority)
                    }
                }
                return existing.deferred
            } else {
                // Supersede stale queued task.
                pendingQueue.removeAt(existingQueuedIdx)
                existing.superseded = true
                existing.deferred.cancel(TaskSupersededException(task.pageId, task.stage))
            }
        }

        // Check currently running task for deduplication or mid-flight cancellation.
        val existingRunning = runningTasks[key]
        if (existingRunning != null && !existingRunning.task.superseded && !existingRunning.task.explicitlyCancelled) {
            if (task.contentHash != null && existingRunning.task.contentHash == task.contentHash) {
                return existingRunning.task.deferred
            } else {
                existingRunning.task.superseded = true
                jobsToCancel.add(existingRunning.job to TaskSupersededException(task.pageId, task.stage))
            }
        }

        val scheduled = ScheduledTask(
            key = key,
            pageId = task.pageId,
            stage = task.stage,
            contentHash = task.contentHash,
            basePriority = task.basePriority,
            effectivePriority = effectivePriority,
            sequence = ++sequenceCounter,
            revision = ++revisionCounter,
            work = task.work,
        )
        pendingQueue.add(scheduled)

        val queuedSnapshot = PageJobSnapshot(
            pageId = scheduled.pageId,
            stage = scheduled.stage,
            state = PageJobState.QUEUED,
            priority = scheduled.effectivePriority,
            revision = scheduled.revision,
        )
        latestPageSnapshots[scheduled.pageId] = queuedSnapshot
        emittedSnapshots.add(queuedSnapshot)
        return scheduled.deferred
    }

    private fun dispatchLocked(): List<Job> {
        val jobsToStart = ArrayList<Job>()
        while (true) {
            val next = (if (activeWorkerCount < maxConcurrency) {
                pollNextRunnableLocked(activeOnly = false)
            } else if (
                allowActivePageBurst &&
                activeWorkerCount < maxConcurrency + 1 &&
                activePageId != null &&
                activePageId !in runningPageIds
            ) {
                pollNextRunnableLocked(activeOnly = true)
            } else {
                null
            }) ?: break
            activeWorkerCount++
            runningPageIds.add(next.pageId)

            val job = scope.launch(workerDispatcher, start = CoroutineStart.LAZY) {
                executeTask(next)
            }
            runningTasks[next.key] = RunningEntry(next, job)
            job.invokeOnCompletion { cause ->
                // Defensive slot release if the coroutine is cancelled before entering executeTask.
                finalizeTaskIfNeeded(
                    task = next,
                    outcome = TaskOutcome.Cancelled(cause as? CancellationException),
                )
            }
            jobsToStart.add(job)
        }
        return jobsToStart
    }

    private suspend fun executeTask(task: ScheduledTask) {
        var outcome: TaskOutcome = TaskOutcome.Cancelled(null)
        try {
            // Check cancellation before transitioning to RUNNING.
            if (task.superseded || task.explicitlyCancelled || !currentCoroutineContext().isActive) {
                throw CancellationException("Task ${task.pageId}:${task.stage} cancelled before execution")
            }

            val runningSnap: PageJobSnapshot
            synchronized(lock) {
                if (task.superseded || task.explicitlyCancelled) {
                    throw CancellationException("Task ${task.pageId}:${task.stage} cancelled before execution")
                }
                runningSnap = PageJobSnapshot(
                    pageId = task.pageId,
                    stage = task.stage,
                    state = PageJobState.RUNNING,
                    priority = task.effectivePriority,
                    revision = task.revision,
                )
                latestPageSnapshots[task.pageId] = runningSnap
                publishStateLocked()
            }
            _transitions.tryEmit(runningSnap)

            task.work()
            outcome = TaskOutcome.Succeeded
        } catch (ce: CancellationException) {
            outcome = TaskOutcome.Cancelled(ce)
            throw ce
        } catch (e: Exception) {
            outcome = TaskOutcome.Failed(e)
        } finally {
            finalizeTaskIfNeeded(task, outcome)
        }
    }

    private fun finalizeTaskIfNeeded(task: ScheduledTask, outcome: TaskOutcome) {
        if (!task.finalized.compareAndSet(false, true)) return

        var emittedSnap: PageJobSnapshot? = null
        val nextJobsToStart: List<Job>
        synchronized(lock) {
            val currentRunning = runningTasks[task.key]
            if (currentRunning?.task?.revision == task.revision) {
                runningTasks.remove(task.key)
            }
            runningPageIds.remove(task.pageId)
            activeWorkerCount = (activeWorkerCount - 1).coerceAtLeast(0)

            val hasNewerQueuedForPage = pendingQueue.any { it.pageId == task.pageId }
            when (outcome) {
                TaskOutcome.Succeeded -> {
                    batchCompletedCount++
                    stageCompletedPages.getOrPut(task.stage) { HashSet() }.add(task.pageId)
                    stageFailedPages[task.stage]?.remove(task.pageId)
                    if (!hasNewerQueuedForPage && latestPageSnapshots[task.pageId]?.revision == task.revision) {
                        val snap = PageJobSnapshot(
                            pageId = task.pageId,
                            stage = task.stage,
                            state = PageJobState.READY,
                            priority = task.effectivePriority,
                            revision = task.revision,
                        )
                        latestPageSnapshots[task.pageId] = snap
                        emittedSnap = snap
                    }
                    task.deferred.complete(Result.success(Unit))
                }

                is TaskOutcome.Failed -> {
                    batchFailedCount++
                    stageFailedPages.getOrPut(task.stage) { HashSet() }.add(task.pageId)
                    stageCompletedPages[task.stage]?.remove(task.pageId)
                    val message = outcome.error.message?.takeIf { it.isNotBlank() }
                        ?: outcome.error::class.java.simpleName
                    if (!hasNewerQueuedForPage && latestPageSnapshots[task.pageId]?.revision == task.revision) {
                        val snap = PageJobSnapshot(
                            pageId = task.pageId,
                            stage = task.stage,
                            state = PageJobState.FAILED,
                            priority = task.effectivePriority,
                            revision = task.revision,
                            error = message,
                        )
                        latestPageSnapshots[task.pageId] = snap
                        emittedSnap = snap
                    }
                    task.deferred.complete(Result.failure(outcome.error))
                }

                is TaskOutcome.Cancelled -> {
                    if (!task.superseded && !hasNewerQueuedForPage &&
                        latestPageSnapshots[task.pageId]?.revision == task.revision
                    ) {
                        val snap = PageJobSnapshot(
                            pageId = task.pageId,
                            stage = task.stage,
                            state = PageJobState.CANCELLED,
                            priority = task.effectivePriority,
                            revision = task.revision,
                        )
                        latestPageSnapshots[task.pageId] = snap
                        emittedSnap = snap
                    }
                    task.deferred.cancel(
                        outcome.cause ?: CancellationException("Task ${task.pageId}:${task.stage} cancelled"),
                    )
                }
            }

            nextJobsToStart = dispatchLocked()
            publishStateLocked()
        }

        emittedSnap?.let { _transitions.tryEmit(it) }
        for (job in nextJobsToStart) {
            job.start()
        }
    }

    private fun pollNextRunnableLocked(activeOnly: Boolean = false): ScheduledTask? {
        var bestIdx = -1
        var best: ScheduledTask? = null
        val focused = activePageId
        for (i in pendingQueue.indices) {
            val candidate = pendingQueue[i]
            if (candidate.pageId in runningPageIds) continue
            if (activeOnly) {
                if (candidate.effectivePriority != PriorityTier.ACTIVE_PAGE) continue
                if (focused != null && candidate.pageId != focused) continue
            }
            if (best == null || runsBefore(candidate, best)) {
                best = candidate
                bestIdx = i
            }
        }
        return if (bestIdx >= 0) pendingQueue.removeAt(bestIdx) else null
    }

    /**
     * Dequeue order: (1) the current page, (2) stages the current screen needs, (3) viewport tier
     * (adjacent before background), (4) pipeline stage order, (5) submission order. With no stage
     * focus this is exactly the old tier-then-FIFO order except that, between tasks of the same
     * tier, an earlier pipeline stage (whose result would invalidate a later one) goes first.
     */
    private fun runsBefore(a: ScheduledTask, b: ScheduledTask): Boolean {
        val aActive = a.effectivePriority == PriorityTier.ACTIVE_PAGE
        val bActive = b.effectivePriority == PriorityTier.ACTIVE_PAGE
        if (aActive != bActive) return aActive
        if (!aActive) {
            val aFocus = focusedStages.isEmpty() || a.stage in focusedStages
            val bFocus = focusedStages.isEmpty() || b.stage in focusedStages
            if (aFocus != bFocus) return aFocus
            if (a.effectivePriority.rank != b.effectivePriority.rank) {
                return a.effectivePriority.rank < b.effectivePriority.rank
            }
        }
        if (a.stage != b.stage) return a.stage.ordinal < b.stage.ordinal
        return a.sequence < b.sequence
    }

    private fun resolveEffectivePriorityLocked(pageId: String, basePriority: PriorityTier): PriorityTier {
        val focused = activePageId
        if (focused != null) {
            // Strict viewport-driven preemption: whenever the editor has an active page,
            // ONLY that page gets Tier-0 and ONLY its i±1 neighbors get Tier-1. Previously
            // focused or bulk-enqueued pages dynamically demote to Tier-2 so current-page edits
            // always jump straight to the front of every queue.
            return when {
                pageId == focused -> PriorityTier.ACTIVE_PAGE
                pageId in adjacentPageIds -> PriorityTier.ADJACENT_PAGE
                else -> PriorityTier.BACKGROUND_BATCH
            }
        }
        return basePriority
    }

    private fun hasOtherActiveWorkForPageLocked(pageId: String): Boolean {
        return pendingQueue.any { it.pageId == pageId } || runningPageIds.contains(pageId)
    }

    private fun publishStateLocked() {
        val jobMap = LinkedHashMap<String, PageJobSnapshot>(latestPageSnapshots.size)
        val statusMap = LinkedHashMap<String, PageWorkStatus>(latestPageSnapshots.size)
        for ((pageId, snap) in latestPageSnapshots) {
            jobMap[pageId] = snap
            statusMap[pageId] = snap.toPageWorkStatus()
        }

        val activeStages = LinkedHashSet<PageWorkStage>()
        for (q in pendingQueue) activeStages.add(q.stage)
        for (r in runningTasks.values) activeStages.add(r.task.stage)

        val queued = pendingQueue.size
        val running = runningTasks.size
        val total = queued + running + batchCompletedCount + batchFailedCount

        val pendingByStage = HashMap<PageWorkStage, HashSet<String>>()
        val runningByStage = HashMap<PageWorkStage, HashSet<String>>()
        for (q in pendingQueue) pendingByStage.getOrPut(q.stage) { HashSet() }.add(q.pageId)
        for (r in runningTasks.values) {
            val s = r.task.stage
            pendingByStage.getOrPut(s) { HashSet() }.add(r.task.pageId)
            runningByStage.getOrPut(s) { HashSet() }.add(r.task.pageId)
        }
        val stageProgress = LinkedHashMap<PageWorkStage, StageProgress>()
        for (stage in PageWorkStage.entries) {
            val pendingPages = pendingByStage[stage] ?: emptySet<String>()
            // A page that finished earlier but was re-queued (edit) counts as pending, not done.
            val p = StageProgress(
                done = stageCompletedPages[stage]?.count { it !in pendingPages } ?: 0,
                failed = stageFailedPages[stage]?.count { it !in pendingPages } ?: 0,
                pending = pendingPages.size,
                running = runningByStage[stage]?.size ?: 0,
            )
            if (p.total > 0) stageProgress[stage] = p
        }

        _pageJobStates.value = jobMap
        _pageStatuses.value = statusMap
        _activeBatchSummary.value = BatchProgressSummary(
            queuedCount = queued,
            runningCount = running,
            completedCount = batchCompletedCount,
            failedCount = batchFailedCount,
            totalCount = total,
            activeStages = activeStages,
            stageProgress = stageProgress,
        )
    }

    private fun PageJobSnapshot.toPageWorkStatus(): PageWorkStatus = when (state) {
        PageJobState.QUEUED, PageJobState.RUNNING -> PageWorkStatus(
            pageId = pageId,
            stage = stage,
            inProgress = true,
            error = null,
        )

        PageJobState.READY, PageJobState.CANCELLED -> PageWorkStatus(
            pageId = pageId,
            stage = null,
            inProgress = false,
            error = null,
        )

        PageJobState.FAILED -> PageWorkStatus(
            pageId = pageId,
            stage = stage,
            inProgress = false,
            error = error,
        )
    }

    private data class TaskKey(
        val pageId: String,
        val stage: PageWorkStage,
    )

    private class ScheduledTask(
        val key: TaskKey,
        val pageId: String,
        val stage: PageWorkStage,
        val contentHash: String?,
        val basePriority: PriorityTier,
        var effectivePriority: PriorityTier,
        val sequence: Long,
        val revision: Long,
        val work: suspend () -> Unit,
    ) {
        val deferred = CompletableDeferred<Result<Unit>>()
        val finalized = AtomicBoolean(false)

        @Volatile
        var superseded: Boolean = false

        @Volatile
        var explicitlyCancelled: Boolean = false
    }

    private data class RunningEntry(
        val task: ScheduledTask,
        val job: Job,
    )

    private sealed class TaskOutcome {
        data object Succeeded : TaskOutcome()
        data class Failed(val error: Exception) : TaskOutcome()
        data class Cancelled(val cause: CancellationException?) : TaskOutcome()
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENCY: Int = 2
    }
}

@Module
@InstallIn(SingletonComponent::class)
object PipelineModule {
    @Provides
    @Singleton
    fun providePageProcessingScheduler(): PageProcessingScheduler {
        val schedulerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        return PageProcessingScheduler(
            scope = schedulerScope,
            workerDispatcher = Dispatchers.Default,
            maxConcurrency = PageProcessingScheduler.DEFAULT_MAX_CONCURRENCY,
            allowActivePageBurst = true,
        )
    }
}
