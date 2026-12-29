package com.jmreader.data

import com.jmreader.data.local.BackupManager
import com.jmreader.data.local.BlockRules
import com.jmreader.data.local.ContentFilter
import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.FavoritePage
import com.jmreader.data.model.JmException

import java.net.SocketTimeoutException

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentFilterTest {
    @Test fun listKeywordsOnlyUseSuppliedTextTags() {
        val json = kotlinx.serialization.json.Json
        val rules = BlockRules(keywords = listOf("TagName"))
        fun matches(raw: String) = ContentFilter.matches(json.decodeFromString(AlbumBrief.serializer(), raw), rules)
        assertTrue(matches("""{"tags":["other","tagname"]}"""))
        assertFalse(matches("""{}"""))
        assertFalse(matches("""{"tags":null}"""))
        assertFalse(matches("""{"tags":[{"name":"TagName"},0,null]}"""))
        assertTrue(matches("""{"name":"TagName","tags":false}"""))
    }


    private fun matcher(
        keywords: List<String> = emptyList(),
        authors: List<String> = emptyList(),
        albums: List<String> = emptyList(),
        hideAlbums: Boolean = true,
        hideAuthors: Boolean = false,
        favoritedAlbums: List<String> = emptyList(),
        favoritedAuthors: List<String> = emptyList(),
    ) = BlockRules(
        keywords = keywords,
        authors = authors,
        albums = albums,
        hideFavoritedAlbums = hideAlbums,
        hideFavoritedAuthors = hideAuthors,
        favoritedAlbums = favoritedAlbums,
        favoritedAuthors = favoritedAuthors,
    ).matcher

    @Test
    fun `empty rules match nothing`() {
        assertFalse(matcher().matches("1", "标题", "作者", null, emptyList()))
    }

    @Test
    fun `keyword matches title author category and tags`() {
        val m = matcher(keywords = listOf("ntr"))
        assertTrue(m.matches("1", "Some NTR Story", "a", null, emptyList()))
        assertTrue(m.matches("1", "标题", "NTR author", null, emptyList()))
        assertTrue(m.matches("1", "标题", "作者", "NTR", emptyList()))
        assertTrue(m.matches("1", "标题", "作者", null, listOf("NTR")))
        assertFalse(m.matches("1", "纯爱", "作者", "恋爱", emptyList()))
    }

    @Test
    fun `blocked author matches by substring`() {
        val m = matcher(authors = listOf("水龍敬"))
        assertTrue(m.matches("1", "标题", "水龍敬", null, emptyList()))
        assertFalse(m.matches("1", "标题", "别的作者", null, emptyList()))
    }

    @Test
    fun `blocked album id wins`() {
        assertTrue(matcher(albums = listOf("123")).matches("123", "标题", "", null, emptyList()))
        assertFalse(matcher(albums = listOf("123")).matches("124", "标题", "", null, emptyList()))
    }

    @Test
    fun `favorited album is hidden only when the toggle is on`() {
        assertTrue(
            matcher(favoritedAlbums = listOf("9")).matches("9", "标题", "", null, emptyList()),
        )
        assertFalse(
            matcher(hideAlbums = false, favoritedAlbums = listOf("9"))
                .matches("9", "标题", "", null, emptyList()),
        )
    }

    @Test
    fun `derived authors match complete tokens only`() {
        val on = matcher(hideAuthors = true, favoritedAuthors = listOf("J", "Alice Smith"))
        assertFalse(on.matches("1", "book", "James", null, emptyList()))
        assertFalse(on.matches("1", "book", "Alice", null, emptyList()))
        assertTrue(on.matches("1", "book", "Alice Smith、Bob", null, emptyList()))
    }

    @Test
    fun `favorited author matching respects the toggle`() {
        val on = matcher(hideAuthors = true, favoritedAuthors = listOf("作者A"))
        assertTrue(on.matches("1", "标题", "作者A", null, emptyList()))

        val off = matcher(hideAuthors = false, favoritedAuthors = listOf("作者A"))
        assertFalse(off.matches("1", "标题", "作者A", null, emptyList()))
    }

    @Test
    fun `matcher is cached per rules instance`() {
        val rules = BlockRules(keywords = listOf("x"))
        assertTrue(rules.matcher === rules.matcher)
    }

    private fun newFilter(
        initialRules: String? = null,
        favStore: MutableMap<String, String> = mutableMapOf(),
    ): Pair<ContentFilter, MutableMap<String, String>> {
        val ruleStore = mutableMapOf<String, String>()
        if (initialRules != null) ruleStore["rules"] = initialRules
        val filter = ContentFilter(
            readRules = { ruleStore["rules"] },
            writeRules = { ruleStore["rules"] = it },
            readFavoriteSnapshot = favStore::get,
            writeFavoriteSnapshot = { uid, value -> favStore[uid] = value },
        )
        return filter to ruleStore
    }

    private fun brief(id: String, author: String = "author-$id") = AlbumBrief(id = id, author = author)

    @Test
    fun `sync merges same account edits and removes authors only after their last work`() = runTest {
        val store = mutableMapOf<String, String>()
        val (filter, _) = newFilter(favStore = store)
        val session = Any()
        filter.setActiveUid("A")
        filter.recordFavorite("1", listOf("Alice Smith"), true, "A")
        filter.syncFromFavorites("A", session, { session }, {
            filter.recordFavorite("1", listOf("Alice Smith"), false, "A")
            filter.recordFavorite("3", listOf("Alice Smith", "Bob"), true, "A")
            FavoritePage(listOf(brief("1", "Alice Smith"), brief("2", "Bob")), total = "2")
        })
        assertEquals(setOf("2", "3"), filter.rules.value.favoritedAlbums.toSet())
        val (reloaded, _) = newFilter(favStore = store)
        reloaded.setActiveUid("A")
        reloaded.recordFavorite("3", emptyList(), false, "A")
        assertEquals(listOf("Bob"), reloaded.rules.value.favoritedAuthors)
        reloaded.recordFavorite("2", emptyList(), false, "A")
        assertTrue(reloaded.rules.value.favoritedAuthors.isEmpty())
    }

    @Test
    fun `duplicate rules are normalized on load and restore`() {
        val (filter, _) = newFilter("""{"keywords":["one","one"]}""")
        assertEquals(listOf("one"), filter.rules.value.keywords)
        filter.restore(BlockRules(authors = listOf("A", "A"), albums = listOf("1", "1")))
        assertEquals(listOf("A"), filter.rules.value.authors)
        assertEquals(listOf("1"), filter.rules.value.albums)
    }

    @Test
    fun `page 2 failure preserves previous complete snapshot and syncedAt then retry succeeds`() = runTest {
        val favStore = mutableMapOf<String, String>()
        val (filter, _) = newFilter(favStore = favStore)
        val session = Any()
        filter.setActiveUid("A")

        // 首次完整同步：2 页共 4 部，syncedAt = 1000
        val initial = filter.syncFromFavorites(
            uid = "A",
            session = session,
            currentAccount = { session },
            fetchPage = { page ->
                when (page) {
                    1 -> FavoritePage(list = listOf(brief("1"), brief("2")), total = "4", count = 2)
                    2 -> FavoritePage(list = listOf(brief("3"), brief("4")), total = "4", count = 2)
                    else -> FavoritePage(list = emptyList(), total = "4", count = 2)
                }
            },
            now = { 1_000L },
        )
        assertFalse(initial.truncated)
        assertEquals(4, initial.count)
        assertEquals(listOf("1", "2", "3", "4"), filter.rules.value.favoritedAlbums)
        assertEquals(1_000L, filter.rules.value.syncedAt)

        // 第二次同步：第 2 页超时 -> 抛错，保留上一次完整快照与 syncedAt = 1000
        var thrown: Throwable? = null
        try {
            filter.syncFromFavorites(
                uid = "A",
                session = session,
                currentAccount = { session },
                fetchPage = { page ->
                    when (page) {
                        1 -> FavoritePage(list = listOf(brief("10"), brief("11")), total = "4", count = 2)
                        2 -> throw SocketTimeoutException("page 2 timeout")
                        else -> error("unexpected page $page")
                    }
                },
                now = { 2_000L },
            )
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue(thrown is SocketTimeoutException)
        assertEquals(listOf("1", "2", "3", "4"), filter.rules.value.favoritedAlbums)
        assertEquals(1_000L, filter.rules.value.syncedAt)

        // 重试成功 -> 覆盖为新完整快照并更新 syncedAt = 3000
        val retried = filter.syncFromFavorites(
            uid = "A",
            session = session,
            currentAccount = { session },
            fetchPage = { page ->
                when (page) {
                    1 -> FavoritePage(list = listOf(brief("10"), brief("11")), total = "4", count = 2)
                    2 -> FavoritePage(list = listOf(brief("12"), brief("13")), total = "4", count = 2)
                    else -> FavoritePage(list = emptyList(), total = "4", count = 2)
                }
            },
            now = { 3_000L },
        )
        assertFalse(retried.truncated)
        assertEquals(listOf("10", "11", "12", "13"), filter.rules.value.favoritedAlbums)
        assertEquals(3_000L, filter.rules.value.syncedAt)
    }

    @Test
    fun `unexpected empty or repeated page cannot replace a complete favorite snapshot`() = runTest {
        val filter = newFilter().first
        val session = Any()
        filter.setActiveUid("A")
        filter.syncFromFavorites("A", session, { session }, { FavoritePage(listOf(brief("old")), total = "1") })
        val before = filter.rules.value
        for (next in listOf(emptyList(), listOf(brief("new")))) {
            val failure = runCatching {
                filter.syncFromFavorites("A", session, { session }, { page ->
                    FavoritePage(if (page == 1) listOf(brief("new")) else next, total = "2")
                })
            }.exceptionOrNull()
            assertTrue(failure is JmException.Parse)
            assertEquals(before, filter.rules.value)
        }
    }

    @Test
    fun `pagination respects exact 60 page boundary and marks overflow as truncated`() = runTest {
        val (filter, _) = newFilter()
        val session = Any()
        filter.setActiveUid("A")

        // 恰好 60 页（每页 2 部，总计 120 部）-> truncated = false
        val exact = filter.syncFromFavorites(
            uid = "A",
            session = session,
            currentAccount = { session },
            fetchPage = { page ->
                FavoritePage(
                    list = listOf(brief("${page}_a"), brief("${page}_b")),
                    total = "120",
                    count = 2,
                )
            },
            now = { 10L },
        )
        assertEquals(60, exact.pagesLoaded)
        assertEquals(120, exact.count)
        assertFalse(exact.truncated)

        // 超过 60 页（总计 122 部）-> 最多拉 60 页，truncated = true
        val overflow = filter.syncFromFavorites(
            uid = "A",
            session = session,
            currentAccount = { session },
            fetchPage = { page ->
                FavoritePage(
                    list = listOf(brief("o_${page}_a"), brief("o_${page}_b")),
                    total = "122",
                    count = 2,
                )
            },
            now = { 20L },
        )
        assertEquals(60, overflow.pagesLoaded)
        assertEquals(120, overflow.count)
        assertEquals(122, overflow.total)
        assertTrue(overflow.truncated)

        // 服务端声明 total > 0 但第 1 页为空 -> 视为异常，不覆盖快照
        assertThrows(JmException.Parse::class.java) {
            kotlinx.coroutines.runBlocking {
                filter.syncFromFavorites(
                    uid = "A",
                    session = session,
                    currentAccount = { session },
                    fetchPage = { FavoritePage(list = emptyList(), total = "10", count = 20) },
                    now = { 30L },
                )
            }
        }
        assertEquals(20L, filter.rules.value.syncedAt)
        assertEquals(120, filter.rules.value.favoritedAlbums.size)
    }

    @Test
    fun `late sync after account switch cancels without overwriting either account`() = runTest {
        val favStore = mutableMapOf<String, String>()
        val (filter, _) = newFilter(favStore = favStore)
        val sessionA = Any()
        val sessionB = Any()
        var current: Any? = sessionA
        filter.setActiveUid("A")

        val page2Gate = CompletableDeferred<FavoritePage>()
        val jobA = async(start = CoroutineStart.UNDISPATCHED) {
            filter.syncFromFavorites(
                uid = "A",
                session = sessionA,
                currentAccount = { current },
                fetchPage = { page ->
                    if (page == 1) FavoritePage(list = listOf(brief("a1")), total = "2", count = 1)
                    else page2Gate.await()
                },
                now = { 5_000L },
            )
        }

        // 切换账号到 B
        current = sessionB
        filter.setActiveUid("B")
        page2Gate.complete(FavoritePage(list = listOf(brief("a2")), total = "2", count = 1))

        var canceled = false
        try {
            jobA.await()
        } catch (_: CancellationException) {
            canceled = true
        }
        assertTrue(canceled)
        assertTrue(favStore.isEmpty())
        assertTrue(filter.rules.value.favoritedAlbums.isEmpty())
        assertEquals(0L, filter.rules.value.syncedAt)
    }

    @Test
    fun `manual rules are shared while derived favorites are isolated per account and ignore legacy unowned data`() = runTest {
        // 旧版本单槽位 JSON 含未标记归属的派生收藏
        val legacyJson = BackupManager.json.encodeToString(
            BlockRules.serializer(),
            BlockRules(
                keywords = listOf("NTR"),
                authors = listOf("bad"),
                albums = listOf("999"),
                favoritedAlbums = listOf("legacy-1"),
                favoritedAuthors = listOf("legacy-author"),
                syncedAt = 12345L,
            ),
        )
        val favStore = mutableMapOf<String, String>()
        val (filter, ruleStore) = newFilter(initialRules = legacyJson, favStore = favStore)

        // 游客：保留手动规则，不暴露旧版无归属派生收藏
        assertEquals(listOf("NTR"), filter.rules.value.keywords)
        assertTrue(filter.rules.value.favoritedAlbums.isEmpty())
        assertEquals(0L, filter.rules.value.syncedAt)

        // 游客调用 recordFavorite 被忽略
        filter.recordFavorite("guest-1", "g-author", add = true)
        assertTrue(favStore.isEmpty())

        // 账号 A 同步并增量收藏
        filter.setActiveUid("A")
        filter.recordFavorite("a-1", "author-a", add = true, expectedUid = "A")
        // 传入过期 expectedUid 不应写入当前账号 A
        filter.recordFavorite("stale-b", "author-b", add = true, expectedUid = "B")
        assertEquals(listOf("a-1"), filter.rules.value.favoritedAlbums)
        assertEquals(listOf("NTR"), filter.rules.value.keywords)

        // 切到 B：看不到 A 的派生收藏，但保留本地手动规则
        filter.setActiveUid("B")
        assertTrue(filter.rules.value.favoritedAlbums.isEmpty())
        assertEquals(listOf("NTR"), filter.rules.value.keywords)

        // 从 v1 备份恢复（带旧版派生字段）：恢复手动规则，不污染 B，也不擦除 A
        filter.restore(
            BlockRules(
                keywords = listOf("K2"),
                favoritedAlbums = listOf("backup-unowned"),
                syncedAt = 999L,
            ),
        )
        assertEquals(listOf("K2"), filter.rules.value.keywords)
        assertTrue(filter.rules.value.favoritedAlbums.isEmpty())
        assertFalse(ruleStore.getValue("rules").contains("backup-unowned"))

        // 切回 A：A 的派生收藏仍在，且手动规则已更新为 K2
        filter.setActiveUid("A")
        assertEquals(listOf("a-1"), filter.rules.value.favoritedAlbums)
        assertEquals(listOf("K2"), filter.rules.value.keywords)
    }
}
