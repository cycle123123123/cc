package com.jmreader.ui.search

import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.common.PageResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchPaginationTest {

    @Test
    fun `pager keeps submitted parameters for later pages`() = runTest {
        val state = AlbumQueryState().apply {
            query = "A"
            category = "cat-a"
            order = "mv"
        }
        val submitted = SearchParameters(query = state.query.trim(), category = state.category, order = state.order)
        val calls = mutableListOf<Pair<SearchParameters, Int>>()
        val pager = pagedListForSearch(
            parameters = submitted,
            keyOf = { it.id },
        ) { parameters, page ->
            calls += parameters to page
            PageResult(
                items = listOf(AlbumBrief(id = "${parameters.query}-$page")),
                total = 2,
            )
        }
        state.beginSearch(submitted, pager)

        pager.refresh()
        state.query = "B"
        state.category = "cat-b"
        state.order = "tf"
        pager.loadMore()
        state.query = ""

        assertEquals(submitted, state.submittedSearch?.parameters)
        assertEquals(SearchParameters(query = "A", category = "cat-b", order = "tf"), state.parametersForFilterChange())
        assertEquals(submitted, state.parametersForRetry())
        assertEquals(listOf(submitted to 1, submitted to 2), calls)
        assertEquals(listOf("A-1", "A-2"), pager.items.map { it.id })
    }

    @Test
    fun `late page from replaced search cannot publish into active pager`() = runTest {
        val state = AlbumQueryState()
        val first = SearchParameters(query = "A", category = "", order = "")
        val oldPage = CompletableDeferred<PageResult<AlbumBrief>>()
        val oldPager = pagedListForSearch(
            parameters = first,
            keyOf = { it.id },
        ) { _, page ->
            if (page == 1) {
                PageResult(listOf(AlbumBrief(id = "A-1")), total = 2)
            } else {
                oldPage.await()
            }
        }
        val oldSubmission = state.beginSearch(first, oldPager)
        oldPager.refresh()

        val oldLoad = async(start = CoroutineStart.UNDISPATCHED) { oldPager.loadMore() }

        val second = SearchParameters(query = "B", category = "cat-b", order = "tf")
        val newPager = pagedListForSearch(
            parameters = second,
            keyOf = { it.id },
        ) { _, _ -> PageResult(listOf(AlbumBrief(id = "B-1")), total = 1) }
        val newSubmission = state.beginSearch(second, newPager)
        newPager.refresh()

        oldPage.complete(PageResult(listOf(AlbumBrief(id = "A-2")), total = 2))
        oldLoad.await()

        assertFalse(state.isCurrentSearch(oldSubmission))
        assertTrue(state.isCurrentSearch(newSubmission))
        assertSame(newPager, state.paged)
        assertEquals(listOf("B-1"), state.paged?.items?.map { it.id })
    }
}
