package com.jmreader.ui.discover

import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.WeekCategory
import com.jmreader.data.model.WeekOptions
import com.jmreader.data.model.WeekType
import com.jmreader.ui.common.RefreshPolicy

import java.io.IOException

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class WeekStateTest {

    private fun sampleOptions() = WeekOptions(
        categories = listOf(
            WeekCategory(id = "p1", title = "第1期", time = "本周"),
            WeekCategory(id = "p2", title = "第2期", time = "上周"),
        ),
        type = listOf(
            WeekType(id = "manga", title = "漫畫"),
            WeekType(id = "hanman", title = ""),
        ),
    )

    @Test
    fun `initial options failure clears loading and retry refetches options then loads list`() = runTest {
        val state = WeekState()
        var optionsCalls = 0
        var listCalls = 0

        val firstAttempt = state.loadOptionsIfNeeded(now = { 1_000L }) {
            optionsCalls++
            throw IOException("network down")
        }
        assertFalse(firstAttempt)
        assertEquals(1, optionsCalls)
        assertNull(state.options.value)
        assertFalse(state.loading.value)
        assertNotNull(state.error.value)
        assertEquals("", state.period.value)

        // 重试时 options 仍为空，必须重新拉期数，且不能因为 period 为空而无操作
        state.reloadKey.intValue++
        val retryAttempt = state.loadOptionsIfNeeded(now = { 2_000L }) {
            optionsCalls++
            sampleOptions()
        }
        assertTrue(retryAttempt)
        assertEquals(2, optionsCalls)
        assertEquals("manga", state.type.value)
        assertEquals("p1", state.period.value)
        assertNull(state.error.value)

        val force = state.consumeReload(state.reloadKey.intValue)
        assertTrue(force)
        val loaded = state.loadListIfNeeded(force = force, now = { 2_100L }) { query ->
            listCalls++
            listOf(AlbumBrief(id = "${query.type}-${query.period}"))
        }
        assertTrue(loaded)
        assertEquals(1, listCalls)
        assertEquals(listOf("manga-p1"), state.albums.value.map { it.id })
        assertEquals(2_100L, state.loadedAt)
        assertFalse(state.loading.value)
    }

    @Test
    fun `options cancellation clears initial loading and propagates`() = runTest {
        val state = WeekState()
        try {
            state.loadOptionsIfNeeded(now = { 1_000L }) {
                throw CancellationException("tab switched")
            }
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        assertFalse(state.loading.value)
        assertNull(state.options.value)
    }

    @Test
    fun `options refresh failure keeps existing options and does not overwrite error`() = runTest {
        val state = WeekState()
        assertTrue(state.loadOptionsIfNeeded(now = { 1_000L }) { sampleOptions() })
        assertTrue(state.loadListIfNeeded(now = { 1_100L }) { listOf(AlbumBrief(id = "a1")) })

        val refreshed = state.loadOptionsIfNeeded(
            now = { 1_000L + RefreshPolicy.ListTtlMs },
        ) {
            throw IOException("stale refresh boom")
        }
        assertFalse(refreshed)
        assertNotNull(state.options.value)
        assertEquals(listOf("a1"), state.albums.value.map { it.id })
        assertNull(state.error.value)
    }

    @Test
    fun `empty categories after initial options success clears loading`() = runTest {
        val state = WeekState()
        val ok = state.loadOptionsIfNeeded(now = { 1_000L }) {
            WeekOptions(categories = emptyList(), type = emptyList())
        }
        assertTrue(ok)
        assertFalse(state.loading.value)
        assertNull(state.error.value)
    }

    @Test
    fun `failed condition B cannot reuse A list or loadedAt as cache for B`() = runTest {
        val state = WeekState().apply {
            type.value = "manga"
            period.value = "p1"
        }
        var calls = 0
        assertTrue(
            state.loadListIfNeeded(now = { 1_000L }) {
                calls++
                listOf(AlbumBrief(id = "A-1"))
            },
        )
        assertEquals(listOf("A-1"), state.albums.value.map { it.id })
        assertEquals(1_000L, state.loadedAt)

        // 切换到 B 且失败：清空展示中的 A 列表，缓存仍绑定到 A，不把 A 当作 B 的缓存
        state.period.value = "p2"
        assertFalse(
            state.loadListIfNeeded(now = { 1_500L }) {
                calls++
                throw IOException("B failed")
            },
        )
        assertEquals(2, calls)
        assertTrue(state.albums.value.isEmpty())
        assertNotNull(state.error.value)
        assertEquals(WeekQuery("manga", "p1"), state.cache?.query)
        assertEquals(1_000L, state.loadedAt)
        assertFalse(state.isCacheFreshFor(WeekQuery("manga", "p2"), 1_600L))
        assertTrue(state.isCacheFreshFor(WeekQuery("manga", "p1"), 1_600L))

        // 再次进入 B（TTL 内）必须重新发起请求，不能命中 A 的缓存
        assertTrue(
            state.loadListIfNeeded(now = { 1_700L }) { query ->
                calls++
                listOf(AlbumBrief(id = "${query.period}-fresh"))
            },
        )
        assertEquals(3, calls)
        assertEquals(listOf("p2-fresh"), state.albums.value.map { it.id })
        assertEquals(WeekQuery("manga", "p2"), state.cache?.query)
        assertEquals(1_700L, state.loadedAt)
    }

    @Test
    fun `cancelled condition B does not treat A list and loadedAt as B success cache`() = runTest {
        val state = WeekState().apply {
            type.value = "manga"
            period.value = "p1"
        }
        assertTrue(state.loadListIfNeeded(now = { 1_000L }) { listOf(AlbumBrief(id = "A-1")) })

        state.period.value = "p2"
        try {
            state.loadListIfNeeded(now = { 1_200L }) {
                throw CancellationException("switched tab")
            }
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        assertFalse(state.loading.value)
        assertTrue(state.albums.value.isEmpty())
        assertEquals(WeekQuery("manga", "p1"), state.cache?.query)
        assertEquals(1_000L, state.loadedAt)
        assertFalse(state.isCacheFreshFor(WeekQuery("manga", "p2"), 1_300L))

        // 切回 A 时，A 的有效缓存仍可免请求复用
        state.period.value = "p1"
        var called = false
        assertFalse(
            state.loadListIfNeeded(now = { 1_400L }) {
                called = true
                listOf(AlbumBrief(id = "should-not-fetch"))
            },
        )
        assertFalse(called)
        assertEquals(listOf("A-1"), state.albums.value.map { it.id })
        assertNull(state.error.value)
    }

    @Test
    fun `late response or failure from old query cannot overwrite active query or loading`() = runTest {
        val state = WeekState().apply {
            type.value = "manga"
            period.value = "p1"
        }
        val oldGate = CompletableDeferred<List<AlbumBrief>>()
        val newGate = CompletableDeferred<List<AlbumBrief>>()

        val oldJob = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadListIfNeeded(now = { 1_000L }) { oldGate.await() }
        }
        assertTrue(state.loading.value)

        state.period.value = "p2"
        val newJob = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadListIfNeeded(now = { 2_000L }) { newGate.await() }
        }
        assertTrue(state.loading.value)

        // 旧请求先失败：不得写入 error 或提前关掉新请求的 loading
        oldGate.completeExceptionally(IOException("stale failure"))
        assertFalse(oldJob.await())
        assertTrue(state.loading.value)
        assertNull(state.error.value)

        newGate.complete(listOf(AlbumBrief(id = "B-1")))
        assertTrue(newJob.await())
        assertEquals(listOf("B-1"), state.albums.value.map { it.id })
        assertEquals(WeekQuery("manga", "p2"), state.cache?.query)
        assertEquals(2_000L, state.loadedAt)

        // 再验证旧成功响应晚到也无法覆盖 B
        val staleSuccessGate = CompletableDeferred<List<AlbumBrief>>()
        state.period.value = "p1"
        val staleA = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadListIfNeeded(now = { 3_000L }) { staleSuccessGate.await() }
        }
        state.period.value = "p2"
        assertFalse(state.loadListIfNeeded(now = { 3_500L }) { error("should use cache") })

        staleSuccessGate.complete(listOf(AlbumBrief(id = "A-stale")))
        assertFalse(staleA.await())
        assertEquals(listOf("B-1"), state.albums.value.map { it.id })
        assertEquals(WeekQuery("manga", "p2"), state.cache?.query)
        assertEquals(2_000L, state.loadedAt)
    }

    @Test
    fun `older request for same query cannot overwrite newer retry`() = runTest {
        val state = WeekState().apply {
            type.value = "manga"
            period.value = "p1"
        }
        val firstGate = CompletableDeferred<List<AlbumBrief>>()
        val secondGate = CompletableDeferred<List<AlbumBrief>>()
        var call = 0

        val first = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadListIfNeeded(force = true, now = { 1_000L }) {
                call++
                if (call == 1) firstGate.await() else secondGate.await()
            }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadListIfNeeded(force = true, now = { 2_000L }) {
                call++
                if (call == 1) firstGate.await() else secondGate.await()
            }
        }

        secondGate.complete(listOf(AlbumBrief(id = "new")))
        assertTrue(second.await())
        assertEquals(listOf("new"), state.albums.value.map { it.id })
        assertEquals(2_000L, state.loadedAt)

        firstGate.complete(listOf(AlbumBrief(id = "old")))
        assertFalse(first.await())
        assertEquals(listOf("new"), state.albums.value.map { it.id })
        assertEquals(2_000L, state.loadedAt)
    }

    @Test
    fun `consumeReload triggers force once and preserves TTL cache afterwards`() = runTest {
        val state = WeekState().apply {
            type.value = "manga"
            period.value = "p1"
        }
        assertFalse(state.consumeReload(0))
        assertTrue(state.loadListIfNeeded(now = { 1_000L }) { listOf(AlbumBrief(id = "v1")) })

        state.reloadKey.intValue = 1
        assertTrue(state.consumeReload(state.reloadKey.intValue))
        assertTrue(state.loadListIfNeeded(force = true, now = { 2_000L }) { listOf(AlbumBrief(id = "v2")) })
        assertEquals(listOf("v2"), state.albums.value.map { it.id })

        // 切回 tab 时 reloadKey 仍为 1，不应再次 force
        assertFalse(state.consumeReload(state.reloadKey.intValue))
        var refetched = false
        assertFalse(
            state.loadListIfNeeded(force = false, now = { 2_500L }) {
                refetched = true
                listOf(AlbumBrief(id = "v3"))
            },
        )
        assertFalse(refetched)
        assertEquals(listOf("v2"), state.albums.value.map { it.id })
    }
}
