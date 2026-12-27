package com.jmreader.ui.discover

import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.common.PageResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class RankingPeriodTest {
    @Test
    fun boardsKeepIndependentPagesAndUseAppSortCodes() = runBlocking {
        val state = RankingState()
        val requests = mutableListOf<String>()
        for (period in RankingPeriod.entries) {
            state.selected = period
            state.current.loadIfNeeded { params, page ->
                requests += "${params.categoryValue}/${params.order}/$page"
                PageResult(listOf(AlbumBrief(id = "${params.order}-$page")), 25)
            }
        }
        state.selected = RankingPeriod.MONTH
        state.current.paged!!.loadMore()
        assertEquals(listOf("single/mv/1", "single/mv_m/1", "single/mv_w/1", "single/mv_t/1", "single/mv_m/2"), requests)
        assertEquals(listOf("mv_m-1", "mv_m-2"), state.current.paged!!.items.map { it.id })
        state.selected = RankingPeriod.DAY
        assertEquals("mv_t-1", state.current.paged!!.items.single().id)
    }

    @Test
    fun firstOccurrenceDeterminesRank() {
        val items = listOf("7", "5", "7", "9").map { AlbumBrief(id = it) }
        assertEquals(mapOf("7" to 1, "5" to 2, "9" to 4), rankingPositions(items))
    }
}
