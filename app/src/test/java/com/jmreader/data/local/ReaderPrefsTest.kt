package com.jmreader.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderPrefsTest {

    @Test
    fun `legacy bookmark export value is the last valid page`() {
        assertEquals(12, resolveBookmark(explicitPresent = false, explicitValue = -1, legacy = "3, 8, nope, 12"))
    }

    @Test
    fun `explicit bookmark takes precedence over legacy values`() {
        assertEquals(4, resolveBookmark(explicitPresent = true, explicitValue = 4, legacy = "2, 9"))
    }

    @Test
    fun `invalid explicit bookmark suppresses legacy fallback`() {
        assertEquals(null, resolveBookmark(explicitPresent = true, explicitValue = -1, legacy = "2, 9"))
    }
}
