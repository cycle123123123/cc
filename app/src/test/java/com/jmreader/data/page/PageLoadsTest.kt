package com.jmreader.data.page

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PageLoadsTest {
    @Test
    fun `canceling the prefetch waiter keeps the page load shared`() = runTest {
        val result = CompletableDeferred<String>()
        val cache = mutableMapOf<Int, String>()
        val loads = PageLoads(backgroundScope, cache::get) { page, image -> cache[page] = image }
        var fetchCount = 0
        suspend fun fetch(): String {
            fetchCount++
            return result.await()
        }

        val prefetch = async { loads.load(1, ::fetch) }
        runCurrent()
        val visible = async { loads.load(1, ::fetch) }
        runCurrent()

        prefetch.cancelAndJoin()
        val reopened = async { loads.load(1, ::fetch) }
        runCurrent()
        result.complete("decoded image")

        assertEquals("decoded image", visible.await())
        assertEquals("decoded image", reopened.await())
        assertEquals("decoded image", loads.load(1, ::fetch))
        assertEquals(1, fetchCount)
    }

    @Test
    fun `a failed load can be retried`() = runTest {
        val cache = mutableMapOf<Int, String>()
        val loads = PageLoads(backgroundScope, cache::get) { page, image -> cache[page] = image }
        assertNull(loads.load(1) { null })
        assertEquals("retry", loads.load(1) { "retry" })
        assertEquals("retry", cache[1])
    }

    @Test
    fun `closing a store prevents late results from repopulating its cache`() = runTest {
        val result = CompletableDeferred<String>()
        val cache = mutableMapOf<Int, String>()
        val loads = PageLoads(backgroundScope, cache::get) { page, image -> cache[page] = image }
        val visible = async { loads.load(1) { result.await() } }
        runCurrent()

        loads.close()
        result.complete("late image")
        visible.await()

        assertNull(cache[1])
        assertNull(loads.load(1) { error("closed store started a new load") })
    }
}
