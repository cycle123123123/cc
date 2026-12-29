package com.jmreader.ui.common

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PagedListTest {
    @Test fun placeholdersDoNotTriggerPaginationOrShareMutableState() = runTest {
        val first = PagedList.empty<String> { it }
        val second = PagedList.empty<String> { it }
        assertFalse(first.hasMore)
        assertFalse(first.loadMore())
        first.refresh()
        assertTrue(first.loaded)
        assertFalse(second.loaded)
    }


    private fun paged(
        pages: Map<Int, List<String>>,
        totals: Map<Int, Int> = emptyMap(),
        failOn: Int? = null,
    ) = PagedList<String>(
        keyOf = { it },
        fetch = { page ->
            if (page == failOn) throw IllegalStateException("boom")
            PageResult(pages[page].orEmpty(), totals[page] ?: Int.MAX_VALUE)
        },
    )

    @Test
    fun `refresh loads first page`() = runTest {
        val list = paged(mapOf(1 to listOf("a", "b")), mapOf(1 to 5))
        list.refresh()

        assertEquals(listOf("a", "b"), list.items)
        assertEquals(5, list.total)
        assertTrue(list.hasMore)
        assertTrue(list.loaded)
        assertNull(list.error)
    }

    @Test
    fun `loadMore appends without duplicates`() = runTest {
        val list = paged(
            mapOf(1 to listOf("a", "b"), 2 to listOf("b", "c")),
            mapOf(1 to 4, 2 to 4),
        )
        list.refresh()
        list.loadMore()

        assertEquals(listOf("a", "b", "c"), list.items)
        assertTrue(list.hasMore)
    }

    @Test
    fun `duplicate-only page stops pagination`() = runTest {
        val list = paged(
            mapOf(1 to listOf("a", "b"), 2 to listOf("a", "b")),
            mapOf(1 to 100, 2 to 100),
        )
        list.refresh()
        list.loadMore()

        assertEquals(listOf("a", "b"), list.items)
        assertFalse(list.hasMore)
    }

    @Test
    fun `reaching total stops pagination`() = runTest {
        val list = paged(mapOf(1 to listOf("a", "b")), mapOf(1 to 2))
        list.refresh()
        assertFalse(list.hasMore)
    }

    @Test
    fun `error keeps existing items`() = runTest {
        val list = paged(mapOf(1 to listOf("a")), mapOf(1 to 10), failOn = 2)
        list.refresh()
        list.loadMore()

        assertEquals(listOf("a"), list.items)
        assertTrue(list.error != null)
        assertFalse(list.loading)
    }

    @Test
    fun `first page error reports and stays empty`() = runTest {
        val list = paged(emptyMap(), failOn = 1)
        list.refresh()

        assertTrue(list.items.isEmpty())
        assertTrue(list.error != null)
        assertFalse(list.loaded)
    }

    @Test
    fun `reset clears state`() = runTest {
        val list = paged(mapOf(1 to listOf("a")), mapOf(1 to 3))
        list.refresh()
        list.reset()

        assertTrue(list.items.isEmpty())
        assertEquals(0, list.total)
        assertTrue(list.hasMore)
        assertFalse(list.loaded)
    }

    @Test
    fun `refresh can interrupt while loading`() = runTest {
        // refresh 不检查 loading，第二次调用直接覆盖结果
        val list = paged(mapOf(1 to listOf("a")), mapOf(1 to 1))
        list.refresh()
        list.refresh()

        assertEquals(listOf("a"), list.items)
        assertFalse(list.loading)
    }

    @Test
    fun `late page 2 from loadMore cannot overwrite refresh or advance next page`() = runTest {
        val page2Gate = CompletableDeferred<PageResult<String>>()
        val requestedPages = mutableListOf<Int>()
        var round = 1
        val list = PagedList<String>(
            keyOf = { it },
            fetch = { page ->
                requestedPages += page
                when {
                    round == 1 && page == 1 -> PageResult(listOf("old-1"), total = 5)
                    round == 1 && page == 2 -> page2Gate.await()
                    round == 2 && page == 1 -> PageResult(listOf("new-1"), total = 5)
                    round == 2 && page == 2 -> PageResult(listOf("new-2"), total = 5)
                    else -> error("unexpected page $page in round $round")
                }
            },
        )

        assertTrue(list.refresh())
        val staleLoadMore = async(start = CoroutineStart.UNDISPATCHED) { list.loadMore() }
        assertTrue(list.loading)

        round = 2
        assertTrue(list.refresh())
        assertEquals(listOf("new-1"), list.items)
        assertFalse(list.loading)

        // 旧第 2 页迟到：不得写入 items、不得推进页码
        page2Gate.complete(PageResult(listOf("old-2"), total = 99))
        assertFalse(staleLoadMore.await())

        assertEquals(listOf("new-1"), list.items)
        assertEquals(5, list.total)
        assertNull(list.error)
        assertFalse(list.loading)

        // 下一次 loadMore 必须仍请求第 2 页，而不是第 3 页
        assertTrue(list.loadMore())
        assertEquals(listOf(1, 2, 1, 2), requestedPages)
        assertEquals(listOf("new-1", "new-2"), list.items)
    }

    @Test
    fun `late page 2 failure cannot overwrite fresh list or clear ongoing refresh loading`() = runTest {
        val page2Gate = CompletableDeferred<PageResult<String>>()
        val refreshGate = CompletableDeferred<PageResult<String>>()
        var round = 1
        val list = PagedList<String>(
            keyOf = { it },
            fetch = { page ->
                when {
                    round == 1 && page == 1 -> PageResult(listOf("old-1"), total = 4)
                    round == 1 && page == 2 -> page2Gate.await()
                    round == 2 && page == 1 -> refreshGate.await()
                    else -> PageResult(listOf("new-2"), total = 4)
                }
            },
        )

        assertTrue(list.refresh())
        val staleLoadMore = async(start = CoroutineStart.UNDISPATCHED) { list.loadMore() }

        round = 2
        val freshRefresh = async(start = CoroutineStart.UNDISPATCHED) { list.refresh() }
        assertTrue(list.loading)

        // 旧第 2 页在刷新结束前先失败：不得写入 error，也不得提前清除新刷新的 loading
        page2Gate.completeExceptionally(IllegalStateException("stale network boom"))
        assertFalse(staleLoadMore.await())
        assertTrue(list.loading)
        assertNull(list.error)

        refreshGate.complete(PageResult(listOf("new-1"), total = 4))
        assertTrue(freshRefresh.await())
        assertEquals(listOf("new-1"), list.items)
        assertNull(list.error)
        assertFalse(list.loading)

        assertTrue(list.loadMore())
        assertEquals(listOf("new-1", "new-2"), list.items)
    }

    @Test
    fun `older refresh finishing late cannot overwrite newer refresh`() = runTest {
        val firstGate = CompletableDeferred<PageResult<String>>()
        val secondGate = CompletableDeferred<PageResult<String>>()
        var call = 0
        val requestedPages = mutableListOf<Int>()
        val list = PagedList<String>(
            keyOf = { it },
            fetch = { page ->
                requestedPages += page
                if (page == 1) {
                    call += 1
                    if (call == 1) firstGate.await() else secondGate.await()
                } else {
                    PageResult(listOf("b-2"), total = 4)
                }
            },
        )

        val firstRefresh = async(start = CoroutineStart.UNDISPATCHED) { list.refresh() }
        val secondRefresh = async(start = CoroutineStart.UNDISPATCHED) { list.refresh() }
        assertTrue(list.loading)

        secondGate.complete(PageResult(listOf("b-1"), total = 4))
        assertTrue(secondRefresh.await())
        assertEquals(listOf("b-1"), list.items)
        assertFalse(list.loading)

        firstGate.complete(PageResult(listOf("a-1"), total = 10))
        assertFalse(firstRefresh.await())
        assertEquals(listOf("b-1"), list.items)
        assertEquals(4, list.total)
        assertFalse(list.loading)

        assertTrue(list.loadMore())
        assertEquals(listOf(1, 1, 2), requestedPages)
        assertEquals(listOf("b-1", "b-2"), list.items)
    }

    @Test
    fun `reset invalidates in-flight request`() = runTest {
        val gate = CompletableDeferred<PageResult<String>>()
        val list = PagedList<String>(
            keyOf = { it },
            fetch = { gate.await() },
        )

        val inFlight = async(start = CoroutineStart.UNDISPATCHED) { list.refresh() }
        assertTrue(list.loading)

        list.reset()
        assertFalse(list.loading)
        assertFalse(list.loaded)
        assertTrue(list.items.isEmpty())

        gate.complete(PageResult(listOf("stale"), total = 5))
        assertFalse(inFlight.await())
        assertTrue(list.items.isEmpty())
        assertFalse(list.loaded)
        assertFalse(list.loading)
    }

    @Test
    fun `stale request skips onCommit and onError when superseded by refresh or reset`() = runTest {
        val firstGate = CompletableDeferred<PageResult<String>>()
        val secondGate = CompletableDeferred<PageResult<String>>()
        val thirdGate = CompletableDeferred<PageResult<String>>()
        var call = 0
        val committed = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        val list = PagedList<String>(
            keyOf = { it },
            onError = { errors += it },
            fetch = {
                when (++call) {
                    1 -> firstGate.await()
                    2 -> secondGate.await()
                    else -> thirdGate.await()
                }
            },
        )

        val first = async(start = CoroutineStart.UNDISPATCHED) { list.refresh() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { list.refresh() }

        secondGate.complete(PageResult(listOf("new"), total = 1) { committed += "new" })
        assertTrue(second.await())
        assertEquals(listOf("new"), committed)

        // 旧请求晚到（先试成功回调，再试另一个被 reset 打断的失败回调）
        firstGate.complete(PageResult(listOf("old"), total = 1) { committed += "old" })
        assertFalse(first.await())
        assertEquals(listOf("new"), committed)

        val third = async(start = CoroutineStart.UNDISPATCHED) { list.refresh() }
        list.reset()
        thirdGate.completeExceptionally(IllegalStateException("stale failure"))
        assertFalse(third.await())
        assertTrue(errors.isEmpty())

        // 有效失败仍会触发 onError
        val validFail = PagedList<String>(
            keyOf = { it },
            onError = { errors += it },
            fetch = { throw IllegalStateException("valid failure") },
        )
        assertFalse(validFail.refresh())
        assertEquals(1, errors.size)
        assertEquals("valid failure", errors.single().message)
    }

    @Test
    fun `loadMore preserves duplicate keys within new page when absent from existing items`() = runTest {
        val list = paged(
            mapOf(
                1 to listOf("a", "b"),
                2 to listOf("x", "a", "x", "y", "b", "y"),
                3 to listOf("x", "y"),
            ),
            mapOf(1 to 10, 2 to 10, 3 to 10),
        )

        assertTrue(list.refresh())
        assertTrue(list.loadMore())
        assertEquals(listOf("a", "b", "x", "x", "y", "y"), list.items)
        assertEquals(10, list.total)
        assertTrue(list.hasMore)

        assertTrue(list.loadMore())
        assertEquals(listOf("a", "b", "x", "x", "y", "y"), list.items)
        assertFalse(list.hasMore)
    }

    @Test
    fun `loadMore skips keyOf when either existing or incoming page is empty`() = runTest {
        var keyCalls = 0
        val emptyFirst = PagedList<String>(
            keyOf = {
                keyCalls++
                it
            },
            fetch = { PageResult(listOf("x", "x", "y"), total = 5) },
        )
        assertTrue(emptyFirst.loadMore())
        assertEquals(listOf("x", "x", "y"), emptyFirst.items)
        assertEquals(0, keyCalls)

        val emptyNext = PagedList<String>(
            keyOf = {
                keyCalls++
                it
            },
            fetch = { page ->
                if (page == 1) PageResult(listOf("a", "b"), total = 5)
                else PageResult(emptyList(), total = 5)
            },
        )
        assertTrue(emptyNext.refresh())
        keyCalls = 0
        assertTrue(emptyNext.loadMore())
        assertEquals(listOf("a", "b"), emptyNext.items)
        assertFalse(emptyNext.hasMore)
        assertEquals(0, keyCalls)
    }

    @Test
    fun `loadMore evaluates keyOf linearly across existing and incoming items`() = runTest {
        var keyCalls = 0
        val existing = (0 until 200).map { "p1-$it" }
        val overlapping = (150 until 200).map { "p1-$it" }
        val freshWithDup = (0 until 48).map { "p2-$it" } + listOf("p2-dup", "p2-dup")
        val page2 = overlapping + freshWithDup
        val list = PagedList<String>(
            keyOf = {
                keyCalls++
                it
            },
            fetch = { page ->
                when (page) {
                    1 -> PageResult(existing, total = 500)
                    2 -> PageResult(page2, total = 500)
                    else -> PageResult(emptyList(), total = 500)
                }
            },
        )

        assertTrue(list.refresh())
        keyCalls = 0

        assertTrue(list.loadMore())
        assertEquals(existing + freshWithDup, list.items)
        assertEquals(existing.size + page2.size, keyCalls)
        assertEquals(500, list.total)
        assertTrue(list.hasMore)

        keyCalls = 0
        assertTrue(list.loadMore())
        assertEquals(0, keyCalls)
        assertFalse(list.hasMore)
    }

    @Test
    fun `loadMore preserves existing duplicates and server order when appending`() = runTest {
        val committed = mutableListOf<Int>()
        val list = PagedList<String>(
            keyOf = { it },
            fetch = { page ->
                when (page) {
                    1 -> PageResult(listOf("a", "a", "b"), total = 10) { committed += 1 }
                    2 -> PageResult(listOf("z", "a", "c", "b", "z", "d"), total = 10) { committed += 2 }
                    3 -> PageResult(listOf("c", "d"), total = 10) { committed += 3 }
                    else -> error("unexpected page $page")
                }
            },
        )

        assertTrue(list.refresh())
        assertTrue(list.loadMore())
        assertEquals(listOf("a", "a", "b", "z", "c", "z", "d"), list.items)
        assertTrue(list.hasMore)

        assertTrue(list.loadMore())
        assertEquals(listOf("a", "a", "b", "z", "c", "z", "d"), list.items)
        assertFalse(list.hasMore)
        assertEquals(listOf(1, 2, 3), committed)
    }
}
