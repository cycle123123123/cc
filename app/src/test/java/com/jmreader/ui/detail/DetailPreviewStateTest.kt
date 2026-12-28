package com.jmreader.ui.detail

import com.jmreader.data.model.ComicRead
import com.jmreader.data.model.PageImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DetailPreviewStateTest {
    private val comic = ComicRead(images = (1..12).map { PageImage(page = it) })

    @Test fun returningToHeaderKeepsTheSameDecodedThumbnails() = runTest {
        val state = DetailPreviewState<Int>(14)
        var reads = 0
        val requests = mutableListOf<Int>()
        suspend fun load() {
            state.load({ reads++; comic }, { _, page -> requests += page.page; page.page })
        }
        load()
        val before = state.thumbs
        load()
        assertEquals(before, state.thumbs)
        assertEquals(1, reads)
        assertEquals(PREVIEW_COUNT, requests.size)
    }

    @Test fun partialFailureKeepsSuccessfulPagesAndRetriesOnlyTheMissingPage() = runTest {
        val state = DetailPreviewState<Int>(14)
        val calls = mutableListOf<Int>()
        state.load({ comic }, { _, page ->
            calls += page.page
            if (calls.size == 2) error("temporary failure")
            page.page
        })
        assertTrue(state.failed)
        assertEquals(PREVIEW_COUNT - 1, state.thumbs.size)
        val missing = calls[1]
        val retryCalls = mutableListOf<Int>()
        suspend fun retry(manual: Boolean) = state.load({ error("unexpected read") }, { _, page ->
            retryCalls += page.page
            page.page
        }, retry = manual)
        retry(false)
        assertTrue(retryCalls.isEmpty())
        retry(true)
        assertEquals(listOf(missing), retryCalls)
        assertTrue(state.completed)
        assertEquals(calls, state.thumbs.map { it.first.page })
    }

    @Test fun fastPreviewAppearsWithoutWaitingForSlowFirstPageAndConcurrencyStaysBounded() = runTest {
        val state = DetailPreviewState<Int>(14)
        var requests = 0
        var active = 0
        var peak = 0
        launch {
            state.load({ delay(300); comic }, { _, page ->
                val order = ++requests
                peak = maxOf(peak, ++active)
                try {
                    delay(if (order == 1) 700 else 200)
                    page.page
                } finally {
                    active--
                }
            })
        }
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, state.thumbs.size)
        val slots = state.selectedPages
        assertEquals(PREVIEW_COUNT, slots.size)
        assertEquals(slots[1], state.thumbs.single().first)
        assertEquals(2, peak)
        advanceUntilIdle()
        assertTrue(state.completed)
        assertEquals(slots, state.selectedPages)
        assertEquals(slots, state.thumbs.map { it.first })
        assertEquals(PREVIEW_COUNT, requests)
        assertEquals(1000L, testScheduler.currentTime)
    }

    @Test fun cancellationRetainsDecodedPagesAndResumesOnlyMissingOnes() = runTest {
        val state = DetailPreviewState<Int>(14)
        val secondPage = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<Unit>()
        var calls = 0
        val interrupted = launch {
            state.load({ comic }, { _, page ->
                if (++calls >= 2) {
                    secondPage.complete(Unit)
                    stop.await()
                }
                page.page
            })
        }
        secondPage.await()
        interrupted.cancelAndJoin()
        val first = state.thumbs.single().first.page
        val retried = mutableListOf<Int>()
        state.load({ error("reuse chapter metadata") }, { _, page -> retried += page.page; page.page })
        assertTrue(state.completed)
        assertEquals(PREVIEW_COUNT - 1, retried.size)
        assertTrue(first !in retried)
    }
}
