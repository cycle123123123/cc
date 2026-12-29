package com.jmreader.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class ReadingStatsTest {

    @Test
    fun `streak counts today backwards`() {
        val today = 20_000
        assertEquals(3, ReadingStats.streak(today, setOf(today, today - 1, today - 2)))
    }

    @Test
    fun `streak falls back to yesterday when today is idle`() {
        val today = 20_000
        assertEquals(2, ReadingStats.streak(today, setOf(today - 1, today - 2)))
    }

    @Test
    fun `gap breaks the streak`() {
        val today = 20_000
        assertEquals(1, ReadingStats.streak(today, setOf(today, today - 2, today - 3)))
    }

    @Test
    fun `no activity means zero`() {
        assertEquals(0, ReadingStats.streak(20_000, emptySet()))
        assertEquals(0, ReadingStats.streak(20_000, setOf(19_000)))
    }

    @Test
    fun `todayKey tracks local date across midnight`() {
        val now = java.util.Calendar.getInstance().apply {
            clear()
            set(2026, 0, 2, 0, 0, 0)
        }.timeInMillis
        assertEquals(20455, ReadingStats.todayKey(now))
        assertEquals(20454, ReadingStats.todayKey(now - 1))
    }
}
