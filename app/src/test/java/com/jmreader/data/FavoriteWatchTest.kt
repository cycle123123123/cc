package com.jmreader.data

import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.Named

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoriteWatchTest {

    @Test
    fun `tagged serial is watched`() {
        assertTrue(FavoriteWatch.isSerial(listOf("韓漫", "連載"), chapterCount = 1))
    }

    @Test
    fun `multi chapter counts as serial even without tag`() {
        assertTrue(FavoriteWatch.isSerial(emptyList(), chapterCount = 2))
    }

    @Test
    fun `single chapter without tag is ignored`() {
        assertFalse(FavoriteWatch.isSerial(listOf("韓漫", "單篇"), chapterCount = 1))
        assertFalse(FavoriteWatch.isSerial(emptyList(), chapterCount = 0))
    }

    @Test
    fun `failed detail leaves baseline pending until the same update succeeds`() = runTest {
        val stored = mutableMapOf<String, String>()
        val watch = FavoriteWatch(stored::get) { uid, value -> stored[uid] = value }
        val owner = Any()
        val first = AlbumBrief(id = "1", updateAt = 10, category = Named(title = FavoriteWatch.HANMAN))
        suspend fun check(brief: AlbumBrief, resolve: suspend (AlbumBrief) -> WatchItem) =
            watch.checkAccount("A", owner, { true }, true, 1, { listOf(brief) }, resolve)
        fun resolved(brief: AlbumBrief) = WatchItem(
            id = brief.id, name = brief.name, updateAt = brief.updateAt,
            serial = true, chapterCount = (brief.updateAt / 10).toInt(),
            latestCid = brief.updateAt, resolved = true,
        )

        check(first, ::resolved)
        val changed = first.copy(updateAt = 20)
        val failed = check(changed) { error("temporary failure") }
        assertEquals(10L, failed.items.single().updateAt)
        val recovered = check(changed, ::resolved)
        assertEquals(1, recovered.updates.single().newChapters)
        assertEquals(recovered.updates, FavoriteWatch(stored::get) { _, _ -> }.snapshot("A").value.updates)
        assertTrue(watch.snapshot("B").value.updates.isEmpty())
    }

    @Test
    fun `late scan after account switch cannot publish or persist`() = runTest {
        val stored = mutableMapOf<String, String>()
        val watch = FavoriteWatch(stored::get) { uid, value -> stored[uid] = value }
        var active = true
        try {
            watch.checkAccount("A", Any(), { active }, true, 1, {
                active = false
                emptyList()
            }) { error("no items") }
            throw AssertionError("old scan should be canceled")
        } catch (_: CancellationException) {
            assertFalse(watch.snapshot("A").value.checking)
            assertTrue(stored.isEmpty())
            assertTrue(watch.snapshot("B").value.items.isEmpty())
        }
    }
}
