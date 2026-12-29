package com.jmreader.data.net

import com.jmreader.core.TtlCache
import com.jmreader.data.local.HomeCache
import com.jmreader.data.model.AlbumDetail
import com.jmreader.data.model.ComicRead

import java.io.File

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogApiTest {
    @get:org.junit.Rule val folder = org.junit.rules.TemporaryFolder()

    private class FakeFetcher(
        private val onFetch: suspend (path: String, params: Map<String, String>) -> AlbumDetail,
    ) : ApiFetcher {
        var calls = 0

        @Suppress("UNCHECKED_CAST")
        override suspend fun <T> fetch(
            path: String,
            params: Map<String, String>,
            deserializer: DeserializationStrategy<T>,
        ): T {
            calls++
            return onFetch(path, params) as T
        }
    }

    private fun createApi(
        fetcher: ApiFetcher,
        currentAccount: () -> Any?,
    ): CatalogApi = CatalogApi(
        fetcher = fetcher,
        albumCache = TtlCache(maxSize = 16, ttlMs = 60_000L),
        readCache = TtlCache<Long, ComicRead>(maxSize = 8, ttlMs = 60_000L),
        homeCache = HomeCache(File(folder.root, "cache"), Json { ignoreUnknownKeys = true }),
        currentAccount = currentAccount,
    )

    private fun detail(id: Long, fav: Boolean, liked: Boolean, likes: Int = 10, views: String = "100") =
        AlbumDetail(id = id, name = "Work $id", isFavorite = fav, liked = liked, likes = likes, totalViews = views)

    @Test
    fun `album cache isolates guest account A B and same uid re-login`() = runTest {
        val sessionA1 = Any()
        val sessionA2 = Any()
        val sessionB = Any()
        var current: Any? = null

        val fetcher = FakeFetcher { _, params ->
            val id = params.getValue("id").toLong()
            when {
                current === null -> detail(id, fav = false, liked = false, likes = 1)
                current === sessionA1 -> detail(id, fav = true, liked = true, likes = 2)
                current === sessionB -> detail(id, fav = false, liked = true, likes = 3)
                current === sessionA2 -> detail(id, fav = true, liked = false, likes = 4)
                else -> error("unexpected session")
            }
        }
        val api = createApi(fetcher) { current }

        // 游客命中缓存
        val guest1 = api.album(42)
        val guest2 = api.album(42)
        assertFalse(guest1.isFavorite)
        assertFalse(guest1.liked)
        assertEquals(guest1, guest2)
        assertEquals(1, fetcher.calls)

        // 登录 A：不能命中游客缓存
        current = sessionA1
        val a1 = api.album(42)
        assertTrue(a1.isFavorite)
        assertTrue(a1.liked)
        assertEquals("100", a1.totalViews)
        assertEquals(2, fetcher.calls)

        // 切换 B：不能命中 A 的缓存
        current = sessionB
        val b = api.album(42)
        assertFalse(b.isFavorite)
        assertTrue(b.liked)
        assertEquals(3, fetcher.calls)

        // 同 UID 重登（新 AccountSession 实例）：不能命中旧会话 A1 的缓存
        current = sessionA2
        val a2 = api.album(42)
        assertTrue(a2.isFavorite)
        assertFalse(a2.liked)
        assertEquals(4, a2.likes)
        assertEquals(4, fetcher.calls)

        // 登出回游客：不能看到任何已登录账号的状态
        current = null
        val guestAgain = api.album(42)
        assertFalse(guestAgain.isFavorite)
        assertFalse(guestAgain.liked)
        assertEquals(4, fetcher.calls)
    }

    @Test
    fun `in-flight old read after mutation or account switch cannot restore stale detail`() = runTest {
        val sessionA = Any()
        val sessionB = Any()
        var current: Any? = sessionA
        val slowRead = CompletableDeferred<AlbumDetail>()
        var round = 0

        val fetcher = FakeFetcher { _, params ->
            round++
            val id = params.getValue("id").toLong()
            when (round) {
                1 -> slowRead.await()
                2 -> detail(id, fav = true, liked = true, likes = 11)
                3 -> detail(id, fav = false, liked = false, likes = 11)
                else -> error("unexpected round $round")
            }
        }
        val api = createApi(fetcher) { current }

        // A 发起详情读取（旧值 fav=false, liked=false），尚在途中
        val staleJob = async(start = CoroutineStart.UNDISPATCHED) { api.album(77) }

        // 途中收藏/点赞成功 -> 失效缓存并推进版本
        api.invalidateAlbum(77, sessionA)

        // 旧读取晚到完成，不能把旧值回填到缓存
        slowRead.complete(detail(77, fav = false, liked = false, likes = 10))
        assertFalse(staleJob.await().isFavorite)

        // 重新进入详情必须拉取新值（fav=true, liked=true）
        val fresh = api.album(77)
        assertTrue(fresh.isFavorite)
        assertTrue(fresh.liked)
        assertEquals(11, fresh.likes)
        assertEquals(2, round)

        // 旧账号 A 的失效回调在切到 B 后晚到，不能影响 B 的缓存
        current = sessionB
        val bCached = api.album(77)
        assertFalse(bCached.isFavorite)
        assertEquals(3, round)

        api.invalidateAlbum(77, sessionA)
        val bStillCached = api.album(77)
        assertFalse(bStillCached.isFavorite)
        assertEquals(3, round)
    }

    @Test
    fun `late response from previous account does not pollute new account cache`() = runTest {
        val sessionA = Any()
        val sessionB = Any()
        var current: Any? = sessionA
        val gateA = CompletableDeferred<AlbumDetail>()
        var round = 0

        val fetcher = FakeFetcher { _, params ->
            round++
            val id = params.getValue("id").toLong()
            if (round == 1) gateA.await()
            else detail(id, fav = false, liked = false, likes = 5)
        }
        val api = createApi(fetcher) { current }

        val jobA = async(start = CoroutineStart.UNDISPATCHED) { api.album(88) }
        current = sessionB
        gateA.complete(detail(88, fav = true, liked = true, likes = 99))
        jobA.await()

        val b = api.album(88)
        assertFalse(b.isFavorite)
        assertFalse(b.liked)
        assertEquals(5, b.likes)
        assertEquals(2, round)
    }
}