package com.jmreader.ui.detail

import com.jmreader.data.model.ComicRead
import com.jmreader.data.model.PageImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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

    @Test fun cancellationRetainsDecodedPagesAndResumesOnlyMissingOnes() = runTest {
        val state = DetailPreviewState<Int>(14)
        val secondPage = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<Unit>()
        var calls = 0
        val interrupted = launch {
            state.load({ comic }, { _, page ->
                if (++calls == 2) {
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
