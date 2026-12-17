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

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.PageWorkStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class PageProcessingSchedulerTest {

    @Test
    fun tier0ActivePage_preemptsLowerPriorityQueuedBatchPages() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 1,
        )

        val executionOrder = Collections.synchronizedList(mutableListOf<String>())
        val blockerStarted = CompletableDeferred<Unit>()
        val releaseBlocker = CompletableDeferred<Unit>()

        // Occupy the single worker slot with an initial running page.
        val blocker = scheduler.enqueue(
            pageId = "page_0",
            stage = PageWorkStage.FILTER_RENDER,
            priority = PriorityTier.BACKGROUND_BATCH,
        ) {
            blockerStarted.complete(Unit)
            releaseBlocker.await()
            executionOrder.add("page_0")
        }
        testScheduler.runCurrent()
        blockerStarted.await()

        // Queue several Tier-2 batch pages, then a Tier-1 adjacent page, then a Tier-0 active page.
        val batchDeferreds = (1..5).map { i ->
            scheduler.enqueue(
                pageId = "batch_$i",
                stage = PageWorkStage.FILTER_RENDER,
                priority = PriorityTier.BACKGROUND_BATCH,
            ) {
                executionOrder.add("batch_$i")
            }
        }
        val adjacentDeferred = scheduler.enqueue(
            pageId = "adjacent_page",
            stage = PageWorkStage.FILTER_RENDER,
            priority = PriorityTier.ADJACENT_PAGE,
        ) {
            executionOrder.add("adjacent_page")
        }
        val activeDeferred = scheduler.enqueue(
            pageId = "active_page",
            stage = PageWorkStage.FILTER_RENDER,
            priority = PriorityTier.ACTIVE_PAGE,
        ) {
            executionOrder.add("active_page")
        }

        // Release blocker and let all queued work finish.
        releaseBlocker.complete(Unit)
        advanceUntilIdle()

        assertThat(blocker.await().isSuccess).isTrue()
        assertThat(activeDeferred.await().isSuccess).isTrue()
        assertThat(adjacentDeferred.await().isSuccess).isTrue()
        batchDeferreds.forEach { assertThat(it.await().isSuccess).isTrue() }

        assertThat(executionOrder).containsExactly(
            "page_0",
            "active_page",
            "adjacent_page",
            "batch_1",
            "batch_2",
            "batch_3",
            "batch_4",
            "batch_5",
        ).inOrder()
    }

    @Test
    fun updateViewportFocus_dynamicallyPromotesPage15AheadOfPages3To14() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 2,
        )

        val executionOrder = Collections.synchronizedList(mutableListOf<String>())
        val firstTwoStarted = AtomicInteger(0)
        val bothRunning = CompletableDeferred<Unit>()
        val releaseFirstTwo = CompletableDeferred<Unit>()

        val tasks = (1..20).map { i ->
            val id = "page_$i"
            PageWorkTask(
                pageId = id,
                stage = PageWorkStage.FILTER_RENDER,
                basePriority = PriorityTier.BACKGROUND_BATCH,
            ) {
                if (i <= 2) {
                    if (firstTwoStarted.incrementAndGet() == 2) {
                        bothRunning.complete(Unit)
                    }
                    releaseFirstTwo.await()
                }
                executionOrder.add(id)
            }
        }

        val deferreds = scheduler.enqueueBatch(tasks)
        testScheduler.runCurrent()
        bothRunning.await()

        // User swipes straight to Page 15 while Pages 3..20 are sitting in the queue!
        scheduler.updateViewportFocus(
            activePageId = "page_15",
            adjacentPageIds = setOf("page_14", "page_16"),
        )

        // Verify queued priority snapshot immediately reflects promotion.
        val jobStates = scheduler.pageJobStates.value
        assertThat(jobStates["page_15"]?.priority).isEqualTo(PriorityTier.ACTIVE_PAGE)
        assertThat(jobStates["page_14"]?.priority).isEqualTo(PriorityTier.ADJACENT_PAGE)
        assertThat(jobStates["page_16"]?.priority).isEqualTo(PriorityTier.ADJACENT_PAGE)
        assertThat(jobStates["page_3"]?.priority).isEqualTo(PriorityTier.BACKGROUND_BATCH)

        releaseFirstTwo.complete(Unit)
        advanceUntilIdle()
        deferreds.awaitAll()

        // Pages 1 & 2 were already running; right after them, page_15 MUST jump ahead of 3..13,
        // followed by adjacent neighbors page_14 and page_16!
        val afterInitialTwo = executionOrder.drop(2)
        assertThat(afterInitialTwo[0]).isEqualTo("page_15")
        assertThat(afterInitialTwo.subList(1, 3)).containsExactly("page_14", "page_16").inOrder()
        assertThat(afterInitialTwo.indexOf("page_15")).isLessThan(afterInitialTwo.indexOf("page_3"))
        assertThat(afterInitialTwo.indexOf("page_16")).isLessThan(afterInitialTwo.indexOf("page_3"))
    }

    @Test
    fun perPageLifecycleTransitions_cleanlyFollowQueuedRunningReady() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 1,
        )

        val observedTransitions = Collections.synchronizedList(mutableListOf<PageJobState>())
        val collectJob = launch(dispatcher) {
            scheduler.transitions.collect { snap ->
                if (snap.pageId == "page_alpha") {
                    observedTransitions.add(snap.state)
                }
            }
        }
        testScheduler.runCurrent()

        val enteredWork = CompletableDeferred<Unit>()
        val finishWork = CompletableDeferred<Unit>()

        val deferred = scheduler.enqueue(
            pageId = "page_alpha",
            stage = PageWorkStage.BOXING,
            priority = PriorityTier.ACTIVE_PAGE,
        ) {
            enteredWork.complete(Unit)
            finishWork.await()
        }

        // Before dispatcher executes worker, state must be QUEUED and inProgress = true.
        assertThat(scheduler.pageJobStates.value["page_alpha"]?.state).isEqualTo(PageJobState.QUEUED)
        assertThat(scheduler.pageStatuses.value["page_alpha"]?.inProgress).isTrue()
        assertThat(scheduler.pageStatuses.value["page_alpha"]?.stage).isEqualTo(PageWorkStage.BOXING)

        testScheduler.runCurrent()
        enteredWork.await()

        // While suspended inside work, state must be RUNNING and inProgress = true.
        assertThat(scheduler.pageJobStates.value["page_alpha"]?.state).isEqualTo(PageJobState.RUNNING)
        assertThat(scheduler.pageStatuses.value["page_alpha"]?.inProgress).isTrue()

        finishWork.complete(Unit)
        testScheduler.runCurrent()
        advanceUntilIdle()
        testScheduler.runCurrent()

        assertThat(deferred.await().isSuccess).isTrue()
        assertThat(scheduler.pageJobStates.value["page_alpha"]?.state).isEqualTo(PageJobState.READY)
        assertThat(scheduler.pageStatuses.value["page_alpha"]?.inProgress).isFalse()
        assertThat(scheduler.pageStatuses.value["page_alpha"]?.error).isNull()
        assertThat(observedTransitions).containsExactly(
            PageJobState.QUEUED,
            PageJobState.RUNNING,
            PageJobState.READY,
        ).inOrder()

        collectJob.cancel()
    }

    @Test
    fun failureOnSinglePage_neverBlocksOrCancelsSiblingPages() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 2,
        )

        val tasks = (1..10).map { i ->
            PageWorkTask(
                pageId = "p_$i",
                stage = PageWorkStage.FINGER_INPAINT,
            ) {
                if (i == 4) {
                    throw IllegalStateException("Corrupt mask bitmap on page 4")
                }
            }
        }

        val deferreds = scheduler.enqueueBatch(tasks)
        advanceUntilIdle()

        val results = deferreds.awaitAll()
        for (i in 1..10) {
            if (i == 4) {
                assertThat(results[i - 1].isFailure).isTrue()
                assertThat(scheduler.pageJobStates.value["p_4"]?.state).isEqualTo(PageJobState.FAILED)
                assertThat(scheduler.pageStatuses.value["p_4"]?.inProgress).isFalse()
                assertThat(scheduler.pageStatuses.value["p_4"]?.error).contains("Corrupt mask bitmap")
            } else {
                assertThat(results[i - 1].isSuccess).isTrue()
                assertThat(scheduler.pageJobStates.value["p_$i"]?.state).isEqualTo(PageJobState.READY)
                assertThat(scheduler.pageStatuses.value["p_$i"]?.inProgress).isFalse()
                assertThat(scheduler.pageStatuses.value["p_$i"]?.error).isNull()
            }
        }

        val summary = scheduler.activeBatchSummary.value
        assertThat(summary.isActive).isFalse()
        assertThat(summary.completedCount).isEqualTo(9)
        assertThat(summary.failedCount).isEqualTo(1)
        assertThat(summary.totalCount).isEqualTo(10)
        assertThat(summary.fractionComplete).isWithin(0.001f).of(1.0f)

        // Scheduler must still accept and run subsequent work cleanly!
        val retry = scheduler.enqueue("p_4", PageWorkStage.FINGER_INPAINT) {}
        advanceUntilIdle()
        assertThat(retry.await().isSuccess).isTrue()
        assertThat(scheduler.pageJobStates.value["p_4"]?.state).isEqualTo(PageJobState.READY)
    }

    @Test
    fun boundedConcurrency_neverExceedsMaxConcurrencyUnderHeavyBatchLoad() = runTest {
        val realScope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = PageProcessingScheduler(
            scope = realScope,
            workerDispatcher = Dispatchers.Default,
            maxConcurrency = 2,
        )

        val currentActive = AtomicInteger(0)
        val peakActive = AtomicInteger(0)

        val tasks = (1..120).map { i ->
            PageWorkTask(
                pageId = "heavy_$i",
                stage = PageWorkStage.FILTER_RENDER,
            ) {
                val now = currentActive.incrementAndGet()
                peakActive.accumulateAndGet(now, ::maxOf)
                delay(1)
                currentActive.decrementAndGet()
            }
        }

        val deferreds = scheduler.enqueueBatch(tasks)
        val results = deferreds.awaitAll()
        assertThat(results.all { it.isSuccess }).isTrue()
        assertThat(peakActive.get()).isAtMost(2)
        assertThat(peakActive.get()).isAtLeast(1)

        val summary = scheduler.activeBatchSummary.value
        assertThat(summary.completedCount).isEqualTo(120)
        assertThat(summary.failedCount).isEqualTo(0)
        assertThat(summary.isActive).isFalse()
    }

    @Test
    fun deduplicationAndMidFlightSupersedence_workCleanlyWithoutSamePageOverlap() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 2,
        )

        // 1) Deduplication with identical contentHash while queued/running.
        val runsHashA = AtomicInteger(0)
        val gateA = CompletableDeferred<Unit>()
        val startedA = CompletableDeferred<Unit>()

        val d1 = scheduler.enqueue(
            pageId = "page_edit",
            stage = PageWorkStage.FILTER_RENDER,
            contentHash = "hash_v1",
        ) {
            runsHashA.incrementAndGet()
            startedA.complete(Unit)
            gateA.await()
        }
        val d2Duplicate = scheduler.enqueue(
            pageId = "page_edit",
            stage = PageWorkStage.FILTER_RENDER,
            contentHash = "hash_v1",
        ) {
            runsHashA.incrementAndGet()
        }
        // Must return exact same deferred (deduplicated!).
        assertThat(d2Duplicate).isSameInstanceAs(d1)

        testScheduler.runCurrent()
        startedA.await()

        // 2) User changes filter mid-flight (new contentHash = "hash_v2"):
        //    Old in-flight task must be cancelled and new task must run strictly AFTER old unwinds.
        val overlapDetector = AtomicInteger(0)
        val maxOverlapOnSamePage = AtomicInteger(0)
        var v1WasCancelled = false
        var v2Completed = false

        val v1Started = CompletableDeferred<Unit>()
        val v1Release = CompletableDeferred<Unit>()
        gateA.complete(Unit)
        advanceUntilIdle()
        assertThat(runsHashA.get()).isEqualTo(1)

        val v1 = scheduler.enqueue(
            pageId = "page_midflight",
            stage = PageWorkStage.FILTER_RENDER,
            contentHash = "hash_old",
        ) {
            val active = overlapDetector.incrementAndGet()
            maxOverlapOnSamePage.accumulateAndGet(active, ::maxOf)
            try {
                v1Started.complete(Unit)
                v1Release.await()
            } catch (ce: CancellationException) {
                v1WasCancelled = true
                throw ce
            } finally {
                overlapDetector.decrementAndGet()
            }
        }
        testScheduler.runCurrent()
        v1Started.await()

        // Supersede mid-flight!
        val v2 = scheduler.enqueue(
            pageId = "page_midflight",
            stage = PageWorkStage.FILTER_RENDER,
            contentHash = "hash_new",
        ) {
            val active = overlapDetector.incrementAndGet()
            maxOverlapOnSamePage.accumulateAndGet(active, ::maxOf)
            try {
                v2Completed = true
            } finally {
                overlapDetector.decrementAndGet()
            }
        }

        testScheduler.runCurrent()
        advanceUntilIdle()
        testScheduler.runCurrent()

        assertThat(v1.isCancelled).isTrue()
        assertThat(v1WasCancelled).isTrue()
        assertThat(v2.await().isSuccess).isTrue()
        assertThat(v2Completed).isTrue()
        assertThat(maxOverlapOnSamePage.get()).isEqualTo(1)
        assertThat(scheduler.pageJobStates.value["page_midflight"]?.state).isEqualTo(PageJobState.READY)
    }

    @Test
    fun explicitCancellation_cancelPageAndCancelAll_cleanlyCancelWork() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 1,
        )

        val started1 = CompletableDeferred<Unit>()
        val hold1 = CompletableDeferred<Unit>()
        val d1 = scheduler.enqueue("p1", PageWorkStage.TEXT_UNSKEW) {
            started1.complete(Unit)
            hold1.await()
        }
        val d2 = scheduler.enqueue("p2", PageWorkStage.TEXT_UNSKEW) {}
        val d3 = scheduler.enqueue("p3", PageWorkStage.TEXT_UNSKEW) {}

        testScheduler.runCurrent()
        started1.await()

        // Cancel queued p2 only — p1 and p3 must still finish cleanly.
        scheduler.cancelPage("p2")
        assertThat(d2.isCancelled).isTrue()
        assertThat(scheduler.pageJobStates.value["p2"]?.state).isEqualTo(PageJobState.CANCELLED)
        assertThat(scheduler.pageStatuses.value["p2"]?.inProgress).isFalse()

        hold1.complete(Unit)
        advanceUntilIdle()

        assertThat(d1.await().isSuccess).isTrue()
        assertThat(d3.await().isSuccess).isTrue()

        // Now test cancelAll() with both running and queued work.
        val started4 = CompletableDeferred<Unit>()
        val hold4 = CompletableDeferred<Unit>()
        val d4 = scheduler.enqueue("p4", PageWorkStage.EXPORT_ENCODE) {
            started4.complete(Unit)
            hold4.await()
        }
        val d5 = scheduler.enqueue("p5", PageWorkStage.EXPORT_ENCODE) {}

        testScheduler.runCurrent()
        started4.await()

        scheduler.cancelAll()
        testScheduler.runCurrent()
        advanceUntilIdle()
        testScheduler.runCurrent()

        assertThat(d4.isCancelled).isTrue()
        assertThat(d5.isCancelled).isTrue()
        assertThat(scheduler.activeBatchSummary.value.isActive).isFalse()
    }

    @Test
    fun switchingFocusAfterBulkBatch_demotesOldActivePageAndPromotesNewCurrentPage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 1,
        )

        val executionOrder = Collections.synchronizedList(mutableListOf<String>())
        val blockerStarted = CompletableDeferred<Unit>()
        val releaseBlocker = CompletableDeferred<Unit>()

        // Hold worker 0 busy on an existing background page.
        val blocker = scheduler.enqueue(
            pageId = "page_0",
            stage = PageWorkStage.FILTER_RENDER,
            priority = PriorityTier.BACKGROUND_BATCH,
        ) {
            blockerStarted.complete(Unit)
            releaseBlocker.await()
            executionOrder.add("page_0")
        }
        testScheduler.runCurrent()
        blockerStarted.await()

        // User is on page_1 and starts a bulk batch (so page_1 gets basePriority=ACTIVE_PAGE,
        // page_2 gets ADJACENT_PAGE, page_3..page_10 get BACKGROUND_BATCH).
        scheduler.updateViewportFocus("page_1", setOf("page_2"))
        val batchDeferreds = scheduler.enqueueBatch(
            (1..10).map { i ->
                val tier = when (i) {
                    1 -> PriorityTier.ACTIVE_PAGE
                    2 -> PriorityTier.ADJACENT_PAGE
                    else -> PriorityTier.BACKGROUND_BATCH
                }
                PageWorkTask(
                    pageId = "page_$i",
                    stage = PageWorkStage.FILTER_RENDER,
                    basePriority = tier,
                ) {
                    executionOrder.add("page_$i")
                }
            },
        )

        // User swipes to page_8 and edits page_8 while the bulk queue is still pending!
        scheduler.updateViewportFocus("page_8", setOf("page_7", "page_9"))
        val editDeferred = scheduler.enqueue(
            pageId = "page_8",
            stage = PageWorkStage.FILTER_RENDER,
            contentHash = "edited_v2",
            priority = PriorityTier.ACTIVE_PAGE,
        ) {
            executionOrder.add("page_8_edited")
        }

        // Old page_1 and page_2 MUST be demoted to BACKGROUND_BATCH!
        assertThat(scheduler.pageJobStates.value["page_1"]?.priority).isEqualTo(PriorityTier.BACKGROUND_BATCH)
        assertThat(scheduler.pageJobStates.value["page_2"]?.priority).isEqualTo(PriorityTier.BACKGROUND_BATCH)
        assertThat(scheduler.pageJobStates.value["page_8"]?.priority).isEqualTo(PriorityTier.ACTIVE_PAGE)
        assertThat(scheduler.pageJobStates.value["page_7"]?.priority).isEqualTo(PriorityTier.ADJACENT_PAGE)
        assertThat(scheduler.pageJobStates.value["page_9"]?.priority).isEqualTo(PriorityTier.ADJACENT_PAGE)

        releaseBlocker.complete(Unit)
        advanceUntilIdle()

        assertThat(blocker.await().isSuccess).isTrue()
        assertThat(editDeferred.await().isSuccess).isTrue()
        batchDeferreds.forEachIndexed { idx, d ->
            if (idx + 1 != 8) assertThat(d.await().isSuccess).isTrue()
        }

        // Immediately after page_0 finishes, page_8_edited MUST run FIRST, ahead of old page_1 and page_2!
        assertThat(executionOrder[0]).isEqualTo("page_0")
        assertThat(executionOrder[1]).isEqualTo("page_8_edited")
        assertThat(executionOrder.subList(2, 4)).containsExactly("page_7", "page_9").inOrder()
        assertThat(executionOrder.indexOf("page_8_edited")).isLessThan(executionOrder.indexOf("page_1"))
    }

    @Test
    fun activePageBurst_startsCurrentPageImmediatelyEvenWhileBatchWorkersBusy() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 2,
            allowActivePageBurst = true,
        )

        val firstTwoStarted = AtomicInteger(0)
        val bothBlocked = CompletableDeferred<Unit>()
        val releaseBatch = CompletableDeferred<Unit>()
        val activeFinished = AtomicBoolean(false)

        val b1 = scheduler.enqueue("batch_1", PageWorkStage.FILTER_RENDER, priority = PriorityTier.BACKGROUND_BATCH) {
            if (firstTwoStarted.incrementAndGet() == 2) bothBlocked.complete(Unit)
            releaseBatch.await()
        }
        val b2 = scheduler.enqueue("batch_2", PageWorkStage.FILTER_RENDER, priority = PriorityTier.BACKGROUND_BATCH) {
            if (firstTwoStarted.incrementAndGet() == 2) bothBlocked.complete(Unit)
            releaseBatch.await()
        }
        val b3 = scheduler.enqueue("batch_3", PageWorkStage.FILTER_RENDER, priority = PriorityTier.BACKGROUND_BATCH) {}
        testScheduler.runCurrent()
        bothBlocked.await()

        // Both normal worker slots are busy with background batch work; now focus & edit page_9!
        scheduler.updateViewportFocus("page_9", setOf("page_8", "page_10"))
        val activeDeferred = scheduler.enqueue(
            pageId = "page_9",
            stage = PageWorkStage.FILTER_RENDER,
            priority = PriorityTier.ACTIVE_PAGE,
        ) {
            activeFinished.set(true)
        }

        // Advance without releasing batch_1 or batch_2: page_9 MUST complete immediately on the burst lane!
        testScheduler.runCurrent()
        assertThat(activeFinished.get()).isTrue()
        assertThat(activeDeferred.await().isSuccess).isTrue()
        // Meanwhile batch_3 must still stay queued (burst slot is strictly for ACTIVE_PAGE only!).
        assertThat(scheduler.pageJobStates.value["batch_3"]?.state).isEqualTo(PageJobState.QUEUED)

        releaseBatch.complete(Unit)
        advanceUntilIdle()
        assertThat(b1.await().isSuccess).isTrue()
        assertThat(b2.await().isSuccess).isTrue()
        assertThat(b3.await().isSuccess).isTrue()
    }

    @Test
    fun stageFocus_refineRunsCurrentPageThenFingerDetectionBeforeFilterBacklog() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 1,
        )
        val order = Collections.synchronizedList(mutableListOf<String>())
        val blockerStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        scheduler.enqueue("blocker", PageWorkStage.FILTER_RENDER) {
            blockerStarted.complete(Unit)
            release.await()
            order.add("blocker")
        }
        testScheduler.runCurrent()
        blockerStarted.await()

        // Screenshot scenario: a filter backlog was queued first, then Batch Finger Review queued
        // finger detection for every page; the user is on page_77 in Refine.
        val tasks = (1..4).map { i ->
            PageWorkTask("page_$i", PageWorkStage.FILTER_RENDER) { order.add("filter_$i") }
        } + (1..3).map { i ->
            PageWorkTask("page_${10 + i}", PageWorkStage.FINGER_DETECT) { order.add("finger_${10 + i}") }
        } + PageWorkTask("page_77", PageWorkStage.FILTER_RENDER) { order.add("filter_77") } +
            PageWorkTask("page_78", PageWorkStage.FILTER_RENDER) { order.add("filter_78") }
        val deferreds = scheduler.enqueueBatch(tasks)
        scheduler.updateViewportFocus("page_77", setOf("page_76", "page_78"))
        scheduler.updateStageFocus(
            setOf(PageWorkStage.BOXING, PageWorkStage.TEXT_UNSKEW, PageWorkStage.FINGER_DETECT, PageWorkStage.FINGER_INPAINT),
        )

        release.complete(Unit)
        advanceUntilIdle()
        deferreds.awaitAll()

        assertThat(order).containsExactly(
            "blocker",
            "filter_77", // current page always first, whatever its stage
            "finger_11", "finger_12", "finger_13", // the Refine screen's stage next
            "filter_78", // then adjacent
            "filter_1", "filter_2", "filter_3", "filter_4", // then the rest
        ).inOrder()
    }

    @Test
    fun noStageFocus_earlierPipelineStageRunsFirstWithinSameTier() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scheduler = PageProcessingScheduler(
            scope = backgroundScope,
            workerDispatcher = dispatcher,
            maxConcurrency = 1,
        )
        val order = Collections.synchronizedList(mutableListOf<String>())
        val blockerStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        scheduler.enqueue("blocker", PageWorkStage.FILTER_RENDER) {
            blockerStarted.complete(Unit)
            release.await()
        }
        testScheduler.runCurrent()
        blockerStarted.await()
        val deferreds = scheduler.enqueueBatch(
            listOf(
                PageWorkTask("a", PageWorkStage.FILTER_RENDER) { order.add("a_filter") },
                PageWorkTask("b", PageWorkStage.FINGER_DETECT) { order.add("b_finger") },
                PageWorkTask("c", PageWorkStage.FILTER_RENDER, basePriority = PriorityTier.ADJACENT_PAGE) { order.add("c_filter") },
            ),
        )
        release.complete(Unit)
        advanceUntilIdle()
        deferreds.awaitAll()
        // Tier still wins (adjacent before background); inside a tier, fingers before filters.
        assertThat(order).containsExactly("c_filter", "b_finger", "a_filter").inOrder()
    }
}
