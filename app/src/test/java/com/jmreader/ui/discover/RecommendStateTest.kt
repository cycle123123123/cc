package com.jmreader.ui.discover

import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.JmException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RecommendStateTest {
    @Test fun failedOrEmptyReplacementKeepsOldCardsAndRetryClearsError() = runTest {
        val state = RecommendState()
        val old = listOf(AlbumBrief("1"))
        state.albums.value = old
        state.loadedAt = 123L
        state.refreshBatch { throw JmException.Network("offline") }
        assertNotNull(state.error.value)
        assertFalse(state.loading.value)
        assertEquals(old, state.albums.value)
        state.refreshBatch { emptyList() }
        assertNotNull(state.error.value)
        assertEquals(old, state.albums.value)
        assertEquals(123L, state.loadedAt)
        val next = listOf(AlbumBrief("2"))
        state.refreshBatch { next }
        assertNull(state.error.value)
        assertEquals(next, state.albums.value)
    }
}
