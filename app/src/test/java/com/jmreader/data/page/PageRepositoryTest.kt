package com.jmreader.data.page

import com.jmreader.data.model.ComicRead
import com.jmreader.data.model.PageImage

import java.io.IOException
import java.nio.file.Files
import java.util.Collections

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

import okhttp3.OkHttpClient

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PageRepositoryTest {

    private val root = Files.createTempDirectory("page-repo-test").toFile()
    private val cache = PageCache(root, maxBytes = 10_000L)
    private val http = OkHttpClient()

    @After
    fun tearDown() {
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        root.deleteRecursively()
    }

    private fun repo(
        fetchBytes: suspend (String) -> ByteArray,
        comicRead: suspend (Long) -> ComicRead,
    ): PageRepository = PageRepository(
        pageCache = cache,
        pageLoader = PageLoader(
            pageCache = cache,
            localPage = { _, _, _ -> null },
            fetchBytes = fetchBytes,
        ),
        http = http,
        fetchBytes = fetchBytes,
        comicRead = comicRead,
    )

    private fun comic(cid: Long, count: Int = 4): ComicRead = ComicRead(
        id = cid,
        totalPage = count,
        images = (1..count).map { PageImage(page = it, image = "https://example.com/$cid/$it.webp") },
    )

    @Test
    fun `prefetchChapter propagates cancellation from comicRead and does not fetch images`() = runBlocking {
        val fetched = Collections.synchronizedList(mutableListOf<String>())
        val target = repo(
            fetchBytes = { url ->
                fetched.add(url)
                byteArrayOf(1, 2, 3)
            },
            comicRead = { throw CancellationException("comic read cancelled") },
        )

        try {
            target.prefetchChapter(100L)
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertTrue(fetched.isEmpty())
        assertEquals(0L, cache.sizeBytes())
    }

    @Test
    fun `prefetchChapter cancels after comicRead completes before reading or fetching pages`() = runBlocking {
        val fetched = Collections.synchronizedList(mutableListOf<String>())
        val target = repo(
            fetchBytes = { url ->
                fetched.add(url)
                byteArrayOf(1, 2, 3)
            },
            comicRead = { cid ->
                currentCoroutineContext().cancel()
                comic(cid)
            },
        )

        try {
            target.prefetchChapter(101L)
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertTrue(fetched.isEmpty())
        assertEquals(0L, cache.sizeBytes())
    }

    @Test
    fun `prefetchChapter propagates cancellation from image fetch and stops subsequent pages`() = runBlocking {
        val fetched = Collections.synchronizedList(mutableListOf<String>())
        val target = repo(
            fetchBytes = { url ->
                fetched.add(url)
                throw CancellationException("image fetch cancelled")
            },
            comicRead = { cid -> comic(cid) },
        )

        try {
            target.prefetchChapter(102L)
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertEquals(listOf("https://example.com/102/1.webp"), fetched.toList())
        assertNull(cache.read(102L, 1))
        assertEquals(0L, cache.sizeBytes())
    }

    @Test
    fun `prefetchChapter cancelled right after download finishes skips disk write and remaining pages`() = runBlocking {
        val fetched = Collections.synchronizedList(mutableListOf<String>())
        val enteredFetch = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<ByteArray>()
        val target = repo(
            fetchBytes = { url ->
                fetched.add(url)
                enteredFetch.complete(Unit)
                withContext(NonCancellable) {
                    releaseFetch.await()
                }
            },
            comicRead = { cid -> comic(cid) },
        )

        val job = launch {
            target.prefetchChapter(103L)
        }
        enteredFetch.await()
        job.cancel()
        releaseFetch.complete(byteArrayOf(9, 8, 7))
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(listOf("https://example.com/103/1.webp"), fetched.toList())
        assertNull(cache.read(103L, 1))
        assertEquals(0L, cache.sizeBytes())
    }

    @Test
    fun `prefetchChapter skips non-cancellation fetch error and still caches remaining first three pages`() = runBlocking {
        val fetched = Collections.synchronizedList(mutableListOf<String>())
        val payload2 = byteArrayOf(2, 2, 2)
        val payload3 = byteArrayOf(3, 3, 3)
        val target = repo(
            fetchBytes = { url ->
                fetched.add(url)
                when {
                    url.endsWith("/1.webp") -> throw IOException("temporary failure")
                    url.endsWith("/2.webp") -> payload2
                    url.endsWith("/3.webp") -> payload3
                    else -> byteArrayOf(4, 4, 4)
                }
            },
            comicRead = { cid -> comic(cid, count = 4) },
        )

        assertTrue(!target.prefetchChapter(104L))

        assertEquals(
            listOf(
                "https://example.com/104/1.webp",
                "https://example.com/104/2.webp",
                "https://example.com/104/3.webp",
            ),
            fetched.toList(),
        )
        assertNull(cache.read(104L, 1))
        assertArrayEquals(payload2, cache.read(104L, 2))
        assertArrayEquals(payload3, cache.read(104L, 3))
        assertNull(cache.read(104L, 4))
    }

    @Test
    fun `prefetchChapter ignores non-cancellation comicRead error`() = runBlocking {
        val fetched = Collections.synchronizedList(mutableListOf<String>())
        val target = repo(
            fetchBytes = { url ->
                fetched.add(url)
                byteArrayOf(1)
            },
            comicRead = { throw IOException("network error") },
        )

        assertTrue(!target.prefetchChapter(105L))

        assertTrue(fetched.isEmpty())
        assertEquals(0L, cache.sizeBytes())
    }

    @Test
    fun `prefetchChapter skips pages already in cache`() = runBlocking {
        val cachedPage1 = byteArrayOf(1, 1)
        assertTrue(cache.write(106L, 1, cachedPage1))
        val fetched = Collections.synchronizedList(mutableListOf<String>())
        val target = repo(
            fetchBytes = { url ->
                fetched.add(url)
                byteArrayOf(7, 7)
            },
            comicRead = { cid -> comic(cid, count = 2) },
        )

        target.prefetchChapter(106L)

        assertEquals(listOf("https://example.com/106/2.webp"), fetched.toList())
        assertArrayEquals(cachedPage1, cache.read(106L, 1))
        assertNotNull(cache.read(106L, 2))
    }
}
