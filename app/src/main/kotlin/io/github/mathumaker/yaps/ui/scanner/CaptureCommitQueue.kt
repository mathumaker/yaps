package io.github.mathumaker.yaps.ui.scanner

import io.github.mathumaker.yaps.core.model.CameraIntrinsics
import io.github.mathumaker.yaps.core.model.PageEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class PendingCaptureItem(
    val projectId: String,
    val tempFile: File,
    val intrinsics: CameraIntrinsics?,
    val replacePageId: String = "",
) {
    val isRescan: Boolean get() = replacePageId.isNotBlank()
}

data class CaptureQueueCounts(
    val totalPending: Int = 0,
    val regularPending: Int = 0,
)

/**
 * Single-consumer serialized capture persistence queue.
 * Decouples shutter responsiveness from SAF / SD-card writes, batches consecutive regular
 * captures for the same project into a single manifest commit, and supports clean flush/discard.
 */
class CaptureCommitQueue(
    scope: CoroutineScope,
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val commitRegularBatch: suspend (projectId: String, items: List<PendingCaptureItem>) -> List<PageEntry>,
    private val commitRescan: suspend (item: PendingCaptureItem) -> PageEntry,
    private val onRegularBatchCommitted: suspend (
        projectId: String,
        items: List<PendingCaptureItem>,
        entries: List<PageEntry>,
        remainingCounts: CaptureQueueCounts,
    ) -> Unit,
    private val onRescanCommitted: suspend (
        projectId: String,
        item: PendingCaptureItem,
        entry: PageEntry,
        remainingCounts: CaptureQueueCounts,
    ) -> Unit,
    private val onBatchFailed: suspend (
        items: List<PendingCaptureItem>,
        error: Throwable,
        remainingCounts: CaptureQueueCounts,
    ) -> Unit,
) {
    private val lock = Any()
    private val queued = ArrayDeque<PendingCaptureItem>()
    private val inFlight = mutableListOf<PendingCaptureItem>()
    private val idleWaiters = mutableListOf<CompletableDeferred<Unit>>()
    private val signal = Channel<Unit>(Channel.CONFLATED)

    private val _counts = MutableStateFlow(CaptureQueueCounts())
    val counts: StateFlow<CaptureQueueCounts> = _counts.asStateFlow()

    private val workerJob: Job = scope.launch {
        for (ignored in signal) {
            drainUntilEmpty()
        }
    }

    fun enqueue(
        item: PendingCaptureItem,
        beforeSignal: ((CaptureQueueCounts) -> Unit)? = null,
    ): CaptureQueueCounts {
        val snapshot: CaptureQueueCounts
        synchronized(lock) {
            queued.addLast(item)
            snapshot = snapshotLocked()
            _counts.value = snapshot
            beforeSignal?.invoke(snapshot)
        }
        signal.trySend(Unit)
        return snapshot
    }

    fun currentCounts(): CaptureQueueCounts = synchronized(lock) { snapshotLocked() }

    fun hasPendingWork(): Boolean = synchronized(lock) {
        queued.isNotEmpty() || inFlight.isNotEmpty()
    }

    fun discardQueued(): Pair<List<PendingCaptureItem>, CaptureQueueCounts> {
        val dropped: List<PendingCaptureItem>
        val snapshot: CaptureQueueCounts
        synchronized(lock) {
            dropped = queued.toList()
            queued.clear()
            snapshot = snapshotLocked()
            _counts.value = snapshot
            if (inFlight.isEmpty()) {
                completeIdleWaitersLocked()
            }
        }
        return dropped to snapshot
    }

    suspend fun flush() {
        val waiter: CompletableDeferred<Unit> = synchronized(lock) {
            if (queued.isEmpty() && inFlight.isEmpty()) {
                return
            }
            CompletableDeferred<Unit>().also { idleWaiters.add(it) }
        }
        signal.trySend(Unit)
        waiter.await()
    }

    fun close() {
        signal.close()
        workerJob.cancel()
    }

    private suspend fun drainUntilEmpty() {
        while (true) {
            val batch: List<PendingCaptureItem> = synchronized(lock) {
                if (queued.isEmpty()) {
                    if (inFlight.isEmpty()) {
                        completeIdleWaitersLocked()
                    }
                    return
                }
                val first = queued.removeFirst()
                val taken = mutableListOf(first)
                if (!first.isRescan) {
                    while (queued.isNotEmpty() && taken.size < MAX_BATCH_SIZE) {
                        val next = queued.first()
                        if (next.isRescan || next.projectId != first.projectId) break
                        taken.add(queued.removeFirst())
                    }
                }
                inFlight.addAll(taken)
                taken
            }

            withContext(NonCancellable) {
                val first = batch.first()
                try {
                    if (first.isRescan) {
                        val entry = withContext(workerDispatcher) { commitRescan(first) }
                        val remaining = finishBatchLocked(batch)
                        onRescanCommitted(first.projectId, first, entry, remaining)
                    } else {
                        val entries = withContext(workerDispatcher) { commitRegularBatch(first.projectId, batch) }
                        val remaining = finishBatchLocked(batch)
                        onRegularBatchCommitted(first.projectId, batch, entries, remaining)
                    }
                } catch (t: Throwable) {
                    val remaining = finishBatchLocked(batch)
                    onBatchFailed(batch, t, remaining)
                }
            }
        }
    }

    private fun finishBatchLocked(batch: List<PendingCaptureItem>): CaptureQueueCounts = synchronized(lock) {
        inFlight.removeAll(batch.toSet())
        val snapshot = snapshotLocked()
        _counts.value = snapshot
        if (queued.isEmpty() && inFlight.isEmpty()) {
            completeIdleWaitersLocked()
        }
        snapshot
    }

    private fun snapshotLocked(): CaptureQueueCounts {
        val total = queued.size + inFlight.size
        val regular = queued.count { !it.isRescan } + inFlight.count { !it.isRescan }
        return CaptureQueueCounts(totalPending = total, regularPending = regular)
    }

    private fun completeIdleWaitersLocked() {
        if (idleWaiters.isEmpty()) return
        val copy = idleWaiters.toList()
        idleWaiters.clear()
        for (waiter in copy) {
            waiter.complete(Unit)
        }
    }

    companion object {
        private const val MAX_BATCH_SIZE = 16
    }
}
