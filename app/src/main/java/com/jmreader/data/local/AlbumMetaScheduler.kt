package com.jmreader.data.local

import com.jmreader.data.model.AlbumDetail

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun AlbumDetail.toAlbumMeta(): AlbumMeta = AlbumMeta(
    views = viewCount,
    likes = likes,
    pages = totalPhotos,
    // 日文/日語是语言标签，生肉=未翻译的日文原版
    japanese = tags.any { tag ->
        tag.contains("日語") || tag.contains("日文") || tag.contains("生肉")
    },
)

/**
 * Pure-JVM scheduler for list card metadata badges (`/album`).
 *
 * Design guarantees:
 * - Bounded LRU metadata cache ([maxCacheEntries]) and bounded failure cooldown table ([maxFailureEntries]).
 * - Zero parked coroutines per queued item: demand is pulled from active consumers only when one of
 *   the [maxConcurrent] execution slots is free.
 * - Viewport-first preemption: higher [MetaConsumer] prioritySeq (most recently active/updated screen)
 *   and earlier viewport order always win the next free slot.
 * - Atomic viewport updates via [MetaConsumer.setViewport] so reactivating/switching a list never
 *   dispatches stale previously-hidden IDs.
 * - Multi-consumer ownership: identical album IDs across multiple active consumers share one fetch;
 *   dropping one consumer keeps the item queued/usable for remaining consumers.
 * - Offscreen / disposed / stopped not-yet-started items (including reserved LAZY jobs before
 *   fetch execution begins) are cancelled and dropped without starting a request; already-executing
 *   in-flight fetches finish boundedly so scrolling back reuses the result and shared calls are never cancelled.
 * - Pull-latest invalidation notifications dispatched outside the global lock via [postNotification],
 *   eliminating stale initial/clear/out-of-order state regressions, skipping unsubscribed callbacks,
 *   and isolating individual callback exceptions so scheduling is never starved.
 * - Failures cool down with capped exponential backoff and are never permanently blocked; at most one
 *   single retry timer coroutine runs while a failed item stays visible (no busy-wait).
 * - Generation + identity checks prevent late callbacks after [stop]/[clear] or superseded entries from
 *   mutating [inFlight], [cache], [failures], or notifying subscribers.
 */
internal class AlbumMetaScheduler(
    private val scope: CoroutineScope,
    private val maxConcurrent: Int = DEFAULT_MAX_CONCURRENT,
    private val maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val maxFailureEntries: Int = DEFAULT_MAX_FAILURE_ENTRIES,
    private val failureCooldownMs: Long = DEFAULT_FAILURE_COOLDOWN_MS,
    private val maxRetryCooldownMs: Long = DEFAULT_MAX_RETRY_COOLDOWN_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val postNotification: (Runnable) -> Unit = { task -> task.run() },
) {
    init {
        require(maxConcurrent >= 1) { "maxConcurrent must be >= 1, got $maxConcurrent" }
        require(maxCacheEntries >= 1) { "maxCacheEntries must be >= 1, got $maxCacheEntries" }
        require(maxFailureEntries >= 1) { "maxFailureEntries must be >= 1, got $maxFailureEntries" }
        require(failureCooldownMs >= 1L) { "failureCooldownMs must be >= 1, got $failureCooldownMs" }
        require(maxRetryCooldownMs >= failureCooldownMs) {
            "maxRetryCooldownMs ($maxRetryCooldownMs) must be >= failureCooldownMs ($failureCooldownMs)"
        }
    }

    interface MetaConsumer {
        fun updateVisible(ids: List<String>)
        fun setActive(active: Boolean)
        fun setViewport(active: Boolean, ids: List<String>)
        fun dispose()
    }

    internal data class Stats(
        val cacheSize: Int,
        val failureSize: Int,
        val consumerCount: Int,
        val subscriberCount: Int,
        val inFlightSize: Int,
        val runningCount: Int,
        val hasRetryTimer: Boolean,
    )

    private data class FailureState(val attempts: Int, val retryAtMs: Long)

    private class ConsumerState(
        val id: Long,
        val fetcher: suspend (Long) -> AlbumDetail,
        var active: Boolean = true,
        var visibleIds: List<String> = emptyList(),
        var prioritySeq: Long = 0L,
        var disposed: Boolean = false,
    )

    private class InFlightEntry(
        val albumId: String,
        val generation: Long,
        var job: Job? = null,
        var fetchStarted: Boolean = false,
        var released: Boolean = false,
    )

    private class Subscription(
        val onInvalidated: () -> Unit,
        @Volatile var active: Boolean = true,
    )

    private class PlannedStart(
        val entry: InFlightEntry,
        val job: Job,
    )

    private class DispatchOutcome(
        val starts: List<PlannedStart>,
        val cancelJobs: List<Job>,
    )

    private val lock = Any()

    // accessOrder = true: reads/writes refresh LRU order so hot entries survive eviction.
    private val cache = LinkedHashMap<String, AlbumMeta>(64, 0.75f, true)
    private val failures = LinkedHashMap<String, FailureState>(32, 0.75f, true)
    private val consumers = LinkedHashMap<Long, ConsumerState>()
    private val inFlight = HashMap<String, InFlightEntry>()
    private val subscribers = HashMap<String, LinkedHashSet<Subscription>>()

    private var nextConsumerId = 1L
    private var nextPrioritySeq = 1L
    private var generation = 0L
    private var runningCount = 0
    private var retryJob: Job? = null
    private var retryJobAtMs: Long = Long.MAX_VALUE

    operator fun get(albumId: String): AlbumMeta? = synchronized(lock) {
        cache[albumId]
    }

    fun newConsumer(fetcher: suspend (Long) -> AlbumDetail): MetaConsumer {
        val state = synchronized(lock) {
            val id = nextConsumerId++
            ConsumerState(id = id, fetcher = fetcher, prioritySeq = nextPrioritySeq++).also {
                consumers[id] = it
            }
        }
        return object : MetaConsumer {
            override fun updateVisible(ids: List<String>) {
                val outcome = synchronized(lock) {
                    applyViewportUpdateLocked(state, state.active, ids)
                }
                if (outcome != null) applyOutcome(outcome)
            }

            override fun setActive(active: Boolean) {
                val outcome = synchronized(lock) {
                    applyViewportUpdateLocked(state, active, null)
                }
                if (outcome != null) applyOutcome(outcome)
            }

            override fun setViewport(active: Boolean, ids: List<String>) {
                val outcome = synchronized(lock) {
                    applyViewportUpdateLocked(state, active, ids)
                }
                if (outcome != null) applyOutcome(outcome)
            }

            override fun dispose() {
                val outcome = synchronized(lock) {
                    if (state.disposed) return
                    state.disposed = true
                    state.active = false
                    state.visibleIds = emptyList()
                    consumers.remove(state.id)
                    val cancelOrphans = cancelUnstartedOrphansLocked()
                    val dispatched = dispatchLocked()
                    DispatchOutcome(
                        starts = dispatched.starts,
                        cancelJobs = cancelOrphans + dispatched.cancelJobs,
                    )
                }
                applyOutcome(outcome)
            }
        }
    }

    /**
     * Subscribes to invalidations for a single [albumId] without initiating or holding a network request.
     * Subscribers always pull the latest authoritative value via [get] inside [onInvalidated], so
     * concurrent completions or clears can never regress state.
     */
    fun subscribe(
        albumId: String,
        onInvalidated: () -> Unit,
    ): () -> Unit {
        val sub = Subscription(onInvalidated)
        synchronized(lock) {
            subscribers.getOrPut(albumId) { LinkedHashSet() }.add(sub)
        }
        deliverInvalidations(listOf(sub))
        return {
            synchronized(lock) {
                sub.active = false
                val set = subscribers[albumId] ?: return@synchronized
                set.remove(sub)
                if (set.isEmpty()) {
                    subscribers.remove(albumId)
                }
            }
        }
    }

    /**
     * Stops scheduling and detaches all active consumers and pending/in-flight ownership.
     * Already-executing fetches are NOT forcibly cancelled so shared calls are never interrupted,
     * and their late completions are ignored due to the incremented [generation].
     * Reserved jobs that have not started executing yet are cancelled and released immediately.
     */
    fun stop() {
        val cancelJobs = synchronized(lock) {
            generation++
            for (consumer in consumers.values) {
                consumer.disposed = true
                consumer.active = false
                consumer.visibleIds = emptyList()
            }
            consumers.clear()
            buildCancelAndDetachInFlightLocked()
        }
        cancelAll(cancelJobs)
    }

    /**
     * Clears cached metadata and failure cooldowns, advances [generation] so in-flight completions
     * from before the clear cannot repopulate stale data, cancels reserved unstarted jobs,
     * and invalidates active subscribers.
     */
    fun clear() {
        val cancelJobs: List<Job>
        val toNotify: List<Subscription>
        synchronized(lock) {
            generation++
            cache.clear()
            failures.clear()
            cancelJobs = buildCancelAndDetachInFlightLocked()
            toNotify = buildList {
                for (listeners in subscribers.values) {
                    addAll(listeners)
                }
            }
        }
        cancelAll(cancelJobs)
        deliverInvalidations(toNotify)
    }

    internal fun snapshotStats(): Stats = synchronized(lock) {
        Stats(
            cacheSize = cache.size,
            failureSize = failures.size,
            consumerCount = consumers.size,
            subscriberCount = subscribers.values.sumOf { it.size },
            inFlightSize = inFlight.size,
            runningCount = runningCount,
            hasRetryTimer = retryJob?.isActive == true,
        )
    }

    private fun applyViewportUpdateLocked(
        state: ConsumerState,
        newActive: Boolean,
        newIds: List<String>?,
    ): DispatchOutcome? {
        if (state.disposed) return null
        val normalized = newIds?.let { ids -> if (ids.size <= 1) ids.toList() else ids.distinct() }
        val activeChanged = state.active != newActive
        val idsChanged = normalized != null && state.visibleIds != normalized
        if (!activeChanged && !idsChanged) return null

        state.active = newActive
        if (normalized != null) {
            state.visibleIds = normalized
        }
        if (newActive) {
            // Touch cached visible entries so currently displayed works stay hot in LRU.
            if (normalized != null) {
                for (id in normalized) {
                    cache[id]
                }
            }
            state.prioritySeq = nextPrioritySeq++
        }
        val cancelOrphans = cancelUnstartedOrphansLocked()
        val dispatched = dispatchLocked()
        return DispatchOutcome(
            starts = dispatched.starts,
            cancelJobs = cancelOrphans + dispatched.cancelJobs,
        )
    }

    private fun buildCancelAndDetachInFlightLocked(): List<Job> {
        val cancelJobs = mutableListOf<Job>()
        for (entry in inFlight.values) {
            if (!entry.fetchStarted && !entry.released) {
                entry.released = true
                runningCount = (runningCount - 1).coerceAtLeast(0)
                entry.job?.let { cancelJobs.add(it) }
            }
        }
        inFlight.clear()
        clearRetryLocked()?.let { cancelJobs.add(it) }
        return cancelJobs
    }

    private fun cancelUnstartedOrphansLocked(): List<Job> {
        if (inFlight.isEmpty()) return emptyList()
        val cancelJobs = mutableListOf<Job>()
        val iter = inFlight.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            if (!entry.fetchStarted && !hasActiveDemandLocked(entry.albumId)) {
                iter.remove()
                if (!entry.released) {
                    entry.released = true
                    runningCount = (runningCount - 1).coerceAtLeast(0)
                }
                entry.job?.let { cancelJobs.add(it) }
            }
        }
        return cancelJobs
    }

    private fun hasActiveDemandLocked(albumId: String): Boolean {
        for (consumer in consumers.values) {
            if (consumer.active && !consumer.disposed && albumId in consumer.visibleIds) {
                return true
            }
        }
        return false
    }

    private fun dispatchLocked(): DispatchOutcome {
        if (!scope.isActive) {
            val cancelRetry = clearRetryLocked()
            return DispatchOutcome(
                starts = emptyList(),
                cancelJobs = if (cancelRetry != null) listOf(cancelRetry) else emptyList(),
            )
        }
        val starts = mutableListOf<PlannedStart>()
        val now = clock()

        while (runningCount < maxConcurrent) {
            val next = pickNextLocked(now) ?: break
            val (albumId, fetcher) = next
            val aid = albumId.toLongOrNull() ?: continue
            val entry = InFlightEntry(albumId = albumId, generation = generation)
            val job = scope.launch(start = CoroutineStart.LAZY) {
                executeFetch(entry, aid, fetcher)
            }
            entry.job = job
            inFlight[albumId] = entry
            runningCount++
            job.invokeOnCompletion {
                synchronized(lock) {
                    releaseEntryLocked(entry)
                }
            }
            starts.add(PlannedStart(entry, job))
        }

        val cancelRetry = updateRetryLocked(now)
        return DispatchOutcome(
            starts = starts,
            cancelJobs = if (cancelRetry != null) listOf(cancelRetry) else emptyList(),
        )
    }

    private fun pickNextLocked(now: Long): Pair<String, suspend (Long) -> AlbumDetail>? {
        val activeConsumers = consumers.values
            .filter { it.active && !it.disposed && it.visibleIds.isNotEmpty() }
            .sortedByDescending { it.prioritySeq }

        for (consumer in activeConsumers) {
            for (albumId in consumer.visibleIds) {
                if (isEligibleLocked(albumId, now)) {
                    return albumId to consumer.fetcher
                }
            }
        }

        return null
    }

    private fun isEligibleLocked(albumId: String, now: Long): Boolean {
        if (albumId.toLongOrNull() == null) return false
        if (cache[albumId] != null) return false
        if (inFlight.containsKey(albumId)) return false
        val fail = failures[albumId]
        if (fail != null && now < fail.retryAtMs) return false
        return true
    }

    private fun updateRetryLocked(now: Long): Job? {
        if (!scope.isActive || runningCount >= maxConcurrent) {
            return clearRetryLocked()
        }
        var minRetryAt = Long.MAX_VALUE
        for (consumer in consumers.values) {
            if (!consumer.active || consumer.disposed) continue
            for (albumId in consumer.visibleIds) {
                if (albumId.toLongOrNull() == null) continue
                if (cache[albumId] != null || inFlight.containsKey(albumId)) continue
                val fail = failures[albumId] ?: continue
                if (fail.retryAtMs > now && fail.retryAtMs < minRetryAt) {
                    minRetryAt = fail.retryAtMs
                }
            }
        }
        if (minRetryAt == Long.MAX_VALUE) {
            return clearRetryLocked()
        }
        val existing = retryJob
        if (existing != null && existing.isActive && retryJobAtMs == minRetryAt) {
            return null
        }
        val oldJob = clearRetryLocked()
        retryJobAtMs = minRetryAt
        val waitMs = (minRetryAt - now).coerceAtLeast(1L)
        val gen = generation
        val job = scope.launch {
            delay(waitMs)
            val outcome = synchronized(lock) {
                if (generation != gen) return@synchronized null
                if (retryJobAtMs == minRetryAt) {
                    retryJob = null
                    retryJobAtMs = Long.MAX_VALUE
                }
                dispatchLocked()
            }
            if (outcome != null) applyOutcome(outcome)
        }
        retryJob = job
        return oldJob
    }

    private fun clearRetryLocked(): Job? {
        val old = retryJob
        retryJob = null
        retryJobAtMs = Long.MAX_VALUE
        return old
    }

    private fun releaseEntryLocked(entry: InFlightEntry): Boolean {
        if (entry.released) return false
        entry.released = true
        runningCount = (runningCount - 1).coerceAtLeast(0)
        if (inFlight[entry.albumId] === entry) {
            inFlight.remove(entry.albumId)
        }
        return true
    }

    private fun cancelAll(jobs: List<Job>) {
        for (job in jobs) {
            try {
                job.cancel()
            } catch (_: Throwable) {
                // Keep cancelling remaining obsolete jobs.
            }
        }
    }

    private fun applyOutcome(outcome: DispatchOutcome) {
        cancelAll(outcome.cancelJobs)
        for (start in outcome.starts) {
            val started = try {
                start.job.start()
            } catch (_: Throwable) {
                false
            }
            if (!started) {
                synchronized(lock) {
                    releaseEntryLocked(start.entry)
                }
            }
        }
    }

    private fun deliverInvalidations(targets: List<Subscription>) {
        if (targets.isEmpty()) return
        try {
            postNotification {
                for (sub in targets) {
                    if (!sub.active) continue
                    try {
                        sub.onInvalidated()
                    } catch (_: Throwable) {
                        // Isolate individual callback failures so other subscribers and scheduling survive.
                    }
                }
            }
        } catch (_: Throwable) {
            // Never let notification dispatch failure starve slot release or subsequent fetches.
        }
    }

    private suspend fun executeFetch(
        entry: InFlightEntry,
        aid: Long,
        fetcher: suspend (Long) -> AlbumDetail,
    ) {
        var earlyOutcome: DispatchOutcome? = null
        val shouldRun = synchronized(lock) {
            if (entry.released || entry.generation != generation || inFlight[entry.albumId] !== entry) {
                false
            } else if (!hasActiveDemandLocked(entry.albumId)) {
                releaseEntryLocked(entry)
                earlyOutcome = dispatchLocked()
                false
            } else {
                entry.fetchStarted = true
                true
            }
        }
        if (!shouldRun) {
            earlyOutcome?.let(::applyOutcome)
            return
        }

        var meta: AlbumMeta? = null
        var failed = false
        try {
            meta = fetcher(aid).toAlbumMeta()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            failed = true
        } finally {
            var targets: List<Subscription> = emptyList()
            val outcome = synchronized(lock) {
                val isCurrent = inFlight[entry.albumId] === entry
                val releasedNow = releaseEntryLocked(entry)
                if (releasedNow && entry.generation == generation && isCurrent) {
                    if (meta != null) {
                        failures.remove(entry.albumId)
                        putCacheLocked(entry.albumId, meta)
                        targets = subscribers[entry.albumId]?.toList().orEmpty()
                    } else if (failed) {
                        recordFailureLocked(entry.albumId, clock())
                    }
                }
                dispatchLocked()
            }
            try {
                applyOutcome(outcome)
            } finally {
                if (targets.isNotEmpty()) {
                    deliverInvalidations(targets)
                }
            }
        }
    }

    private fun putCacheLocked(albumId: String, meta: AlbumMeta) {
        cache[albumId] = meta
        while (cache.size > maxCacheEntries) {
            val iter = cache.entries.iterator()
            if (!iter.hasNext()) break
            iter.next()
            iter.remove()
        }
    }

    private fun recordFailureLocked(albumId: String, now: Long) {
        val previous = failures[albumId]
        // Prune long-stale failure entries first so old transient failures never eat capacity.
        val iter = failures.entries.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            if (item.key != albumId && now - item.value.retryAtMs > maxRetryCooldownMs) {
                iter.remove()
            }
        }
        val attempts = if (previous == null || now - previous.retryAtMs > maxRetryCooldownMs) {
            1
        } else {
            previous.attempts + 1
        }
        val shift = (attempts - 1).coerceIn(0, 10)
        val rawCooldown = try {
            Math.multiplyExact(failureCooldownMs, 1L shl shift)
        } catch (_: ArithmeticException) {
            maxRetryCooldownMs
        }
        val cooldown = rawCooldown.coerceAtMost(maxRetryCooldownMs)
        failures[albumId] = FailureState(attempts = attempts, retryAtMs = now + cooldown)
        while (failures.size > maxFailureEntries) {
            val eldest = failures.entries.iterator()
            if (!eldest.hasNext()) break
            eldest.next()
            eldest.remove()
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT = 2
        const val DEFAULT_MAX_CACHE_ENTRIES = 500
        const val DEFAULT_MAX_FAILURE_ENTRIES = 256
        const val DEFAULT_FAILURE_COOLDOWN_MS = 30_000L
        const val DEFAULT_MAX_RETRY_COOLDOWN_MS = 5L * 60L * 1000L
    }
}
