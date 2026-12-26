package com.jmreader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderSessionTimerTest {

    @Test
    fun `accumulates only foreground readable segments using monotonic clock`() {
        var now = 1_000L
        val timer = ReaderSessionTimer { now }

        // Initial loading (not readable)
        timer.setReadable(false)
        now += 10_000L
        assertFalse(timer.isRunning)
        assertEquals(0L, timer.elapsedMillis())

        // Loaded and active foreground: 4s
        timer.setReadable(true)
        assertTrue(timer.isRunning)
        now += 4_000L
        assertEquals(4_000L, timer.elapsedMillis())

        // Backgrounded / screen locked for 30 minutes
        timer.setReadable(false)
        now += 30L * 60_000L
        assertEquals(4_000L, timer.elapsedMillis())

        // Resumed for another 3.5s
        timer.setReadable(true)
        now += 3_500L
        assertEquals(7_500L, timer.elapsedMillis())

        assertEquals(7L, timer.finishSeconds())
    }

    @Test
    fun `excludes load failure and empty chapter time`() {
        var now = 5_000L
        val timer = ReaderSessionTimer { now }

        // Failed to load or empty chapter stays non-readable
        timer.setReadable(false)
        now += 60_000L

        assertEquals(0L, timer.finishSeconds())
    }

    @Test
    fun `excludes chapter switch overlap and finish is idempotent`() {
        var now = 100L
        val ch1 = ReaderSessionTimer { now }
        val ch2 = ReaderSessionTimer { now }

        ch1.setReadable(true)
        now += 6_000L

        // Switch initiated: ch1 paused immediately while animation runs; ch2 not yet loaded/readable
        ch1.setReadable(false)
        now += 500L

        // ch2 becomes readable while ch1 is still fading out before dispose
        ch2.setReadable(true)
        now += 5_000L

        // ch1 disposes late: overlap must NOT count in ch1
        assertEquals(6L, ch1.finishSeconds())
        now += 20_000L
        // Repeated finishSeconds() does not add extra time
        assertEquals(6L, ch1.finishSeconds())
        assertEquals(25L, ch2.finishSeconds())
    }

    @Test
    fun `clock moving backward never produces negative duration`() {
        var now = 10_000L
        val timer = ReaderSessionTimer { now }
        timer.setReadable(true)
        now = 8_000L
        assertEquals(0L, timer.elapsedMillis())
        timer.setReadable(false)
        now = 12_000L
        timer.setReadable(true)
        now = 15_000L
        assertEquals(3L, timer.finishSeconds())
    }
}
