package io.github.mathumaker.yaps.ui.scanner

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.CaptureOrigin
import io.github.mathumaker.yaps.core.model.PageEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class CaptureCommitQueueTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun batchesConsecutiveRegularCapturesInFifoOrderAndFlushesCleanly() = runBlocking {
        val startedFirst = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val committedBatches = CopyOnWriteArrayList<List<String>>()
        val queue = CaptureCommitQueue(
            scope = this,
            workerDispatcher = Dispatchers.IO,
            commitRegularBatch = { _, items ->
                if (committedBatches.isEmpty()) {
                    // Hold first batch briefly so items 2 & 3 queue up together
                    startedFirst.complete(Unit)
                    gate.await()
                }
                val names = items.map { it.tempFile.name }
                committedBatches.add(names)
                items.mapIndexed { idx, item ->
                    PageEntry(
                        pageId = "pg_${item.tempFile.nameWithoutExtension}",
                        order = idx,
                        sourceFile = "source/${item.tempFile.name}",
                        capturedOrigin = CaptureOrigin.CAMERA,
                    )
                }
            },
            commitRescan = { error("Not expected") },
            onRegularBatchCommitted = { _, _, _, _ -> },
            onRescanCommitted = { _, _, _, _ -> },
            onBatchFailed = { _, err, _ -> throw err },
        )

        val f1 = tempFolder.newFile("p1.jpg").apply { writeBytes(byteArrayOf(1)) }
        val f2 = tempFolder.newFile("p2.jpg").apply { writeBytes(byteArrayOf(2)) }
        val f3 = tempFolder.newFile("p3.jpg").apply { writeBytes(byteArrayOf(3)) }

        queue.enqueue(PendingCaptureItem("proj1", f1, null))
        startedFirst.await()
        val countsAfterQueue = queue.enqueue(PendingCaptureItem("proj1", f2, null))
        assertThat(countsAfterQueue.totalPending).isAtLeast(2)
        queue.enqueue(PendingCaptureItem("proj1", f3, null))

        gate.complete(Unit)
        queue.flush()

        assertThat(queue.hasPendingWork()).isFalse()
        assertThat(queue.currentCounts().totalPending).isEqualTo(0)
        val flattened = committedBatches.flatten()
        assertThat(flattened).containsExactly("p1.jpg", "p2.jpg", "p3.jpg").inOrder()
        // p2 and p3 arrived while p1 was in flight, so they committed in one batch
        assertThat(committedBatches.last()).containsExactly("p2.jpg", "p3.jpg").inOrder()
        queue.close()
    }

    @Test
    fun discardQueued_dropsUnstartedItemsWithoutCommittingWhileFlushingActive() = runBlocking {
        val startedFirst = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val committed = CopyOnWriteArrayList<String>()

        val queue = CaptureCommitQueue(
            scope = this,
            workerDispatcher = Dispatchers.IO,
            commitRegularBatch = { _, items ->
                startedFirst.complete(Unit)
                releaseFirst.await()
                items.mapIndexed { idx, item ->
                    committed.add(item.tempFile.name)
                    PageEntry(
                        pageId = "pg_${item.tempFile.nameWithoutExtension}",
                        order = idx,
                        sourceFile = "source/${item.tempFile.name}",
                    )
                }
            },
            commitRescan = { error("Not expected") },
            onRegularBatchCommitted = { _, _, _, _ -> },
            onRescanCommitted = { _, _, _, _ -> },
            onBatchFailed = { _, err, _ -> throw err },
        )

        val f1 = tempFolder.newFile("active.jpg").apply { writeBytes(byteArrayOf(1)) }
        val f2 = tempFolder.newFile("queued1.jpg").apply { writeBytes(byteArrayOf(2)) }
        val f3 = tempFolder.newFile("queued2.jpg").apply { writeBytes(byteArrayOf(3)) }

        queue.enqueue(PendingCaptureItem("proj1", f1, null))
        startedFirst.await()

        queue.enqueue(PendingCaptureItem("proj1", f2, null))
        queue.enqueue(PendingCaptureItem("proj1", f3, null))

        val (dropped, counts) = queue.discardQueued()
        assertThat(dropped.map { it.tempFile.name }).containsExactly("queued1.jpg", "queued2.jpg").inOrder()
        assertThat(counts.totalPending).isEqualTo(1)

        releaseFirst.complete(Unit)
        queue.flush()

        assertThat(committed).containsExactly("active.jpg")
        assertThat(queue.hasPendingWork()).isFalse()
        queue.close()
    }

    @Test
    fun rescanItems_neverBatchWithRegularItems() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val log = CopyOnWriteArrayList<String>()

        val queue = CaptureCommitQueue(
            scope = this,
            workerDispatcher = Dispatchers.IO,
            commitRegularBatch = { _, items ->
                gate.await()
                log.add("regular:${items.joinToString(",") { it.tempFile.name }}")
                items.mapIndexed { idx, item ->
                    PageEntry(pageId = "reg_$idx", order = idx, sourceFile = item.tempFile.name)
                }
            },
            commitRescan = { item ->
                log.add("rescan:${item.tempFile.name}")
                PageEntry(pageId = "rescan_new", order = 0, sourceFile = item.tempFile.name)
            },
            onRegularBatchCommitted = { _, _, _, _ -> },
            onRescanCommitted = { _, _, _, _ -> },
            onBatchFailed = { _, err, _ -> throw err },
        )

        val f1 = tempFolder.newFile("r1.jpg").apply { writeBytes(byteArrayOf(1)) }
        val f2 = tempFolder.newFile("rescan.jpg").apply { writeBytes(byteArrayOf(2)) }
        val f3 = tempFolder.newFile("r2.jpg").apply { writeBytes(byteArrayOf(3)) }

        queue.enqueue(PendingCaptureItem("proj1", f1, null))
        Thread.sleep(25L)
        queue.enqueue(PendingCaptureItem("proj1", f2, null, replacePageId = "pg_old"))
        queue.enqueue(PendingCaptureItem("proj1", f3, null))

        gate.complete(Unit)
        queue.flush()

        assertThat(log).containsExactly(
            "regular:r1.jpg",
            "rescan:rescan.jpg",
            "regular:r2.jpg",
        ).inOrder()
        queue.close()
    }
}
