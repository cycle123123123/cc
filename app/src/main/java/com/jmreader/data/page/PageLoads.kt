package com.jmreader.data.page

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Owns page loads and prefetch scheduling for a reader store.
 *
 * Guarantees:
 * - Total concurrent executions (fetch + decode) are capped at [maxConcurrent].
 * - Pure prefetch executions are capped at [maxPrefetch], reserving foreground capacity.
 * - Foreground requests share an existing non-cancelling entry and promote queued prefetches
 *   to foreground capacity without waiting for a prefetch slot.
 * - Entries are cancelled once no foreground waiter remains and the page leaves the prefetch
 *   window; running foreground-slot entries that lose their last foreground waiter while still
 *   in the prefetch window transfer into prefetch quota when headroom exists, or cancel (keeping
 *   their real slot occupied until exit) and requeue per the current window when over budget.
 * - Cancelling entries are immediately detached so re-entry starts a fresh task while
 *   the cancelling task still occupies its execution slot until it actually exits.
 * - Stale, cancelled, superseded, or post-close results never populate the cache and are
 *   handed to [onDiscard] for exclusive cleanup.
 */
internal class PageLoads<T : Any>(
    private val scope: CoroutineScope,
    private val cached: (Int) -> T?,
    private val cache: (Int, T) -> Unit,
    private val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    private val maxPrefetch: Int = DEFAULT_MAX_PREFETCH,
    private val onDiscard: (T) -> Unit = {},
) {
    init {
        require(maxConcurrent >= 1) { "maxConcurrent must be >= 1, got $maxConcurrent" }
        require(maxPrefetch in 0..maxConcurrent) {
            "maxPrefetch ($maxPrefetch) must be in 0..$maxConcurrent"
        }
    }

    private enum class QueueKind { NONE, FOREGROUND, PREFETCH }

    private class Entry<T : Any>(
        val page: Int,
        val fetch: suspend () -> T?,
    ) {
        val deferred = CompletableDeferred<T?>()
        var foregroundWaiters = 0
        var prefetchWanted = false
        var prefetchFetch: (suspend () -> T?)? = null
        var inQueue = QueueKind.NONE
        var holdsSlot = false
        var usesPrefetchSlot = false
        var cancelling = false
        var finished = false
        var job: Job? = null

        fun hasConsumer(): Boolean = foregroundWaiters > 0 || prefetchWanted
    }

    private class DispatchItem<T : Any>(
        val entry: Entry<T>,
        val job: Job,
    )

    private val lock = Any()
    private val inflight = mutableMapOf<Int, Entry<T>>()
    private val queuedForeground = ArrayDeque<Entry<T>>()
    private val queuedPrefetch = ArrayDeque<Entry<T>>()
    private val prefetchOrder = LinkedHashMap<Int, Int>()
    private var runningTotal = 0
    private var runningPrefetch = 0
    private var closed = false

    suspend fun load(page: Int, fetch: suspend () -> T?): T? {
        currentCoroutineContext().ensureActive()

        val dispatchPlan: List<DispatchItem<T>>
        val entry: Entry<T> = synchronized(lock) {
            if (closed) return null
            cached(page)?.let { return it }

            val existing = inflight[page]?.takeIf { !it.cancelling && !it.finished }
            val target = existing ?: Entry(page, fetch).also { created ->
                inflight[page] = created
                created.inQueue = QueueKind.FOREGROUND
                queuedForeground.addLast(created)
            }
            target.foregroundWaiters++
            if (target.inQueue == QueueKind.PREFETCH) {
                queuedPrefetch.remove(target)
                target.inQueue = QueueKind.FOREGROUND
                queuedForeground.addLast(target)
            }
            dispatchPlan = collectDispatchLocked()
            target
        }

        startDispatched(dispatchPlan)
        return try {
            entry.deferred.await()
        } finally {
            releaseForegroundWaiter(entry)
        }
    }

    fun updatePrefetch(pages: List<Pair<Int, suspend () -> T?>>) {
        val jobsToCancel = mutableListOf<Job>()
        val deferredsToComplete = mutableListOf<CompletableDeferred<T?>>()
        val dispatchPlan: List<DispatchItem<T>>

        synchronized(lock) {
            if (closed) return
            val wantedPages = pages.mapTo(HashSet()) { it.first }

            val toCancel = inflight.values.filter { it.prefetchWanted && it.page !in wantedPages }
            for (entry in toCancel) {
                entry.prefetchWanted = false
                entry.prefetchFetch = null
                if (!entry.finished && !entry.cancelling && !entry.hasConsumer()) {
                    cancelEntryLocked(entry, jobsToCancel, deferredsToComplete)
                }
            }

            prefetchOrder.clear()
            var rank = 0
            val orderedQueuedPrefetch = LinkedHashSet<Entry<T>>()
            for ((page, fetch) in pages) {
                if (page !in prefetchOrder) prefetchOrder[page] = rank++
                if (cached(page) != null) continue
                val existing = inflight[page]?.takeIf { !it.cancelling && !it.finished }
                val target = existing ?: Entry(page, fetch).also { created ->
                    inflight[page] = created
                    created.inQueue = QueueKind.PREFETCH
                    queuedPrefetch.addLast(created)
                }
                target.prefetchWanted = true
                target.prefetchFetch = fetch
                if (target.inQueue == QueueKind.PREFETCH) {
                    orderedQueuedPrefetch.add(target)
                }
            }

            if (orderedQueuedPrefetch.isNotEmpty() || queuedPrefetch.isNotEmpty()) {
                queuedPrefetch.clear()
                for (entry in orderedQueuedPrefetch) {
                    queuedPrefetch.addLast(entry)
                }
            }

            dispatchPlan = collectDispatchLocked()
        }

        deferredsToComplete.forEach { it.complete(null) }
        jobsToCancel.forEach { it.cancel() }
        startDispatched(dispatchPlan)
    }

    fun close() {
        val jobsToCancel = mutableListOf<Job>()
        val deferredsToComplete = mutableListOf<CompletableDeferred<T?>>()

        synchronized(lock) {
            if (closed) return
            closed = true
            val seen = HashSet<Entry<T>>()
            fun collect(entry: Entry<T>) {
                if (!seen.add(entry)) return
                entry.cancelling = true
                entry.prefetchWanted = false
                entry.prefetchFetch = null
                entry.inQueue = QueueKind.NONE
                if (!entry.finished) {
                    deferredsToComplete.add(entry.deferred)
                }
                entry.job?.let(jobsToCancel::add)
            }
            inflight.values.forEach(::collect)
            queuedForeground.forEach(::collect)
            queuedPrefetch.forEach(::collect)
            inflight.clear()
            queuedForeground.clear()
            queuedPrefetch.clear()
            prefetchOrder.clear()
        }

        deferredsToComplete.forEach { it.complete(null) }
        jobsToCancel.forEach { it.cancel() }
    }

    private fun releaseForegroundWaiter(entry: Entry<T>) {
        val jobsToCancel = mutableListOf<Job>()
        val deferredsToComplete = mutableListOf<CompletableDeferred<T?>>()
        val dispatchPlan: List<DispatchItem<T>>

        synchronized(lock) {
            entry.foregroundWaiters = (entry.foregroundWaiters - 1).coerceAtLeast(0)
            if (!entry.finished && !entry.cancelling) {
                if (!entry.hasConsumer()) {
                    cancelEntryLocked(entry, jobsToCancel, deferredsToComplete)
                } else if (entry.foregroundWaiters == 0) {
                    if (entry.inQueue == QueueKind.FOREGROUND) {
                        queuedForeground.remove(entry)
                        entry.inQueue = QueueKind.PREFETCH
                        queuedPrefetch.addFirst(entry)
                    } else if (entry.holdsSlot && !entry.usesPrefetchSlot) {
                        if (runningPrefetch < maxPrefetch) {
                            entry.usesPrefetchSlot = true
                            runningPrefetch++
                        } else {
                            val requeueFetch = entry.prefetchFetch
                            cancelEntryLocked(entry, jobsToCancel, deferredsToComplete)
                            if (requeueFetch != null) {
                                requeuePrefetchLocked(entry.page, requeueFetch)
                            }
                        }
                    }
                }
            }
            dispatchPlan = if (!closed) collectDispatchLocked() else emptyList()
        }

        deferredsToComplete.forEach { it.complete(null) }
        jobsToCancel.forEach { it.cancel() }
        startDispatched(dispatchPlan)
    }

    private fun requeuePrefetchLocked(page: Int, fetch: suspend () -> T?) {
        if (closed || cached(page) != null) return
        if (inflight[page]?.let { !it.cancelling && !it.finished } == true) return
        val created = Entry(page, fetch).also {
            it.prefetchWanted = true
            it.prefetchFetch = fetch
            it.inQueue = QueueKind.PREFETCH
            inflight[page] = it
        }
        val targetRank = prefetchOrder[page] ?: Int.MAX_VALUE
        val insertIndex = queuedPrefetch.indexOfFirst { (prefetchOrder[it.page] ?: Int.MAX_VALUE) > targetRank }
        if (insertIndex < 0) {
            queuedPrefetch.addLast(created)
        } else {
            queuedPrefetch.add(insertIndex, created)
        }
    }

    private fun cancelEntryLocked(
        entry: Entry<T>,
        jobsToCancel: MutableList<Job>,
        deferredsToComplete: MutableList<CompletableDeferred<T?>>,
    ) {
        entry.cancelling = true
        entry.prefetchWanted = false
        entry.prefetchFetch = null
        if (inflight[entry.page] === entry) {
            inflight.remove(entry.page)
        }
        when (entry.inQueue) {
            QueueKind.FOREGROUND -> queuedForeground.remove(entry)
            QueueKind.PREFETCH -> queuedPrefetch.remove(entry)
            QueueKind.NONE -> Unit
        }
        entry.inQueue = QueueKind.NONE
        if (!entry.finished) {
            deferredsToComplete.add(entry.deferred)
        }
        entry.job?.let(jobsToCancel::add)
    }

    private fun collectDispatchLocked(): List<DispatchItem<T>> {
        if (closed) return emptyList()
        val plan = mutableListOf<DispatchItem<T>>()

        while (runningTotal < maxConcurrent && queuedForeground.isNotEmpty()) {
            val entry = queuedForeground.removeFirst()
            entry.inQueue = QueueKind.NONE
            if (entry.cancelling || entry.finished || inflight[entry.page] !== entry) continue
            if (entry.foregroundWaiters == 0) {
                if (entry.prefetchWanted) {
                    entry.inQueue = QueueKind.PREFETCH
                    queuedPrefetch.addFirst(entry)
                }
                continue
            }
            plan.add(prepareStartLocked(entry, asPrefetch = false))
        }

        while (runningTotal < maxConcurrent && runningPrefetch < maxPrefetch && queuedPrefetch.isNotEmpty()) {
            val entry = queuedPrefetch.removeFirst()
            entry.inQueue = QueueKind.NONE
            if (entry.cancelling || entry.finished || inflight[entry.page] !== entry) continue
            if (!entry.hasConsumer()) continue
            if (entry.foregroundWaiters > 0) {
                plan.add(prepareStartLocked(entry, asPrefetch = false))
            } else {
                plan.add(prepareStartLocked(entry, asPrefetch = true))
            }
        }

        return plan
    }

    private fun prepareStartLocked(entry: Entry<T>, asPrefetch: Boolean): DispatchItem<T> {
        entry.holdsSlot = true
        entry.usesPrefetchSlot = asPrefetch
        runningTotal++
        if (asPrefetch) runningPrefetch++
        val job = scope.launch(start = CoroutineStart.LAZY) { runEntry(entry) }
        entry.job = job
        return DispatchItem(entry, job)
    }

    private fun startDispatched(plan: List<DispatchItem<T>>) {
        for (item in plan) {
            item.job.invokeOnCompletion { onJobFinished(item.entry) }
            item.job.start()
        }
    }

    private suspend fun runEntry(entry: Entry<T>) {
        val shouldRun = synchronized(lock) {
            !closed && !entry.cancelling && inflight[entry.page] === entry
        }
        if (!shouldRun) return

        val value: T? = try {
            entry.fetch()
        } catch (cancel: CancellationException) {
            val completeAsNull = synchronized(lock) {
                entry.finished = true
                if (inflight[entry.page] === entry) inflight.remove(entry.page)
                closed || entry.cancelling
            }
            if (completeAsNull) {
                entry.deferred.complete(null)
            } else {
                entry.deferred.cancel(cancel)
            }
            throw cancel
        } catch (error: Throwable) {
            synchronized(lock) {
                entry.finished = true
                if (inflight[entry.page] === entry) inflight.remove(entry.page)
            }
            entry.deferred.completeExceptionally(error)
            return
        }

        val stillActive = currentCoroutineContext().isActive
        var discardValue = false
        val accepted: T? = synchronized(lock) {
            val isCurrent = inflight[entry.page] === entry
            entry.finished = true
            if (isCurrent) inflight.remove(entry.page)
            if (value == null) {
                null
            } else if (stillActive && !closed && !entry.cancelling && isCurrent) {
                cache(entry.page, value)
                value
            } else {
                discardValue = true
                null
            }
        }

        if (discardValue && value != null) {
            onDiscard(value)
        }
        entry.deferred.complete(accepted)
    }

    private fun onJobFinished(entry: Entry<T>) {
        val dispatchPlan = synchronized(lock) {
            if (!entry.finished) {
                entry.finished = true
                if (inflight[entry.page] === entry) inflight.remove(entry.page)
                when (entry.inQueue) {
                    QueueKind.FOREGROUND -> queuedForeground.remove(entry)
                    QueueKind.PREFETCH -> queuedPrefetch.remove(entry)
                    QueueKind.NONE -> Unit
                }
                entry.inQueue = QueueKind.NONE
            }
            if (entry.holdsSlot) {
                entry.holdsSlot = false
                runningTotal = (runningTotal - 1).coerceAtLeast(0)
                if (entry.usesPrefetchSlot) {
                    entry.usesPrefetchSlot = false
                    runningPrefetch = (runningPrefetch - 1).coerceAtLeast(0)
                }
            }
            if (!closed) collectDispatchLocked() else emptyList()
        }

        if (!entry.deferred.isCompleted) {
            entry.deferred.complete(null)
        }
        startDispatched(dispatchPlan)
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT = 4
        const val DEFAULT_MAX_PREFETCH = 2
    }
}
