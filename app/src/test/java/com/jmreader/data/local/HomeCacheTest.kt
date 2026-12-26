package com.jmreader.data.local

import com.jmreader.core.TtlCache
import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.AlbumDetail
import com.jmreader.data.model.ComicRead
import com.jmreader.data.net.AlbumCacheKey
import com.jmreader.data.net.ApiFetcher
import com.jmreader.data.net.CatalogApi
import com.jmreader.ui.home.HomeCacheGuard

import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HomeCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private fun album(id: String, name: String = "Work $id") = AlbumBrief(id = id, name = name, author = "author-$id")

    @Test
    fun `load and save run on injected io dispatcher off caller thread`() = runTest {
        val callerThread = Thread.currentThread().name
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "home-cache-io-test") }
        val writeThread = AtomicReference<String>()
        try {
            val dispatcher = executor.asCoroutineDispatcher()
            val cache = HomeCache(
                dir = tmp.root,
                json = json,
                ioDispatcher = dispatcher,
                writeFile = { file, bytes ->
                    writeThread.set(Thread.currentThread().name)
                    com.jmreader.core.AtomicFile.writeBytes(file, bytes)
                },
            )
            assertTrue(cache.save(listOf(album("1"))))
            assertNotNull(writeThread.get())
            assertNotEquals(callerThread, writeThread.get())
            assertEquals("home-cache-io-test", writeThread.get())

            val loaded = cache.load()
            assertEquals(listOf(album("1")), loaded)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `atomic write failure preserves previous snapshot and leaves no temp file`() = runTest {
        var shouldFail = false
        val cache = HomeCache(
            dir = tmp.root,
            json = json,
            writeFile = { file, bytes ->
                if (shouldFail) throw IOException("disk full")
                com.jmreader.core.AtomicFile.writeBytes(file, bytes)
            },
        )
        assertTrue(cache.save(listOf(album("1", "good")), version = 1L))
        shouldFail = true
        assertFalse(cache.save(listOf(album("2", "bad")), version = 2L))

        assertEquals(listOf(album("1", "good")), cache.load())
        assertFalse(File(tmp.root, "${HomeCache.FILE_NAME}.tmp").exists())
    }

    @Test
    fun `older save version never overwrites newer snapshot even if newer write failed`() = runTest {
        var failVersion = false
        val cache = HomeCache(
            dir = tmp.root,
            json = json,
            writeFile = { file, bytes ->
                if (failVersion) throw IOException("transient failure")
                com.jmreader.core.AtomicFile.writeBytes(file, bytes)
            },
        )
        assertTrue(cache.save(listOf(album("1", "v1")), version = 1L))
        assertTrue(cache.save(listOf(album("3", "v3")), version = 3L))
        // Stale v2 arrives after v3
        assertFalse(cache.save(listOf(album("2", "v2")), version = 2L))
        assertEquals(listOf(album("3", "v3")), cache.load())

        // Newer v5 fails transiently -> stale v4 must still not regress snapshot
        failVersion = true
        assertFalse(cache.save(listOf(album("5", "v5")), version = 5L))
        failVersion = false
        assertFalse(cache.save(listOf(album("4", "v4")), version = 4L))
        assertEquals(listOf(album("3", "v3")), cache.load())

        // Newer v6 succeeds
        assertTrue(cache.save(listOf(album("6", "v6")), version = 6L))
        assertEquals(listOf(album("6", "v6")), cache.load())
    }

    @Test
    fun `corrupt json returns null safely`() = runTest {
        File(tmp.root, HomeCache.FILE_NAME).writeText("{not valid json", Charsets.UTF_8)
        val cache = HomeCache(dir = tmp.root, json = json)
        assertNull(cache.load())
    }

    @Test
    fun `stale catalog latest response cannot overwrite newer disk snapshot`() = runTest {
        val gate1 = CompletableDeferred<List<AlbumBrief>>()
        val gate2 = CompletableDeferred<List<AlbumBrief>>()
        var call = 0
        val fetcher = object : ApiFetcher {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <T> fetch(
                path: String,
                params: Map<String, String>,
                deserializer: DeserializationStrategy<T>,
            ): T {
                call++
                return when (call) {
                    1 -> gate1.await()
                    2 -> gate2.await()
                    else -> listOf(album("99"))
                } as T
            }
        }
        val cache = HomeCache(dir = tmp.root, json = json)
        val api = CatalogApi(
            fetcher = fetcher,
            albumCache = TtlCache<AlbumCacheKey, AlbumDetail>(4, 60_000L),
            readCache = TtlCache<Long, ComicRead>(4, 60_000L),
            homeCache = cache,
        )

        val req1 = async(start = CoroutineStart.UNDISPATCHED) { api.latest(1) }
        val req2 = async(start = CoroutineStart.UNDISPATCHED) { api.latest(1) }

        gate2.complete(listOf(album("2", "newer")))
        assertEquals(listOf(album("2", "newer")), req2.await())

        gate1.complete(listOf(album("1", "older")))
        assertEquals(listOf(album("1", "older")), req1.await())

        assertEquals(listOf(album("2", "newer")), api.cachedLatest())
    }

    @Test
    fun `cache write failure does not fail successful network latest call`() = runTest {
        val fetcher = object : ApiFetcher {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <T> fetch(
                path: String,
                params: Map<String, String>,
                deserializer: DeserializationStrategy<T>,
            ): T = listOf(album("7", "fresh")) as T
        }
        val failingCache = HomeCache(
            dir = tmp.root,
            json = json,
            writeFile = { _, _ -> throw IOException("no space left") },
        )
        val api = CatalogApi(
            fetcher = fetcher,
            albumCache = TtlCache<AlbumCacheKey, AlbumDetail>(4, 60_000L),
            readCache = TtlCache<Long, ComicRead>(4, 60_000L),
            homeCache = failingCache,
        )
        assertEquals(listOf(album("7", "fresh")), api.latest(1))
    }

    @Test
    fun `page greater than one does not overwrite home snapshot`() = runTest {
        val fetcher = object : ApiFetcher {
            @Suppress("UNCHECKED_CAST")
            override suspend fun <T> fetch(
                path: String,
                params: Map<String, String>,
                deserializer: DeserializationStrategy<T>,
            ): T {
                val page = params["page"]
                return if (page == "1") listOf(album("1")) as T else listOf(album("2")) as T
            }
        }
        val cache = HomeCache(dir = tmp.root, json = json)
        val api = CatalogApi(
            fetcher = fetcher,
            albumCache = TtlCache<AlbumCacheKey, AlbumDetail>(4, 60_000L),
            readCache = TtlCache<Long, ComicRead>(4, 60_000L),
            homeCache = cache,
        )
        api.latest(1)
        api.latest(2)
        assertEquals(listOf(album("1")), api.cachedLatest())
    }

    @Test
    fun `home cache guard blocks late cache read after network commit including empty list`() {
        val guard = HomeCacheGuard()
        val token = guard.beginCacheRead()

        assertTrue(guard.canApplyCache(token, pagerLoaded = false, pagerItemsEmpty = true))

        // Network commits an empty list: late cache read must NOT resurrect stale items
        guard.onNetworkCommitted()
        assertFalse(guard.canApplyCache(token, pagerLoaded = true, pagerItemsEmpty = true))
        assertFalse(guard.canApplyCache(token, pagerLoaded = false, pagerItemsEmpty = true))

        // New refresh invalidates prior in-flight cache token
        val freshGuard = HomeCacheGuard()
        val t1 = freshGuard.beginCacheRead()
        freshGuard.onRefreshStarted()
        assertFalse(freshGuard.canApplyCache(t1, pagerLoaded = false, pagerItemsEmpty = true))
    }
}
