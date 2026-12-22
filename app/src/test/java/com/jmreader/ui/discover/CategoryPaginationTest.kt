package com.jmreader.ui.discover

import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.common.RefreshPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryPaginationTest {

    @Test
    fun `late response from old filter cannot overwrite active filter or loadedAt`() = runTest {
        val state = CategoryState().apply {
            slug.value = "A"
            order.value = ""
        }
        val oldFilterGate = CompletableDeferred<PageResult<AlbumBrief>>()
        val calls = mutableListOf<Pair<CategoryParameters, Int>>()
        var clock = 1_000L

        suspend fun fetch(params: CategoryParameters, page: Int): PageResult<AlbumBrief> {
            calls += params to page
            return when {
                params.slug == "A" && page == 1 -> oldFilterGate.await()
                params.slug == "B" && page == 1 -> PageResult(listOf(AlbumBrief(id = "B-1")), total = 3)
                params.slug == "B" && page == 2 -> PageResult(listOf(AlbumBrief(id = "B-2")), total = 3)
                else -> error("unexpected $params page=$page")
            }
        }

        val oldJob = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadIfNeeded(now = { clock }, fetch = ::fetch)
        }
        assertTrue(state.paged?.loading == true)

        state.slug.value = "B"
        state.subSlug.value = "sub"
        state.order.value = "mv"
        clock = 2_000L
        state.loadIfNeeded(now = { clock }, fetch = ::fetch)

        val activePager = state.paged
        assertNotNull(activePager)
        assertEquals(listOf("B-1"), activePager?.items?.map { it.id })
        assertFalse(activePager!!.loading)
        assertEquals(2_000L, state.loadedAt)

        // 旧分类延迟返回（带不同数据和错误时钟）
        clock = 9_999L
        oldFilterGate.complete(PageResult(listOf(AlbumBrief(id = "A-1")), total = 99))
        oldJob.await()

        assertSame(activePager, state.paged)
        assertEquals(listOf("B-1"), state.paged?.items?.map { it.id })
        assertEquals(2_000L, state.loadedAt)
        assertEquals(CategoryParameters("B", "sub", "mv"), state.submitted?.parameters)

        // loadMore 沿用新分类参数，且页码从 2 开始
        assertTrue(state.paged!!.loadMore())
        assertEquals(listOf("B-1", "B-2"), state.paged?.items?.map { it.id })
        assertEquals(
            listOf(
                CategoryParameters("A", "", "") to 1,
                CategoryParameters("B", "sub", "mv") to 1,
                CategoryParameters("B", "sub", "mv") to 2,
            ),
            calls,
        )
    }

    @Test
    fun `late error from old filter or manual refresh does not affect new filter`() = runTest {
        val state = CategoryState().apply {
            slug.value = "A"
        }
        val oldRefreshGate = CompletableDeferred<PageResult<AlbumBrief>>()
        val newFilterGate = CompletableDeferred<PageResult<AlbumBrief>>()
        var round = 0

        suspend fun fetch(params: CategoryParameters, page: Int): PageResult<AlbumBrief> {
            return when {
                params.slug == "A" && round == 0 -> PageResult(listOf(AlbumBrief(id = "A-1")), total = 2)
                params.slug == "A" -> oldRefreshGate.await()
                params.slug == "B" -> newFilterGate.await()
                else -> error("unexpected $params")
            }
        }

        state.loadIfNeeded(now = { 1_000L }, fetch = ::fetch)
        assertEquals(1_000L, state.loadedAt)

        round = 1
        val oldManualRefresh = async(start = CoroutineStart.UNDISPATCHED) {
            state.refreshNow(now = { 1_500L }, fetch = ::fetch)
        }

        state.slug.value = "B"
        val newFilterLoad = async(start = CoroutineStart.UNDISPATCHED) {
            state.loadIfNeeded(now = { 2_000L }, fetch = ::fetch)
        }
        assertTrue(state.paged?.loading == true)

        // 旧筛选的手动刷新失败晚到：不得清掉新筛选的 loading，也不得写入 error
        oldRefreshGate.completeExceptionally(IllegalStateException("old filter failed"))
        oldManualRefresh.await()

        assertTrue(state.paged?.loading == true)
        assertNull(state.paged?.error)
        assertEquals(0L, state.loadedAt)

        newFilterGate.complete(PageResult(listOf(AlbumBrief(id = "B-1")), total = 1))
        newFilterLoad.await()

        assertFalse(state.paged?.loading == true)
        assertNull(state.paged?.error)
        assertEquals(listOf("B-1"), state.paged?.items?.map { it.id })
        assertEquals(2_000L, state.loadedAt)
    }

    @Test
    fun `loadMore keeps parameters captured at request initiation time`() = runTest {
        val state = CategoryState().apply {
            slug.value = "A"
            subSlug.value = "s1"
            order.value = "mv"
        }
        val calls = mutableListOf<Pair<CategoryParameters, Int>>()

        state.loadIfNeeded(now = { 1_000L }) { params, page ->
            calls += params to page
            PageResult(listOf(AlbumBrief(id = "${params.categoryValue}-$page")), total = 5)
        }

        val capturedPager = state.paged!!
        // 用户刚改了筛选字段但尚未触发新分页对象创建时，旧列表的 loadMore 仍使用发起时固定的参数
        state.slug.value = "B"
        state.subSlug.value = ""
        state.order.value = "tf"

        assertTrue(capturedPager.loadMore())
        assertEquals(
            listOf(
                CategoryParameters("A", "s1", "mv") to 1,
                CategoryParameters("A", "s1", "mv") to 2,
            ),
            calls,
        )
    }

    @Test
    fun `returning to category tab skips fetch when fresh and refreshes in place when stale`() = runTest {
        val state = CategoryState().apply {
            slug.value = "A"
        }
        val calls = mutableListOf<Int>()
        var version = 1

        suspend fun fetch(params: CategoryParameters, page: Int): PageResult<AlbumBrief> {
            calls += page
            return PageResult(listOf(AlbumBrief(id = "${params.slug}-v$version-p$page")), total = 4)
        }

        state.loadIfNeeded(now = { 10_000L }, fetch = ::fetch)
        val firstPager = state.paged!!
        assertTrue(firstPager.loadMore())
        assertEquals(listOf(1, 2), calls)
        assertEquals(listOf("A-v1-p1", "A-v1-p2"), firstPager.items.map { it.id })

        // 保鲜期内切回分类 tab：不发请求，保留已有列表与页码
        state.loadIfNeeded(now = { 10_000L + RefreshPolicy.ListTtlMs - 1 }, fetch = ::fetch)
        assertSame(firstPager, state.paged)
        assertEquals(listOf(1, 2), calls)

        // 过期后切回：原地刷新同一分页对象并重置下一次页码为 2
        version = 2
        state.loadIfNeeded(now = { 10_000L + RefreshPolicy.ListTtlMs }, fetch = ::fetch)
        assertSame(firstPager, state.paged)
        assertEquals(listOf("A-v2-p1"), firstPager.items.map { it.id })
        assertEquals(10_000L + RefreshPolicy.ListTtlMs, state.loadedAt)

        assertTrue(firstPager.loadMore())
        assertEquals(listOf(1, 2, 1, 2), calls)
        assertEquals(listOf("A-v2-p1", "A-v2-p2"), firstPager.items.map { it.id })
    }
}
