package com.jmreader.ui.detail

import com.jmreader.data.model.CommentItem
import com.jmreader.data.model.ForumPage
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommentPagerTest {
    @Test fun loadsPastTenAndStopsAtTotal() = runTest {
        val requested = mutableListOf<Int>()
        val pager = commentPager { page ->
            requested += page
            val ids = if (page == 1) 1..10 else 11..14
            ForumPage(ids.map { CommentItem(cid = it.toString()) }, total = 14)
        }

        assertTrue(pager.refresh())
        assertEquals(10, pager.items.size)
        assertTrue(pager.hasMore)
        assertTrue(pager.loadMore())
        assertEquals((1..14).map(Int::toString), pager.items.map(CommentItem::cid))
        assertFalse(pager.hasMore)
        assertEquals(listOf(1, 2), requested)
    }

    @Test fun failedNextPagePreservesCommentsAndRetriesSamePage() = runTest {
        var fail = true
        val requested = mutableListOf<Int>()
        val pager = commentPager { page ->
            requested += page
            if (page == 2 && fail) throw IOException("offline")
            val ids = if (page == 1) 1..10 else 10..13
            ForumPage(ids.map { CommentItem(cid = it.toString()) }, total = 13)
        }

        pager.refresh()
        assertFalse(pager.loadMore())
        assertEquals(10, pager.items.size)
        fail = false
        assertTrue(pager.loadMore())
        assertEquals(13, pager.items.size)
        assertEquals(listOf(1, 2, 2), requested)
        pager.refresh()
        assertEquals(10, pager.items.size)
        assertTrue(pager.hasMore)
    }
}
