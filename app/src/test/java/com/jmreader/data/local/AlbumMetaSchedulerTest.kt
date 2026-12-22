package com.jmreader.data.local

import com.jmreader.data.model.AlbumDetail

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AlbumMetaSchedulerTest {

    private fun detail(
        id: Long,
        views: Int = id.toInt() * 10,
        likes: Int = id.toInt(),
        pages: Int = 20,
        tags: List<String> = emptyList(),
    ) = AlbumDetail(
        id = id,
        name = "album-$id",
        totalViews = views.toString(),
        likes = likes,
        totalPhotos = pages,
        tags = tags,
    )

    @Test
    fun `viewport scroll preempts waiting queue and drops offscreen not-yet-started items`() = runTest(StandardTestDispatcher()) {
        val started = mutableListOf<Long>()
        var active = 0
        var maxConcurrent = 0

        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 2, clock = { currentTime })
        val consumer = scheduler.newConsumer { aid ->
            started += aid
            active++
            if (active > maxConcurrent) maxConcurrent = active
            try {
                delay(300L)
                detail(aid)
            } finally {
                active--
            }
        }

        // t=0: first viewport starts 1 & 2 (3..12 wait in demand list, no coroutines parked).
        consumer.updateVisible((1..12).map { it.toString() })
        runCurrent()
        assertEquals(listOf(1L, 2L), started)

        // t=80: fast scroll directly to 49..60 before 1 & 2 finish.
        advanceTimeBy(80L)
        consumer.updateVisible((49..60).map { it.toString() })
        runCurrent()
        assertEquals(listOf(1L, 2L), started)

        advanceUntilIdle()

        // 3..48 were never started! Only in-flight (1, 2) + final viewport (49..60).
        assertEquals(listOf(1L, 2L) + (49L..60L).toList(), started)
        assertEquals(2, maxConcurrent)
        assertNotNull(scheduler["1"])
        assertNotNull(scheduler["2"])
        for (id in 49..60) {
            assertNotNull("Expected final viewport item $id cached", scheduler[id.toString()])
        }
        assertNull(scheduler["3"])
        assertNull(scheduler["48"])
        assertEquals(0, scheduler.snapshotStats().inFlightSize)
        assertEquals(0, scheduler.snapshotStats().runningCount)
    }

    @Test
    fun `in-flight item finishes boundedly on offscreen so scroll back reuses cache`() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 2, clock = { currentTime })
        val consumer = scheduler.newConsumer { aid ->
            calls++
            gate.await()
            detail(aid, views = 777)
        }

        consumer.updateVisible(listOf("10"))
        runCurrent()
        assertEquals(1, calls)

        // Item leaves viewport while already in-flight; must NOT be cancelled.
        consumer.updateVisible(emptyList())
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(777, scheduler["10"]?.views)

        // Scrolling back hits cache without a second fetch.
        consumer.updateVisible(listOf("10"))
        advanceUntilIdle()
        assertEquals(1, calls)
    }

    @Test
    fun `most recently active screen preempts older screen and deactivated overlay stops competing`() = runTest(StandardTestDispatcher()) {
        val started = mutableListOf<Long>()
        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 2, clock = { currentTime })

        val home = scheduler.newConsumer { aid ->
            started += aid
            delay(300L)
            detail(aid)
        }
        val search = scheduler.newConsumer { aid ->
            started += aid
            delay(300L)
            detail(aid)
        }

        home.updateVisible((1..12).map { it.toString() })
        runCurrent()
        assertEquals(listOf(1L, 2L), started)

        // Push overlay: deactivate home and activate search.
        advanceTimeBy(50L)
        home.setActive(false)
        search.setActive(true)
        search.updateVisible((101..112).map { it.toString() })
        advanceUntilIdle()

        // Home's queued 3..12 never started after switch.
        assertEquals(listOf(1L, 2L) + (101L..112L).toList(), started)

        // Pop overlay: home becomes active again, 1 & 2 are cached so 3..12 load next.
        search.dispose()
        home.setActive(true)
        advanceUntilIdle()
        for (id in 1..12) {
            assertNotNull(scheduler[id.toString()])
        }
        assertEquals(1, scheduler.snapshotStats().consumerCount)
    }

    @Test
    fun `reopening hidden viewport A with atomic setViewport B never dispatches stale A items`() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val started = mutableListOf<Long>()
        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 1, clock = { currentTime })
        val consumer = scheduler.newConsumer { aid ->
            started += aid
            if (aid == 1L) gate.await()
            detail(aid)
        }

        // Viewport A starts item "1" while "2", "3", "4" wait.
        consumer.setViewport(active = true, ids = listOf("1", "2", "3", "4"))
        runCurrent()
        assertEquals(listOf(1L), started)

        // Hide screen while "1" is still in-flight (using setActive(false) so old visibleIds A would
        // remain stale if the caller reactivated without an atomic viewport update).
        consumer.setActive(false)
        runCurrent()

        // Reopen directly showing viewport B via atomic setViewport.
        consumer.setViewport(active = true, ids = listOf("10", "11"))
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(1L, 10L, 11L), started)
        assertNull(scheduler["2"])
        assertNull(scheduler["3"])
        assertNull(scheduler["4"])
        assertNotNull(scheduler["10"])
        assertNotNull(scheduler["11"])
    }

    @Test
    fun `hiding viewport via setViewport false clears stale ids before reactivation`() = runTest(StandardTestDispatcher()) {
        val started = mutableListOf<Long>()
        val gate = CompletableDeferred<Unit>()
        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 1, clock = { currentTime })
        val consumer = scheduler.newConsumer { aid ->
            started += aid
            if (aid == 1L) gate.await()
            detail(aid)
        }

        consumer.setViewport(active = true, ids = listOf("1", "2", "3"))
        runCurrent()
        assertEquals(listOf(1L), started)

        consumer.setViewport(active = false, ids = emptyList())
        gate.complete(Unit)
        runCurrent()

        // Even if reactivated without new ids, stale "2"/"3" were cleared and must not run.
        consumer.setActive(true)
        advanceUntilIdle()
        assertEquals(listOf(1L), started)

        consumer.setViewport(active = true, ids = listOf("20"))
        advanceUntilIdle()
        assertEquals(listOf(1L, 20L), started)
    }

    @Test
    fun `multiple consumers sharing album id deduplicate and survive partial dispose`() = runTest(StandardTestDispatcher()) {
        var callsA = 0
        var callsB = 0
        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 1, clock = { currentTime })
        val consumerA = scheduler.newConsumer { aid ->
            callsA++
            delay(200L)
            detail(aid, views = 111)
        }
        val consumerB = scheduler.newConsumer { aid ->
            callsB++
            delay(200L)
            detail(aid, views = 222)
        }

        // Fill the single slot with "1" from consumerA while "42" is queued.
        consumerA.updateVisible(listOf("1", "42"))
        runCurrent()
        assertEquals(1, callsA)
        assertEquals(0, callsB)

        // consumerB also wants "42".
        consumerB.updateVisible(listOf("42"))
        runCurrent()

        // consumerA disposes before "42" starts; consumerB still owns "42".
        consumerA.dispose()
        advanceUntilIdle()

        assertEquals(1, callsA) // only "1"
        assertEquals(1, callsB) // "42" fetched via still-alive consumerB
        assertEquals(222, scheduler["42"]?.views)
    }

    @Test
    fun `multiple consumers share an already in-flight request and notify all subscribers`() = runTest(StandardTestDispatcher()) {
        var calls = 0
        val observedA = mutableListOf<AlbumMeta?>()
        val observedB = mutableListOf<AlbumMeta?>()
        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 2, clock = { currentTime })

        lateinit var unsubA: () -> Unit
        lateinit var unsubB: () -> Unit
        unsubA = scheduler.subscribe("42") { observedA += scheduler["42"] }
        unsubB = scheduler.subscribe("42") { observedB += scheduler["42"] }

        val consumerA = scheduler.newConsumer { aid ->
            calls++
            delay(150L)
            detail(aid, views = 555, tags = listOf("生肉"))
        }
        val consumerB = scheduler.newConsumer { aid ->
            calls++
            delay(150L)
            detail(aid, views = 999)
        }

        consumerA.updateVisible(listOf("42"))
        runCurrent()
        consumerB.updateVisible(listOf("42"))
        runCurrent()
        consumerA.dispose()
        advanceUntilIdle()

        assertEquals(1, calls)
        assertEquals(555, observedA.last()?.views)
        assertEquals(true, observedA.last()?.japanese)
        assertEquals(555, observedB.last()?.views)

        unsubA()
        unsubB()
        assertEquals(0, scheduler.snapshotStats().subscriberCount)
    }

    @Test
    fun `delayed initial subscribe invalidation never regresses newer worker meta to null`() = runTest(StandardTestDispatcher()) {
        val posted = ArrayDeque<Runnable>()
        val observed = mutableListOf<Int?>()
        val scheduler = AlbumMetaScheduler(
            scope = this,
            maxConcurrent = 1,
            clock = { currentTime },
            postNotification = { posted.addLast(it) },
        )

        // subscribe queues initial invalidation task T1 (not executed yet).
        val unsub = scheduler.subscribe("1") { observed += scheduler["1"]?.views }
        assertEquals(1, posted.size)
        val initialTask = posted.removeFirst()

        // IO worker finishes before T1 executes and queues T2.
        val consumer = scheduler.newConsumer { aid -> detail(aid, views = 777) }
        consumer.updateVisible(listOf("1"))
        advanceUntilIdle()
        assertEquals(1, posted.size)
        val workerTask = posted.removeFirst()

        // Execute worker notification first, then delayed initial notification.
        workerTask.run()
        initialTask.run()

        // Pull-latest semantics guarantee both observe 777; never regresses to null.
        assertEquals(listOf(777, 777), observed)
        unsub()
    }

    @Test
    fun `out-of-order fetch notification after clear never resurrects stale meta`() = runTest(StandardTestDispatcher()) {
        val posted = ArrayDeque<Runnable>()
        val observed = mutableListOf<Int?>()
        val scheduler = AlbumMetaScheduler(
            scope = this,
            maxConcurrent = 1,
            clock = { currentTime },
            postNotification = { posted.addLast(it) },
        )

        val unsub = scheduler.subscribe("1") { observed += scheduler["1"]?.views }
        posted.removeFirst().run() // initial null
        assertEquals(listOf<Int?>(null), observed)

        val consumer = scheduler.newConsumer { aid -> detail(aid, views = 555) }
        consumer.updateVisible(listOf("1"))
        advanceUntilIdle()
        val staleFetchNotify = posted.removeFirst()

        // clear() runs and notifies before staleFetchNotify is drained.
        scheduler.clear()
        val clearNotify = posted.removeFirst()

        clearNotify.run()
        staleFetchNotify.run()

        assertEquals(listOf<Int?>(null, null, null), observed)
        assertNull(scheduler["1"])
        unsub()
    }

    @Test
    fun `out-of-order notifications from sequential fetches never regress to older value`() = runTest(StandardTestDispatcher()) {
        val posted = ArrayDeque<Runnable>()
        val observed = mutableListOf<Int?>()
        var version = 0
        val scheduler = AlbumMetaScheduler(
            scope = this,
            maxConcurrent = 1,
            clock = { currentTime },
            postNotification = { posted.addLast(it) },
        )

        val unsub = scheduler.subscribe("1") { observed += scheduler["1"]?.views }
        posted.removeFirst().run()

        val c1 = scheduler.newConsumer { aid ->
            version++
            detail(aid, views = 111)
        }
        c1.updateVisible(listOf("1"))
        advanceUntilIdle()
        val firstNotify = posted.removeFirst()

        // Reset and clear cache so c2 fetches newer value 999.
        scheduler.stop()
        scheduler.clear()
        posted.removeFirst().run() // clear notification -> null
        val c2 = scheduler.newConsumer { aid ->
            version++
            detail(aid, views = 999)
        }
        c2.updateVisible(listOf("1"))
        advanceUntilIdle()
        val secondNotify = posted.removeFirst()

        // Deliver newer notification first, then delayed older notification.
        secondNotify.run()
        firstNotify.run()

        assertEquals(2, version)
        assertEquals(listOf(null, null, 999, 999), observed)
        unsub()
    }

    @Test
    fun `unsubscribed callback is skipped even when invalidation was already queued`() = runTest(StandardTestDispatcher()) {
        val posted = ArrayDeque<Runnable>()
        var called = 0
        val scheduler = AlbumMetaScheduler(
            scope = this,
            maxConcurrent = 1,
            clock = { currentTime },
            postNotification = { posted.addLast(it) },
        )

        val unsub = scheduler.subscribe("1") { called++ }
        assertEquals(1, posted.size)

        val consumer = scheduler.newConsumer { aid -> detail(aid, views = 444) }
        consumer.updateVisible(listOf("1"))
        advanceUntilIdle()
        assertEquals(2, posted.size)

        // Unsubscribe before draining either queued notification.
        unsub()
        while (posted.isNotEmpty()) {
            posted.removeFirst().run()
        }

        assertEquals(0, called)
        assertEquals(0, scheduler.snapshotStats().subscriberCount)
    }

    @Test
    fun `throwing subscriber does not block other subscribers or starve lazy jobs`() = runTest(StandardTestDispatcher()) {
        val observed = mutableListOf<String>()
        val started = mutableListOf<Long>()
        var shouldThrow = true
        val scheduler = AlbumMetaScheduler(
            scope = this,
            maxConcurrent = 1,
            clock = { currentTime },
        )

        val badUnsub = scheduler.subscribe("1") {
            if (shouldThrow) throw IllegalStateException("snapshot write failed")
        }
        val goodUnsub = scheduler.subscribe("1") {
            observed += "1:${scheduler["1"]?.views}"
        }
        val good2Unsub = scheduler.subscribe("2") {
            observed += "2:${scheduler["2"]?.views}"
        }

        // Initial notifications already ran without aborting subscribe or starving good listener.
        assertEquals(listOf("1:null", "2:null"), observed)

        val consumer = scheduler.newConsumer { aid ->
            started += aid
            detail(aid, views = aid.toInt() * 100)
        }
        consumer.updateVisible(listOf("1", "2", "3"))
        advanceUntilIdle()

        assertEquals(listOf(1L, 2L, 3L), started)
        assertEquals(100, scheduler["1"]?.views)
        assertEquals(200, scheduler["2"]?.views)
        assertEquals(300, scheduler["3"]?.views)
        assertTrue(observed.contains("1:100"))
        assertTrue(observed.contains("2:200"))
        assertEquals(0, scheduler.snapshotStats().runningCount)
        assertEquals(0, scheduler.snapshotStats().inFlightSize)

        // Also isolate exceptions during clear().
        scheduler.clear()
        assertEquals("1:null", observed[observed.size - 2])
        assertEquals("2:null", observed.last())

        shouldThrow = false
        badUnsub()
        goodUnsub()
        good2Unsub()
    }

    @Test
    fun `reserved lazy job cancelled before execution on stop clear dispose and viewport switch`() = runTest(StandardTestDispatcher()) {
        var calls = 0
        val started = mutableListOf<Long>()
        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 1, clock = { currentTime })

        // Case 1: stop() before runCurrent() cancels reserved job and frees slot immediately.
        val c1 = scheduler.newConsumer { aid ->
            calls++
            started += aid
            detail(aid)
        }
        c1.updateVisible(listOf("1"))
        assertEquals(1, scheduler.snapshotStats().runningCount)
        assertEquals(1, scheduler.snapshotStats().inFlightSize)
        scheduler.stop()
        assertEquals(0, scheduler.snapshotStats().runningCount)
        assertEquals(0, scheduler.snapshotStats().inFlightSize)

        val c2 = scheduler.newConsumer { aid ->
            calls++
            started += aid
            detail(aid)
        }
        c2.updateVisible(listOf("2"))
        runCurrent()
        assertEquals(listOf(2L), started)
        assertEquals(1, calls)

        // Case 2: clear() before runCurrent() cancels reserved job without invoking fetcher.
        c2.updateVisible(listOf("3"))
        assertEquals(1, scheduler.snapshotStats().runningCount)
        scheduler.clear()
        assertEquals(0, scheduler.snapshotStats().runningCount)
        assertEquals(0, scheduler.snapshotStats().inFlightSize)
        runCurrent()
        assertEquals(listOf(2L), started)

        // Case 3: dispose() before runCurrent() cancels reserved job without invoking fetcher.
        // Clear c2's viewport first so no other consumer immediately claims the freed slot.
        c2.updateVisible(emptyList())
        val c3 = scheduler.newConsumer { aid ->
            calls++
            started += aid
            detail(aid)
        }
        c3.updateVisible(listOf("4"))
        assertEquals(1, scheduler.snapshotStats().runningCount)
        c3.dispose()
        assertEquals(0, scheduler.snapshotStats().runningCount)
        assertEquals(0, scheduler.snapshotStats().inFlightSize)
        runCurrent()
        assertEquals(listOf(2L), started)

        // Case 4: updateVisible(B) before runCurrent() cancels reserved A and starts only B.
        c2.updateVisible(listOf("5"))
        c2.updateVisible(listOf("6"))
        runCurrent()
        assertEquals(listOf(2L, 6L), started)
        assertNull(scheduler["5"])
        assertNotNull(scheduler["6"])
        assertEquals(0, scheduler.snapshotStats().runningCount)
        assertEquals(0, scheduler.snapshotStats().inFlightSize)
    }

    @Test
    fun `cancelling scheduler scope before reserved job starts does not leak slots`() = runTest(StandardTestDispatcher()) {
        val childScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
        var calls = 0
        val scheduler = AlbumMetaScheduler(scope = childScope, maxConcurrent = 1, clock = { currentTime })
        val consumer = scheduler.newConsumer { aid ->
            calls++
            detail(aid)
        }

        consumer.updateVisible(listOf("1"))
        assertEquals(1, scheduler.snapshotStats().runningCount)
        childScope.cancel()
        runCurrent()

        assertEquals(0, calls)
        assertEquals(0, scheduler.snapshotStats().runningCount)
        assertEquals(0, scheduler.snapshotStats().inFlightSize)
    }

    @Test
    fun `cache respects capacity cap and evicts least recently used entry`() = runTest(StandardTestDispatcher()) {
        val scheduler = AlbumMetaScheduler(
            scope = this,
            maxConcurrent = 2,
            maxCacheEntries = 3,
            clock = { currentTime },
        )
        val consumer = scheduler.newConsumer { aid -> detail(aid) }

        consumer.updateVisible(listOf("1", "2", "3"))
        advanceUntilIdle()
        assertEquals(3, scheduler.snapshotStats().cacheSize)

        // Touch "1" so "2" becomes LRU.
        assertNotNull(scheduler["1"])

        consumer.updateVisible(listOf("4"))
        advanceUntilIdle()

        assertEquals(3, scheduler.snapshotStats().cacheSize)
        assertNotNull(scheduler["1"])
        assertNull(scheduler["2"])
        assertNotNull(scheduler["3"])
        assertNotNull(scheduler["4"])
    }

    @Test
    fun `failure cools down with exponential backoff without busy wait and retries while visible`() = runTest(StandardTestDispatcher()) {
        var attempts = 0
        val attemptTimes = mutableListOf<Long>()
        val scheduler = AlbumMetaScheduler(
            scope = this,
            maxConcurrent = 2,
            failureCooldownMs = 1_000L,
            maxRetryCooldownMs = 3_000L,
            clock = { currentTime },
        )
        val consumer = scheduler.newConsumer { aid ->
            attempts++
            attemptTimes += currentTime
            if (attempts <= 3) throw RuntimeException("transient #$attempts")
            detail(aid, views = 888)
        }

        consumer.updateVisible(listOf("7"))
        runCurrent()
        assertEquals(1, attempts)
        assertTrue(scheduler.snapshotStats().hasRetryTimer)

        // Before cooldown ends, no retry fires.
        advanceTimeBy(999L)
        runCurrent()
        assertEquals(1, attempts)

        // t=1000: retry #2 fails -> next backoff = 2000ms (t=3000).
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, attempts)

        advanceTimeBy(1_999L)
        runCurrent()
        assertEquals(2, attempts)

        // t=3000: retry #3 fails -> next backoff = 3000ms (capped at maxRetryCooldownMs, t=6000).
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(3, attempts)

        advanceTimeBy(2_999L)
        runCurrent()
        assertEquals(3, attempts)

        // t=6000: retry #4 succeeds and clears retry timer + failure entry.
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(4, attempts)
        assertEquals(listOf(0L, 1_000L, 3_000L, 6_000L), attemptTimes)
        assertEquals(888, scheduler["7"]?.views)
        assertEquals(0, scheduler.snapshotStats().failureSize)
        assertFalse(scheduler.snapshotStats().hasRetryTimer)
    }

    @Test
    fun `leaving viewport cancels pending retry timer`() = runTest(StandardTestDispatcher()) {
        var attempts = 0
        val scheduler = AlbumMetaScheduler(
            scope = this,
            failureCooldownMs = 1_000L,
            clock = { currentTime },
        )
        val consumer = scheduler.newConsumer {
            attempts++
            throw RuntimeException("fail")
        }

        consumer.updateVisible(listOf("9"))
        runCurrent()
        assertEquals(1, attempts)
        assertTrue(scheduler.snapshotStats().hasRetryTimer)

        consumer.updateVisible(emptyList())
        runCurrent()
        assertFalse(scheduler.snapshotStats().hasRetryTimer)

        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(1, attempts)
    }

    @Test
    fun `failure table stays bounded under mass failures`() = runTest(StandardTestDispatcher()) {
        val scheduler = AlbumMetaScheduler(
            scope = this,
            maxConcurrent = 2,
            maxFailureEntries = 5,
            failureCooldownMs = 10_000L,
            clock = { currentTime },
        )
        val consumer = scheduler.newConsumer {
            throw RuntimeException("boom")
        }

        for (id in 1..20) {
            consumer.updateVisible(listOf(id.toString()))
            runCurrent()
        }
        advanceTimeBy(100L)
        assertEquals(5, scheduler.snapshotStats().failureSize)
        consumer.dispose()
        assertFalse(scheduler.snapshotStats().hasRetryTimer)
    }

    @Test
    fun `stop and late callback cannot pollute replacement request or overwrite newer cache`() = runTest(StandardTestDispatcher()) {
        val oldGate = CompletableDeferred<Unit>()
        val newGate = CompletableDeferred<Unit>()
        val observed = mutableListOf<AlbumMeta?>()
        var callIndex = 0

        val scheduler = AlbumMetaScheduler(
            scope = this,
            maxConcurrent = 2,
            clock = { currentTime },
        )
        val unsub = scheduler.subscribe("5") { observed += scheduler["5"] }

        val consumer1 = scheduler.newConsumer { aid ->
            val idx = ++callIndex
            if (idx == 1) {
                oldGate.await()
                detail(aid, views = 111)
            } else {
                newGate.await()
                detail(aid, views = 999)
            }
        }
        consumer1.updateVisible(listOf("5"))
        runCurrent()
        assertEquals(1, callIndex)

        // Stop invalidates generation without cancelling the already-executing in-flight call.
        scheduler.stop()
        assertFalse(scheduler.snapshotStats().hasRetryTimer)
        assertEquals(0, scheduler.snapshotStats().consumerCount)
        assertEquals(0, scheduler.snapshotStats().inFlightSize)
        assertEquals(1, scheduler.snapshotStats().runningCount)

        // Replacement consumer starts a fresh request for the same album id on the second slot.
        val consumer2 = scheduler.newConsumer { aid ->
            ++callIndex
            newGate.await()
            detail(aid, views = 999)
        }
        consumer2.updateVisible(listOf("5"))
        runCurrent()
        assertEquals(2, callIndex)

        // Replacement finishes first with newer value 999.
        newGate.complete(Unit)
        runCurrent()
        assertEquals(999, scheduler["5"]?.views)

        // Old callback arrives late with stale value 111: must be completely ignored.
        oldGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(999, scheduler["5"]?.views)
        assertEquals(999, observed.last()?.views)
        assertEquals(0, scheduler.snapshotStats().inFlightSize)
        assertEquals(0, scheduler.snapshotStats().runningCount)
        unsub()
    }

    @Test
    fun `late failure after clear does not record failure cooldown`() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 2, clock = { currentTime })
        val consumer = scheduler.newConsumer { aid ->
            val n = ++calls
            if (n == 1) {
                gate.await()
                throw RuntimeException("stale failure")
            }
            detail(aid, views = 321)
        }
        consumer.updateVisible(listOf("12"))
        runCurrent()

        scheduler.clear()
        gate.complete(Unit)
        runCurrent()

        // The late failure from pre-clear must NOT record a cooldown, and the still-visible
        // consumer immediately triggers a fresh retry (calls == 2) that succeeds with 321.
        assertEquals(0, scheduler.snapshotStats().failureSize)
        assertEquals(321, scheduler["12"]?.views)
        assertEquals(2, calls)
    }

    @Test
    fun `invalid album ids and repeated identical visible lists do not leak or trigger fetches`() = runTest(StandardTestDispatcher()) {
        var calls = 0
        val scheduler = AlbumMetaScheduler(scope = this, maxConcurrent = 2, clock = { currentTime })
        val consumer = scheduler.newConsumer { aid ->
            calls++
            detail(aid)
        }

        consumer.updateVisible(listOf("", "abc", "-"))
        advanceUntilIdle()
        assertEquals(0, calls)
        assertEquals(0, scheduler.snapshotStats().cacheSize)
        assertEquals(0, scheduler.snapshotStats().failureSize)
        assertEquals(0, scheduler.snapshotStats().inFlightSize)

        consumer.updateVisible(listOf("1", "1", "2"))
        consumer.updateVisible(listOf("1", "2"))
        advanceUntilIdle()
        assertEquals(2, calls)
    }
}
