package com.jmreader.ui.components

import com.jmreader.data.local.BlockRules
import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.common.PagedList

import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AlbumListDedupeTest {

    @Test
    fun `distinctAlbumsById preserves order and keeps first occurrence`() {
        val a1 = AlbumBrief(id = "1", name = "first-1")
        val b = AlbumBrief(id = "2", name = "b")
        val a2 = AlbumBrief(id = "1", name = "second-1")
        val c = AlbumBrief(id = "3", name = "c")
        val b2 = AlbumBrief(id = "2", name = "second-2")

        val result = distinctAlbumsById(listOf(a1, b, a2, c, b2))
        assertEquals(listOf("1", "2", "3"), result.map { it.id })
        assertEquals(listOf("first-1", "b", "c"), result.map { it.name })
    }

    @Test
    fun `distinctAlbumsById returns original list when no duplicates exist`() {
        val unique = listOf(
            AlbumBrief(id = "1", name = "a"),
            AlbumBrief(id = "2", name = "b"),
            AlbumBrief(id = "3", name = "c"),
        )
        assertSame(unique, distinctAlbumsById(unique))

        val single = listOf(AlbumBrief(id = "1", name = "a"))
        assertSame(single, distinctAlbumsById(single))

        val empty = emptyList<AlbumBrief>()
        assertSame(empty, distinctAlbumsById(empty))
    }

    @Test
    fun `visibleAlbums filters blocked entries before deduplicating by id`() {
        val blocked = AlbumBrief(id = "1", name = "blocked-title")
        val allowed = AlbumBrief(id = "1", name = "clean-title")
        val other1 = AlbumBrief(id = "2", name = "other-first")
        val other2 = AlbumBrief(id = "2", name = "other-second")
        val rules = BlockRules(keywords = listOf("blocked"))

        val filtered = visibleAlbums(listOf(blocked, allowed, other1, other2), rules, applyBlockFilter = true)
        assertEquals(listOf("1", "2"), filtered.map { it.id })
        assertEquals(listOf("clean-title", "other-first"), filtered.map { it.name })

        val unfiltered = visibleAlbums(listOf(blocked, allowed, other1, other2), rules, applyBlockFilter = false)
        assertEquals(listOf("1", "2"), unfiltered.map { it.id })
        assertEquals(listOf("blocked-title", "other-first"), unfiltered.map { it.name })
    }

    @Test
    fun `paged list keeps in-page duplicates while UI boundary deduplicates safely`() = runTest {
        val pager = PagedList<AlbumBrief>(
            keyOf = { it.id },
            fetch = { page ->
                when (page) {
                    1 -> PageResult(
                        listOf(
                            AlbumBrief(id = "1", name = "p1-a"),
                            AlbumBrief(id = "1", name = "p1-a-dup"),
                            AlbumBrief(id = "2", name = "p1-b"),
                        ),
                        total = 10,
                    )
                    2 -> PageResult(
                        listOf(
                            AlbumBrief(id = "3", name = "p2-c"),
                            AlbumBrief(id = "2", name = "p2-b-overlap"),
                            AlbumBrief(id = "3", name = "p2-c-dup"),
                        ),
                        total = 10,
                    )
                    else -> PageResult(
                        listOf(AlbumBrief(id = "3", name = "only-dup")),
                        total = 10,
                    )
                }
            },
        )

        assertTrue(pager.refresh())
        assertTrue(pager.loadMore())
        // PagedList 本身保留页内重复语义与 hasMore
        assertEquals(listOf("1", "1", "2", "3", "3"), pager.items.map { it.id })
        assertTrue(pager.hasMore)

        // UI 边界稳定保留首项且无重复 key
        val shown = visibleAlbums(pager.items, BlockRules(), applyBlockFilter = true)
        assertEquals(listOf("1", "2", "3"), shown.map { it.id })
        assertEquals(listOf("p1-a", "p1-b", "p2-c"), shown.map { it.name })

        // 仅包含已有 ID 的下一页仍正确终止分页
        assertTrue(pager.loadMore())
        assertFalse(pager.hasMore)
    }
}
