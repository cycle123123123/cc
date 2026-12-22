package com.jmreader.data.page

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PageLoaderTest {

    private class FakeBitmap(val name: String) {
        var recycleCount = 0
    }

    @Test
    fun `cancelling between download and decode skips bitmap decoding`() = runTest {
        var active = true
        var boundsCalled = false
        var decodeCalled = false

        try {
            PageLoader.decodePageBytes(
                url = "https://example.com/00001.webp",
                targetWidth = 1080,
                loadBytes = {
                    active = false
                    byteArrayOf(1, 2, 3)
                },
                readBounds = {
                    boundsCalled = true
                    1080 to 1920
                },
                decodeBitmap = { _, _ ->
                    decodeCalled = true
                    FakeBitmap("raw")
                },
                descramble = { bmp, _ -> bmp },
                recycle = { it.recycleCount++ },
                isActive = { active },
                ensureActive = { if (!active) throw CancellationException("cancelled") },
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertFalse(boundsCalled)
        assertFalse(decodeCalled)
    }

    @Test
    fun `cancelling after bounds decode skips full bitmap decode`() = runTest {
        var active = true
        var decodeCalled = false

        try {
            PageLoader.decodePageBytes(
                url = "https://example.com/00001.webp",
                targetWidth = 1080,
                loadBytes = { byteArrayOf(1, 2, 3) },
                readBounds = {
                    active = false
                    1080 to 1920
                },
                decodeBitmap = { _, _ ->
                    decodeCalled = true
                    FakeBitmap("raw")
                },
                descramble = { bmp, _ -> bmp },
                recycle = { it.recycleCount++ },
                isActive = { active },
                ensureActive = { if (!active) throw CancellationException("cancelled") },
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertFalse(decodeCalled)
    }

    @Test
    fun `cancelling after bitmap decode recycles exclusive bitmap and skips descramble`() = runTest {
        var active = true
        var descrambleCalled = false
        val decoded = FakeBitmap("raw")

        try {
            PageLoader.decodePageBytes(
                url = "https://example.com/00001.webp",
                targetWidth = 1080,
                loadBytes = { byteArrayOf(1, 2, 3) },
                readBounds = { 1080 to 1920 },
                decodeBitmap = { _, _ ->
                    active = false
                    decoded
                },
                descramble = { bmp, _ ->
                    descrambleCalled = true
                    bmp
                },
                recycle = { it.recycleCount++ },
                isActive = { active },
                ensureActive = { if (!active) throw CancellationException("cancelled") },
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertFalse(descrambleCalled)
        assertEquals(1, decoded.recycleCount)
    }

    @Test
    fun `cancelling after descramble recycles descrambled bitmap once`() = runTest {
        var active = true
        val raw = FakeBitmap("raw")
        val out = FakeBitmap("out")

        try {
            PageLoader.decodePageBytes(
                url = "https://example.com/00001.webp?v=1",
                targetWidth = 1080,
                loadBytes = { byteArrayOf(1, 2, 3) },
                readBounds = { 1080 to 1920 },
                decodeBitmap = { _, _ -> raw },
                descramble = { bmp, key ->
                    assertEquals("00001", key)
                    bmp.recycleCount++
                    active = false
                    out
                },
                recycle = { it.recycleCount++ },
                isActive = { active },
                ensureActive = { if (!active) throw CancellationException("cancelled") },
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertEquals(1, raw.recycleCount)
        assertEquals(1, out.recycleCount)
    }

    @Test
    fun `descramble failure recycles source bitmap once and rethrows`() = runTest {
        val raw = FakeBitmap("raw")
        val boom = IllegalStateException("descramble failed")

        try {
            PageLoader.decodePageBytes(
                url = "https://example.com/00001.webp",
                targetWidth = 1080,
                loadBytes = { byteArrayOf(1, 2, 3) },
                readBounds = { 1080 to 1920 },
                decodeBitmap = { _, _ -> raw },
                descramble = { _, _ -> throw boom },
                recycle = { it.recycleCount++ },
                isActive = { true },
                ensureActive = { },
            )
            fail("Expected IllegalStateException")
        } catch (actual: IllegalStateException) {
            assertTrue(actual === boom)
        }

        assertEquals(1, raw.recycleCount)
    }

    @Test
    fun `gif skips descramble and still recycles on cancellation`() = runTest {
        var active = true
        var descrambleCalled = false
        val raw = FakeBitmap("gif")

        try {
            PageLoader.decodePageBytes(
                url = "https://example.com/00001.GIF?token=abc",
                targetWidth = 1080,
                loadBytes = { byteArrayOf(1, 2, 3) },
                readBounds = { 800 to 800 },
                decodeBitmap = { _, _ ->
                    active = false
                    raw
                },
                descramble = { bmp, _ ->
                    descrambleCalled = true
                    bmp
                },
                recycle = { it.recycleCount++ },
                isActive = { active },
                ensureActive = { if (!active) throw CancellationException("cancelled") },
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertFalse(descrambleCalled)
        assertEquals(1, raw.recycleCount)
    }

    @Test
    fun `sample size preserves downsampling rules`() {
        assertEquals(1, PageLoader.computeSampleSize(1080, 1920, 1080))
        assertEquals(2, PageLoader.computeSampleSize(2400, 3200, 1080))
        assertEquals(2, PageLoader.computeSampleSize(2000, 4000, 1080))
        assertEquals(4, PageLoader.computeSampleSize(4000, 8000, 1080))
    }
}
