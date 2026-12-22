package com.jmreader.data.page

import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PageLoadsTest {
    @Test
    fun `canceling the prefetch waiter keeps the page load shared`() = runTest {
        val result = CompletableDeferred<String>()
        val cache = mutableMapOf<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { page, image -> cache[page] = image },
        )
        var fetchCount = 0
        suspend fun fetch(): String {
            fetchCount++
            return result.await()
        }

        val prefetch = async { loads.load(1, ::fetch) }
        runCurrent()
        val visible = async { loads.load(1, ::fetch) }
        runCurrent()

        prefetch.cancelAndJoin()
        val reopened = async { loads.load(1, ::fetch) }
        runCurrent()
        result.complete("decoded image")

        assertEquals("decoded image", visible.await())
        assertEquals("decoded image", reopened.await())
        assertEquals("decoded image", loads.load(1, ::fetch))
        assertEquals(1, fetchCount)
    }

    @Test
    fun `a failed load can be retried`() = runTest {
        val cache = mutableMapOf<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { page, image -> cache[page] = image },
        )
        assertNull(loads.load(1) { null })
        assertEquals("retry", loads.load(1) { "retry" })
        assertEquals("retry", cache[1])
    }

    @Test
    fun `closing a store prevents late results from repopulating its cache`() = runTest {
        val result = CompletableDeferred<String>()
        val cache = mutableMapOf<Int, String>()
        val discarded = mutableListOf<String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { page, image -> cache[page] = image },
            onDiscard = { discarded.add(it) },
        )
        val visible = async { loads.load(1) { result.await() } }
        runCurrent()

        loads.close()
        result.complete("late image")
        assertNull(visible.await())
        runCurrent()

        assertNull(cache[1])
        assertTrue(discarded.isEmpty())
        assertNull(loads.load(1) { error("closed store started a new load") })
    }

    @Test
    fun `leaving prefetch window cancels pure prefetch but preserves shared foreground load`() = runTest {
        val gate1 = CompletableDeferred<String>()
        val gate2 = CompletableDeferred<String>()
        val cancelled = mutableListOf<Int>()
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
        )

        loads.updatePrefetch(
            listOf(
                1 to {
                    try {
                        gate1.await()
                    } finally {
                        if (!gate1.isCompleted) cancelled.add(1)
                    }
                },
                2 to {
                    try {
                        gate2.await()
                    } finally {
                        if (!gate2.isCompleted) cancelled.add(2)
                    }
                },
            ),
        )
        runCurrent()

        val visible1 = async { loads.load(1) { error("should share existing prefetch") } }
        runCurrent()

        // Both pages leave the prefetch window: page 1 has a foreground waiter, page 2 does not.
        loads.updatePrefetch(emptyList())
        runCurrent()

        assertEquals(listOf(2), cancelled)
        assertFalse(visible1.isCompleted)

        gate1.complete("page-1")
        assertEquals("page-1", visible1.await())
        assertEquals("page-1", cache[1])
        assertNull(cache[2])
    }

    @Test
    fun `running foreground pages demoting to prefetch do not starve new visible page`() = runTest {
        val gate1 = CompletableDeferred<String>()
        val gate2 = CompletableDeferred<String>()
        val gate3 = CompletableDeferred<String>()
        val gate4 = CompletableDeferred<String>()
        val pfGate3 = CompletableDeferred<String>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val cancelledPages = Collections.synchronizedList(mutableListOf<Int>())
        val fgStarts = Collections.synchronizedList(mutableListOf<Int>())
        val pfStarts = Collections.synchronizedList(mutableListOf<Int>())
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
            maxConcurrent = 4,
            maxPrefetch = 2,
        )

        fun fgFetch(page: Int, gate: CompletableDeferred<String>): suspend () -> String? = {
            val cur = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, cur) }
            fgStarts.add(page)
            var finished = false
            try {
                val value = gate.await()
                finished = true
                value
            } finally {
                if (!finished) cancelledPages.add(page)
                active.decrementAndGet()
            }
        }

        fun pfFetch(page: Int): suspend () -> String? = {
            val cur = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, cur) }
            pfStarts.add(page)
            try {
                when (page) {
                    1 -> gate1.await()
                    2 -> gate2.await()
                    3 -> pfGate3.await()
                    else -> "pf-$page"
                }
            } finally {
                active.decrementAndGet()
            }
        }

        // Start 2 pure prefetches (1, 2) and 2 foreground loads (3, 4) that are also in the prefetch window.
        loads.updatePrefetch(listOf(1, 2).map { it to pfFetch(it) })
        val fg3 = async { loads.load(3, fgFetch(3, gate3)) }
        val fg4 = async { loads.load(4, fgFetch(4, gate4)) }
        runCurrent()
        loads.updatePrefetch(listOf(1, 2, 3, 4).map { it to pfFetch(it) })
        runCurrent()
        assertEquals(4, active.get())
        assertEquals(listOf(1, 2), pfStarts)
        assertEquals(listOf(3, 4), fgStarts)

        // Cancel visible waiters in reverse order (4 then 3): both demote to pure prefetch while window is [1,2,3,4].
        fg4.cancelAndJoin()
        fg3.cancelAndJoin()
        runCurrent()

        // Both over-budget demoted tasks must be cancelled so new visible page 5 is NOT starved.
        assertTrue("demoted pages should be cancelled when prefetch budget is full: $cancelledPages", 3 in cancelledPages && 4 in cancelledPages)
        val visible5 = async {
            loads.load(5) {
                val cur = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, cur) }
                try {
                    "page-5"
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        runCurrent()

        assertTrue("visible page 5 must complete while pure prefetches 1 and 2 are still blocked", visible5.isCompleted)
        assertEquals("page-5", visible5.await())
        assertTrue("peak=${peak.get()} exceeded 4", peak.get() <= 4)

        // Releasing one prefetch slot re-runs page 3 before page 4 (current window order [1, 2, 3, 4]).
        gate1.complete("pf-1")
        runCurrent()
        assertEquals(listOf(1, 2, 3), pfStarts)
        assertNull(cache[3])
        assertNull(cache[4])

        pfGate3.complete("pf-3")
        runCurrent()
        assertEquals("pf-3", cache[3])
        assertEquals(listOf(1, 2, 3, 4), pfStarts)
        assertEquals("pf-4", cache[4])

        gate2.complete("pf-2")
        runCurrent()
        assertEquals(listOf(3, 4), fgStarts)
        assertEquals(0, active.get())
    }

    @Test
    fun `running foreground page demoting with prefetch headroom transfers quota without restart`() = runTest {
        val gate1 = CompletableDeferred<String>()
        val gate2 = CompletableDeferred<String>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val cancelled = Collections.synchronizedList(mutableListOf<Int>())
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
            maxConcurrent = 4,
            maxPrefetch = 2,
        )

        fun trackedFetch(page: Int, gate: CompletableDeferred<String>? = null): suspend () -> String? = {
            val cur = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, cur) }
            started.add(page)
            var finished = false
            try {
                val value = gate?.await() ?: "page-$page"
                finished = true
                value
            } finally {
                if (!finished) cancelled.add(page)
                active.decrementAndGet()
            }
        }

        // 1 pure prefetch (1) + 1 running foreground page (2) in window [1, 2].
        loads.updatePrefetch(listOf(1 to trackedFetch(1, gate1)))
        val fg2 = async { loads.load(2, trackedFetch(2, gate2)) }
        runCurrent()
        loads.updatePrefetch(listOf(1 to trackedFetch(1, gate1), 2 to trackedFetch(2, gate2)))
        runCurrent()
        assertEquals(2, active.get())

        // Demote 2: prefetch headroom exists (1 < 2), so 2 transfers to prefetch quota without cancelling.
        fg2.cancelAndJoin()
        runCurrent()
        assertTrue(cancelled.isEmpty())
        assertEquals(2, active.get())

        // Adding page 3 to prefetch window must NOT start yet because 1 and 2 occupy both prefetch slots.
        loads.updatePrefetch(
            listOf(
                1 to trackedFetch(1, gate1),
                2 to trackedFetch(2, gate2),
                3 to trackedFetch(3),
            ),
        )
        runCurrent()
        assertFalse("page 3 should stay throttled by transferred page 2", 3 in started)

        // Reserved foreground slots remain available for visible pages 4 and 5.
        val visible4 = async { loads.load(4, trackedFetch(4)) }
        val visible5 = async { loads.load(5, trackedFetch(5)) }
        runCurrent()
        assertEquals("page-4", visible4.await())
        assertEquals("page-5", visible5.await())
        assertTrue(peak.get() <= 4)

        // Completing page 1 frees a prefetch slot for page 3; page 2 completes once without restart.
        gate1.complete("page-1")
        runCurrent()
        assertTrue(3 in started)
        assertEquals("page-3", cache[3])
        assertEquals(1, started.count { it == 2 })

        gate2.complete("page-2")
        runCurrent()
        assertEquals("page-2", cache[2])
        assertEquals(0, active.get())
    }

    @Test
    fun `demoted over-budget native decode holds real slot until exit then unblocks visible page`() = runTest {
        val gate1 = CompletableDeferred<String>()
        val gate2 = CompletableDeferred<String>()
        val decode3 = CompletableDeferred<String>()
        val decode4 = CompletableDeferred<String>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val discarded = Collections.synchronizedList(mutableListOf<String>())
        val pfStarts = Collections.synchronizedList(mutableListOf<Int>())
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
            maxConcurrent = 4,
            maxPrefetch = 2,
            onDiscard = { discarded.add(it) },
        )

        fun nativeFetch(gate: CompletableDeferred<String>): suspend () -> String? = {
            val cur = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, cur) }
            try {
                withContext(NonCancellable) { gate.await() }
            } finally {
                active.decrementAndGet()
            }
        }

        fun pfFetch(page: Int): suspend () -> String? = {
            val cur = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, cur) }
            pfStarts.add(page)
            try {
                when (page) {
                    1 -> gate1.await()
                    2 -> gate2.await()
                    else -> "fresh-pf-$page"
                }
            } finally {
                active.decrementAndGet()
            }
        }

        loads.updatePrefetch(listOf(1 to pfFetch(1), 2 to pfFetch(2)))
        val fg3 = async { loads.load(3, nativeFetch(decode3)) }
        val fg4 = async { loads.load(4, nativeFetch(decode4)) }
        runCurrent()
        loads.updatePrefetch(listOf(1, 2, 3, 4).map { it to pfFetch(it) })
        runCurrent()
        assertEquals(4, active.get())

        // Demote 3 and 4 while stuck in NonCancellable decode.
        fg3.cancelAndJoin()
        fg4.cancelAndJoin()
        runCurrent()

        val visible5 = async {
            loads.load(5) {
                val cur = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, cur) }
                try {
                    "page-5"
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        runCurrent()

        // Both cancelling native tasks still occupy real slots, so page 5 must wait.
        assertFalse(visible5.isCompleted)
        assertEquals(4, active.get())
        assertEquals(4, peak.get())

        // Once decode3 exits, stale result is discarded and page 5 runs immediately in the freed slot.
        decode3.complete("stale-3")
        runCurrent()
        assertEquals("page-5", visible5.await())
        assertEquals(listOf("stale-3"), discarded)
        assertNull(cache[3])
        assertEquals(4, peak.get())

        decode4.complete("stale-4")
        runCurrent()
        assertEquals(listOf("stale-3", "stale-4"), discarded)
        assertNull(cache[4])

        // Releasing prefetch slots runs the requeued window entries for 3 and 4.
        gate1.complete("pf-1")
        gate2.complete("pf-2")
        runCurrent()
        assertEquals("fresh-pf-3", cache[3])
        assertEquals("fresh-pf-4", cache[4])
        assertEquals(listOf(1, 2, 3, 4), pfStarts)
        assertEquals(0, active.get())
    }

    @Test
    fun `immediate flip back after over-budget demotion waits for native exit and discards stale result`() = runTest {
        val gate1 = CompletableDeferred<String>()
        val oldDecode2 = CompletableDeferred<String>()
        val newDecode2 = CompletableDeferred<String>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val discarded = Collections.synchronizedList(mutableListOf<String>())
        val pfCalls = AtomicInteger(0)
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
            maxConcurrent = 2,
            maxPrefetch = 1,
            onDiscard = { discarded.add(it) },
        )

        loads.updatePrefetch(
            listOf(
                1 to {
                    val cur = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, cur) }
                    try {
                        gate1.await()
                    } finally {
                        active.decrementAndGet()
                    }
                },
            ),
        )
        val fg2 = async {
            loads.load(2) {
                val cur = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, cur) }
                try {
                    withContext(NonCancellable) { oldDecode2.await() }
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        runCurrent()
        loads.updatePrefetch(
            listOf(
                1 to { gate1.await() },
                2 to {
                    val cur = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, cur) }
                    pfCalls.incrementAndGet()
                    try {
                        newDecode2.await()
                    } finally {
                        active.decrementAndGet()
                    }
                },
            ),
        )
        runCurrent()
        assertEquals(2, active.get())

        // Demote 2 (cancels oldDecode2 and requeues page 2 using window fetch), then flip back immediately.
        fg2.cancelAndJoin()
        val reopened2 = async { loads.load(2) { error("should share requeued prefetch entry 2") } }
        runCurrent()
        assertFalse(reopened2.isCompleted)
        assertEquals(2, active.get())
        assertEquals(0, pfCalls.get())

        // Old native decode exits: stale result is discarded, fresh requeued entry runs.
        oldDecode2.complete("stale-2")
        runCurrent()
        assertEquals(listOf("stale-2"), discarded)
        assertNull(cache[2])
        assertEquals(1, pfCalls.get())
        assertFalse(reopened2.isCompleted)
        assertEquals(2, peak.get())

        newDecode2.complete("fresh-2")
        runCurrent()
        assertEquals("fresh-2", reopened2.await())
        assertEquals("fresh-2", cache[2])

        gate1.complete("pf-1")
        runCurrent()
        assertEquals(0, active.get())
    }

    @Test
    fun `cancelling last foreground waiter keeps queued prefetch throttled`() = runTest {
        val gate1 = CompletableDeferred<String>()
        val gate2 = CompletableDeferred<String>()
        val gate4 = CompletableDeferred<String>()
        val gate5 = CompletableDeferred<String>()
        val started = Collections.synchronizedList(mutableListOf<Int>())
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
            maxConcurrent = 4,
            maxPrefetch = 2,
        )

        loads.updatePrefetch(
            listOf(
                1 to {
                    started.add(1)
                    gate1.await()
                },
                2 to {
                    started.add(2)
                    gate2.await()
                },
                3 to {
                    started.add(3)
                    "page-3"
                },
            ),
        )
        runCurrent()
        assertEquals(listOf(1, 2), started)

        // Fill remaining 2 foreground slots so page 3 stays queued even after promotion.
        val fg4 = async {
            loads.load(4) {
                started.add(4)
                gate4.await()
            }
        }
        val fg5 = async {
            loads.load(5) {
                started.add(5)
                gate5.await()
            }
        }
        runCurrent()
        assertEquals(listOf(1, 2, 4, 5), started)

        // Promote queued page 3 with a foreground waiter, then cancel it before any slot frees.
        val fg3 = async { loads.load(3) { error("should share queued prefetch 3") } }
        runCurrent()
        fg3.cancelAndJoin()
        runCurrent()

        // Free foreground slot 4 while prefetch slots 1 & 2 are still busy:
        // page 3 must NOT start because it demoted back to pure prefetch.
        gate4.complete("page-4")
        assertEquals("page-4", fg4.await())
        runCurrent()
        assertFalse(3 in started)

        // Free prefetch slot 1: now page 3 can run.
        gate1.complete("page-1")
        gate2.complete("page-2")
        gate5.complete("page-5")
        runCurrent()
        assertEquals("page-5", fg5.await())
        assertTrue(3 in started)
        assertEquals("page-3", cache[3])
    }

    @Test
    fun `last foreground waiter leaving cancels non-prefetched load`() = runTest {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
        )

        val waiter = async {
            loads.load(7) {
                started.complete(Unit)
                try {
                    CompletableDeferred<String>().await()
                } finally {
                    cancelled.complete(Unit)
                }
            }
        }
        runCurrent()
        assertTrue(started.isCompleted)

        waiter.cancelAndJoin()
        runCurrent()
        assertTrue(cancelled.isCompleted)
        assertNull(cache[7])
    }

    @Test
    fun `queued prefetch joined by visible page uses reserved foreground capacity`() = runTest {
        val gate2 = CompletableDeferred<String>()
        val gate3 = CompletableDeferred<String>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val starts = ConcurrentHashMap<Int, AtomicInteger>()
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
            maxConcurrent = 4,
            maxPrefetch = 2,
        )

        fun makeFetch(page: Int): suspend () -> String? = {
            val cur = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, cur) }
            starts.computeIfAbsent(page) { AtomicInteger(0) }.incrementAndGet()
            try {
                when (page) {
                    2 -> gate2.await()
                    3 -> gate3.await()
                    else -> {
                        delay(50)
                        "page-$page"
                    }
                }
            } finally {
                active.decrementAndGet()
            }
        }

        loads.updatePrefetch(listOf(2, 3, 4, 5).map { it to makeFetch(it) })
        runCurrent()
        assertEquals(2, active.get())
        assertEquals(1, starts[2]?.get() ?: 0)
        assertEquals(1, starts[3]?.get() ?: 0)
        assertEquals(0, starts[4]?.get() ?: 0)
        assertEquals(0, starts[5]?.get() ?: 0)

        val t0 = testScheduler.currentTime
        val visible5 = async { loads.load(5, makeFetch(5)) }
        advanceTimeBy(50)
        runCurrent()

        assertTrue("visible page 5 should finish using reserved foreground slot", visible5.isCompleted)
        assertEquals("page-5", visible5.await())
        assertEquals(50L, testScheduler.currentTime - t0)
        assertEquals(1, starts[5]?.get() ?: 0)
        assertEquals(0, starts[4]?.get() ?: 0)
        assertTrue(peak.get() <= 4)

        gate2.complete("page-2")
        gate3.complete("page-3")
        advanceTimeBy(100)
        runCurrent()
        assertEquals(0, active.get())
        assertEquals("page-4", cache[4])
    }

    @Test
    fun `immediate flip back starts new load and stale result is discarded without overwriting cache`() = runTest {
        val oldDecodeGate = CompletableDeferred<String>()
        val newDecodeGate = CompletableDeferred<String>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val discarded = Collections.synchronizedList(mutableListOf<String>())
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
            maxConcurrent = 1,
            maxPrefetch = 1,
            onDiscard = { discarded.add(it) },
        )

        var attempt = 0
        fun makeFetch(): suspend () -> String? {
            val id = ++attempt
            return {
                val cur = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, cur) }
                try {
                    if (id == 1) {
                        withContext(NonCancellable) {
                            oldDecodeGate.await()
                        }
                    } else {
                        newDecodeGate.await()
                    }
                } finally {
                    active.decrementAndGet()
                }
            }
        }

        // Start page 5 as prefetch (attempt 1).
        loads.updatePrefetch(listOf(5 to makeFetch()))
        runCurrent()
        assertEquals(1, active.get())

        // Leave window: cancels attempt 1, which is stuck inside NonCancellable native decode.
        loads.updatePrefetch(emptyList())
        runCurrent()
        assertEquals(1, active.get())

        // Immediately flip back to page 5: must NOT reuse attempt 1, and must wait for slot.
        val reloaded = async { loads.load(5, makeFetch()) }
        runCurrent()
        assertFalse(reloaded.isCompleted)
        assertEquals(1, active.get())

        // Old native decode returns stale image: must be discarded, must NOT populate cache or complete reloaded.
        oldDecodeGate.complete("stale-1")
        runCurrent()
        assertEquals(listOf("stale-1"), discarded)
        assertNull(cache[5])
        assertFalse(reloaded.isCompleted)
        assertEquals(1, peak.get())

        // Now new attempt completes and populates cache.
        newDecodeGate.complete("fresh-2")
        runCurrent()
        assertEquals("fresh-2", reloaded.await())
        assertEquals("fresh-2", cache[5])
        assertEquals(listOf("stale-1"), discarded)
        assertEquals(0, active.get())
    }

    @Test
    fun `non-cancellable decode keeps slot occupied until truly exited`() = runTest {
        val stuckDecode = CompletableDeferred<String>()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val startedPages = Collections.synchronizedList(mutableListOf<Int>())
        val discarded = Collections.synchronizedList(mutableListOf<String>())
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
            maxConcurrent = 4,
            maxPrefetch = 2,
            onDiscard = { discarded.add(it) },
        )

        fun blockNative(page: Int): suspend () -> String? = {
            val cur = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, cur) }
            startedPages.add(page)
            try {
                withContext(NonCancellable) {
                    stuckDecode.await()
                }
            } finally {
                active.decrementAndGet()
            }
        }

        // Fill all 4 slots: 2 prefetch + 2 foreground.
        loads.updatePrefetch(listOf(1 to blockNative(1), 2 to blockNative(2)))
        val fg3 = async { loads.load(3, blockNative(3)) }
        val fg4 = async { loads.load(4, blockNative(4)) }
        runCurrent()
        assertEquals(4, active.get())

        // Cancel page 1 (still stuck in NonCancellable native decode) and request page 5.
        loads.updatePrefetch(emptyList())
        val fg5 = async { loads.load(5) { "page-5" } }
        runCurrent()

        // Page 5 must wait because page 1 has NOT exited its native decode yet.
        assertFalse(fg5.isCompleted)
        assertEquals(4, active.get())
        assertEquals(4, peak.get())

        // Release native decodes: stale page 1 & 2 discarded, page 5 then runs within cap.
        stuckDecode.complete("native")
        runCurrent()
        assertEquals("page-5", fg5.await())
        assertEquals("native", fg3.await())
        assertEquals("native", fg4.await())
        assertEquals(4, peak.get())
        assertEquals(2, discarded.size)
        assertNull(cache[1])
        assertNull(cache[2])
        assertEquals("native", cache[3])
        assertEquals("native", cache[4])
        assertEquals("page-5", cache[5])
        assertEquals(0, active.get())
    }

    @Test
    fun `prefetch exception does not crash scope and page can be retried`() = runTest {
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
        )

        loads.updatePrefetch(listOf(1 to { throw IllegalStateException("boom") }))
        runCurrent()
        assertNull(cache[1])

        assertEquals("recovered", loads.load(1) { "recovered" })
        assertEquals("recovered", cache[1])
    }

    @Test
    fun `close cancels queued work immediately without starting it and unblocks waiters`() = runTest {
        val gate = CompletableDeferred<String>()
        val started = AtomicInteger(0)
        val discarded = Collections.synchronizedList(mutableListOf<String>())
        val cache = ConcurrentHashMap<Int, String>()
        val loads = PageLoads(
            scope = backgroundScope,
            cached = cache::get,
            cache = { p, v -> cache[p] = v },
            maxConcurrent = 1,
            maxPrefetch = 1,
            onDiscard = { discarded.add(it) },
        )

        val fg1 = async {
            loads.load(1) {
                started.incrementAndGet()
                withContext(NonCancellable) { gate.await() }
            }
        }
        runCurrent()
        val fg2 = async {
            loads.load(2) {
                started.incrementAndGet()
                "should-not-start"
            }
        }
        loads.updatePrefetch(
            listOf(
                3 to {
                    started.incrementAndGet()
                    "should-not-start"
                },
            ),
        )
        runCurrent()
        assertEquals(1, started.get())

        loads.close()
        assertNull(fg1.await())
        assertNull(fg2.await())

        gate.complete("late-1")
        runCurrent()
        assertEquals(1, started.get())
        assertEquals(listOf("late-1"), discarded)
        assertTrue(cache.isEmpty())
    }

    @Test
    fun `synthetic fast swipe benchmark matches constraints`() = runTest {
        val swipeScopeJob = SupervisorJob(backgroundScope.coroutineContext[Job])
        val swipeScope = CoroutineScope(backgroundScope.coroutineContext + swipeScopeJob)
        val swipeActive = AtomicInteger(0)
        val swipePeak = AtomicInteger(0)
        val swipeStarted = AtomicInteger(0)
        val swipeCancelled = AtomicInteger(0)
        val swipeDiscarded = AtomicInteger(0)
        val swipeCompleted = Collections.synchronizedList(mutableListOf<Int>())
        val swipeOffscreenZeroWaiter = Collections.synchronizedList(mutableListOf<Int>())
        val swipeCache = ConcurrentHashMap<Int, String>()
        val visibleJobs = mutableMapOf<Int, Job>()
        var currentWindow = emptySet<Int>()

        val swipeLoads = PageLoads(
            scope = swipeScope,
            cached = swipeCache::get,
            cache = { p, v -> swipeCache[p] = v },
            maxConcurrent = 4,
            maxPrefetch = 2,
            onDiscard = { swipeDiscarded.incrementAndGet() },
        )

        fun swipeFetch(page: Int): suspend () -> String? = {
            val cur = swipeActive.incrementAndGet()
            swipePeak.updateAndGet { maxOf(it, cur) }
            swipeStarted.incrementAndGet()
            var finishedNormally = false
            try {
                delay(100)
                withContext(NonCancellable) {
                    delay(40)
                }
                currentCoroutineContext().ensureActive()
                finishedNormally = true
                swipeCompleted.add(page)
                val hasVisible = visibleJobs[page]?.isActive == true
                if (!hasVisible && page !in currentWindow) {
                    swipeOffscreenZeroWaiter.add(page)
                }
                "page-$page"
            } finally {
                if (!finishedNormally) swipeCancelled.incrementAndGet()
                swipeActive.decrementAndGet()
            }
        }

        for (p in 1..15) {
            visibleJobs.remove(p - 1)?.cancel()
            val window = (p..minOf(20, p + 3)).toList()
            currentWindow = window.toSet()
            visibleJobs[p] = launch { swipeLoads.load(p, swipeFetch(p)) }
            swipeLoads.updatePrefetch(window.map { it to swipeFetch(it) })
            advanceTimeBy(20)
            runCurrent()
        }

        visibleJobs.remove(15)?.cancel()
        val finalWindow = listOf(16, 17, 18, 19)
        currentWindow = finalWindow.toSet()
        swipeLoads.updatePrefetch(finalWindow.map { it to swipeFetch(it) })
        val tStart = testScheduler.currentTime
        val targetJob = async { swipeLoads.load(16, swipeFetch(16)) }
        visibleJobs[16] = targetJob
        runCurrent()
        val res = targetJob.await()
        val visibleWaitMs = testScheduler.currentTime - tStart
        val tAfterVisible = testScheduler.currentTime
        val swipeDrainSteps = drainScope(testScheduler, swipeScopeJob, swipeActive, "after fast swipe")
        val tAfterDrain = testScheduler.currentTime
        swipeLoads.close()
        swipeScope.cancel()

        assertEquals("page-16", res)
        assertTrue("peak=${swipePeak.get()} exceeded 4", swipePeak.get() <= 4)
        assertEquals(0, swipeOffscreenZeroWaiter.size)
        assertEquals(0, swipeActive.get())

        println(
            "AFTER_FAST_SWIPE(virtual_ms): peakConcurrent=${swipePeak.get()} " +
                "started=${swipeStarted.get()} cancelled=${swipeCancelled.get()} " +
                "discarded=${swipeDiscarded.get()} completed=${swipeCompleted.size} " +
                "completedPages=$swipeCompleted " +
                "offscreenZeroWaiterCompleted=${swipeOffscreenZeroWaiter.size} " +
                "offscreenPages=$swipeOffscreenZeroWaiter " +
                "visible16WaitMs=$visibleWaitMs tAfterVisible=$tAfterVisible tAfterDrain=$tAfterDrain " +
                "drainRounds=$swipeDrainSteps cacheSize=${swipeCache.size} res=$res",
        )
    }

    @Test
    fun `synthetic foreground takeover benchmark matches constraints`() = runTest {
        val takeScopeJob = SupervisorJob(backgroundScope.coroutineContext[Job])
        val takeScope = CoroutineScope(backgroundScope.coroutineContext + takeScopeJob)
        val gate2 = CompletableDeferred<String>()
        val gate3 = CompletableDeferred<String>()
        val takeActive = AtomicInteger(0)
        val takePeak = AtomicInteger(0)
        val takeStarts = ConcurrentHashMap<Int, AtomicInteger>()
        val takeCache = ConcurrentHashMap<Int, String>()
        val takeLoads = PageLoads(
            scope = takeScope,
            cached = takeCache::get,
            cache = { p, v -> takeCache[p] = v },
            maxConcurrent = 4,
            maxPrefetch = 2,
        )

        fun takeFetch(page: Int): suspend () -> String? = {
            val cur = takeActive.incrementAndGet()
            takePeak.updateAndGet { maxOf(it, cur) }
            takeStarts.computeIfAbsent(page) { AtomicInteger(0) }.incrementAndGet()
            try {
                when (page) {
                    2 -> gate2.await()
                    3 -> gate3.await()
                    else -> {
                        delay(50)
                        "page-$page"
                    }
                }
            } finally {
                takeActive.decrementAndGet()
            }
        }

        takeLoads.updatePrefetch(listOf(2, 3, 4, 5).map { it to takeFetch(it) })
        runCurrent()
        val takeT0 = testScheduler.currentTime
        val visible5 = async { takeLoads.load(5, takeFetch(5)) }
        advanceTimeBy(50)
        runCurrent()
        val visible5CompletedBeforeGates = visible5.isCompleted
        val visible5WaitMs = if (visible5CompletedBeforeGates) testScheduler.currentTime - takeT0 else -1L
        gate2.complete("page-2")
        gate3.complete("page-3")
        val takeDrainSteps = drainScope(testScheduler, takeScopeJob, takeActive, "after takeover")
        takeLoads.close()
        takeScope.cancel()

        assertTrue(visible5CompletedBeforeGates)
        assertEquals(50L, visible5WaitMs)
        assertEquals(1, takeStarts[5]?.get() ?: 0)
        assertTrue(takePeak.get() <= 4)

        println(
            "AFTER_TAKEOVER(virtual_ms): peakConcurrent=${takePeak.get()} " +
                "visible5CompletedBeforeGates=$visible5CompletedBeforeGates " +
                "visible5WaitMs=$visible5WaitMs fetchStarts5=${takeStarts[5]?.get() ?: 0} " +
                "drainRounds=$takeDrainSteps allStarts=${takeStarts.toSortedMap().mapValues { it.value.get() }}",
        )
    }

    @Test
    fun `synthetic burst prefetch and foreground benchmark matches constraints`() = runTest {
        val burstScopeJob = SupervisorJob(backgroundScope.coroutineContext[Job])
        val burstScope = CoroutineScope(backgroundScope.coroutineContext + burstScopeJob)
        val burstActive = AtomicInteger(0)
        val burstPeak = AtomicInteger(0)
        val burstStarted = AtomicInteger(0)
        val burstCompleted = AtomicInteger(0)
        val burstCache = ConcurrentHashMap<Int, String>()
        val burstLoads = PageLoads(
            scope = burstScope,
            cached = burstCache::get,
            cache = { p, v -> burstCache[p] = v },
            maxConcurrent = 4,
            maxPrefetch = 2,
        )

        fun burstFetch(page: Int): suspend () -> String? = {
            val cur = burstActive.incrementAndGet()
            burstPeak.updateAndGet { maxOf(it, cur) }
            burstStarted.incrementAndGet()
            try {
                delay(100)
                burstCompleted.incrementAndGet()
                "page-$page"
            } finally {
                burstActive.decrementAndGet()
            }
        }

        burstLoads.updatePrefetch(listOf(1, 2, 3, 4, 5, 6).map { it to burstFetch(it) })
        runCurrent()
        val burstT0 = testScheduler.currentTime
        val fgJobs = listOf(5, 6, 7, 8, 9).associateWith { page ->
            async {
                val value = burstLoads.load(page, burstFetch(page))
                (testScheduler.currentTime - burstT0) to value
            }
        }
        val fgResults = fgJobs.mapValues { it.value.await() }
        val burstDrainSteps = drainScope(testScheduler, burstScopeJob, burstActive, "after burst")
        val burstTAfterDrain = testScheduler.currentTime
        burstLoads.close()
        burstScope.cancel()

        assertTrue("peak=${burstPeak.get()} exceeded 4", burstPeak.get() <= 4)
        assertTrue(fgResults.values.all { it.second != null })
        assertEquals(0, burstActive.get())

        println(
            "AFTER_BURST(virtual_ms): peakConcurrent=${burstPeak.get()} " +
                "started=${burstStarted.get()} completed=${burstCompleted.get()} " +
                "fgWaitMs=${fgResults.toSortedMap().mapValues { it.value.first }} " +
                "tAfterDrain=$burstTAfterDrain drainRounds=$burstDrainSteps",
        )
    }

    private fun drainScope(
        scheduler: TestCoroutineScheduler,
        scopeJob: Job,
        activeExecutions: AtomicInteger,
        label: String,
        maxVirtualMs: Long = 5_000L,
        stepMs: Long = 10L,
    ): Int {
        scheduler.runCurrent()
        val start = scheduler.currentTime
        var steps = 0
        while (scheduler.currentTime - start <= maxVirtualMs) {
            steps++
            if (scopeJob.children.none { it.isActive } && activeExecutions.get() == 0) {
                return steps
            }
            scheduler.advanceTimeBy(stepMs)
            scheduler.runCurrent()
        }
        throw AssertionError(
            "$label did not drain within ${maxVirtualMs}ms " +
                "(remainingChildren=${scopeJob.children.count { it.isActive }}, " +
                "activeExecutions=${activeExecutions.get()})",
        )
    }
}
