package com.jmreader.data

import com.jmreader.data.model.JmException
import com.jmreader.data.page.PageCache
import kotlinx.coroutines.test.runTest

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import kotlinx.coroutines.CancellationException

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PageCacheTest {

    private val root = Files.createTempDirectory("page-cache-test").toFile()
    private var clock = 1_000_000L
    private val cache = PageCache(root, maxBytes = 1_000L, now = { clock })

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `write then read returns the same bytes`() {
        assertTrue(cache.write(cid = 11L, page = 1, bytes = ByteArray(400) { 7 }))
        val bytes = cache.read(11L, 1)
        assertNotNull(bytes)
        assertEquals(400, bytes!!.size)
        assertEquals(7.toByte(), bytes[0])
    }

    @Test
    fun `invalid cached page is replaced only after a successful decode`() = runTest {
        fun decode(bytes: ByteArray): Int {
            if (bytes.single() == 0.toByte()) throw JmException.Parse()
            return bytes.single().toInt()
        }
        cache.write(1, 1, byteArrayOf(0))
        assertEquals(7, cache.decodeOrFetch(1, 1, { byteArrayOf(7) }, ::decode))
        assertEquals(7, cache.decodeOrFetch(1, 1, { error("unexpected fetch") }, ::decode))
        try {
            cache.decodeOrFetch(1, 2, { byteArrayOf(0) }, ::decode)
            fail("invalid response should fail")
        } catch (_: JmException.Parse) {
            assertNull(cache.read(1, 2))
        }
    }

    @Test
    fun `temporary file from an interrupted write is ignored`() {
        val dir = root.resolve("11").apply { mkdirs() }
        dir.resolve("2.tmp").writeBytes(ByteArray(500))

        assertNull(cache.read(11L, 2))
        assertEquals(0L, cache.sizeBytes())
    }

    @Test
    fun `read touches lastModified so hot pages are kept`() {
        cache.write(1L, 1, ByteArray(100))
        val file = cache.file(1L, 1)
        file.setLastModified(10L)

        clock = 999_999L
        assertNotNull(cache.read(1L, 1))
        assertEquals(999_999L, file.lastModified())
    }

    @Test
    fun `prune removes the oldest pages until under the cap`() {
        cache.write(1L, 1, ByteArray(400))
        cache.write(1L, 2, ByteArray(400))
        cache.write(2L, 1, ByteArray(400))
        assertEquals(1_200L, cache.sizeBytes())

        cache.file(1L, 1).setLastModified(1L)
        cache.file(1L, 2).setLastModified(2L)
        cache.file(2L, 1).setLastModified(3L)

        cache.prune(force = true)

        assertFalse(cache.file(1L, 1).exists())
        assertTrue(cache.file(1L, 2).exists())
        assertTrue(cache.file(2L, 1).exists())
        assertEquals(800L, cache.sizeBytes())
        assertTrue(cache.sizeBytes() <= 1_000L)
    }

    @Test
    fun `prune keeps everything when under the cap`() {
        cache.write(1L, 1, ByteArray(100))
        cache.write(1L, 2, ByteArray(100))
        cache.prune(force = true)

        assertTrue(cache.file(1L, 1).exists())
        assertTrue(cache.file(1L, 2).exists())
    }

    @Test
    fun `clear removes every cached page`() {
        cache.write(1L, 1, ByteArray(100))
        cache.write(2L, 1, ByteArray(100))

        cache.clear()

        assertEquals(0L, cache.sizeBytes())
        assertNull(cache.read(1L, 1))
    }

    @Test
    fun `concurrent writes to same page use distinct temps and keep reads hole-free`() {
        val oldBytes = ByteArray(256) { 1 }
        val bytesA = ByteArray(256) { 2 }
        val bytesB = ByteArray(256) { 3 }
        assertTrue(cache.write(1L, 1, oldBytes))

        val executor = Executors.newFixedThreadPool(2)
        try {
            val tmpARef = AtomicReference<File>()
            val tmpBRef = AtomicReference<File>()
            val stagedA = CountDownLatch(1)
            val stagedB = CountDownLatch(1)
            val releaseA = CountDownLatch(1)
            val releaseB = CountDownLatch(1)

            val futureA = executor.submit<Boolean> {
                cache.writeInternal(
                    cid = 1L,
                    page = 1,
                    bytes = bytesA,
                    beforePublish = { tmp, _ ->
                        tmpARef.set(tmp)
                        stagedA.countDown()
                        assertTrue("Timed out waiting to release A", releaseA.await(5, TimeUnit.SECONDS))
                    },
                )
            }
            assertTrue("Timed out waiting for A staging", stagedA.await(5, TimeUnit.SECONDS))

            val futureB = executor.submit<Boolean> {
                cache.writeInternal(
                    cid = 1L,
                    page = 1,
                    bytes = bytesB,
                    beforePublish = { tmp, _ ->
                        tmpBRef.set(tmp)
                        stagedB.countDown()
                        assertTrue("Timed out waiting to release B", releaseB.await(5, TimeUnit.SECONDS))
                    },
                )
            }
            assertTrue("Timed out waiting for B staging", stagedB.await(5, TimeUnit.SECONDS))

            val tmpA = tmpARef.get()
            val tmpB = tmpBRef.get()
            assertNotNull(tmpA)
            assertNotNull(tmpB)
            assertNotEquals(tmpA.absolutePath, tmpB.absolutePath)
            assertTrue(tmpA.exists())
            assertTrue(tmpB.exists())

            // Before either publishes, reader must still see complete old payload (no read hole).
            assertArrayEquals(oldBytes, cache.read(1L, 1))

            releaseA.countDown()
            assertTrue(futureA.get(5, TimeUnit.SECONDS))
            assertArrayEquals(bytesA, cache.read(1L, 1))
            assertFalse(tmpA.exists())
            assertTrue(tmpB.exists())

            releaseB.countDown()
            assertTrue(futureB.get(5, TimeUnit.SECONDS))
            assertArrayEquals(bytesB, cache.read(1L, 1))
            assertEquals(0, tempFiles(root.resolve("1")).size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `failing writes clean only their own temp file and preserve valid target and sibling temp`() {
        val oldBytes = ByteArray(128) { 4 }
        val siblingBytes = ByteArray(128) { 5 }
        assertTrue(cache.write(1L, 1, oldBytes))

        val executor = Executors.newSingleThreadExecutor()
        try {
            val siblingTmpRef = AtomicReference<File>()
            val siblingStaged = CountDownLatch(1)
            val releaseSibling = CountDownLatch(1)

            val siblingFuture = executor.submit<Boolean> {
                cache.writeInternal(
                    cid = 1L,
                    page = 1,
                    bytes = siblingBytes,
                    beforePublish = { tmp, _ ->
                        siblingTmpRef.set(tmp)
                        siblingStaged.countDown()
                        assertTrue("Timed out waiting to release sibling", releaseSibling.await(5, TimeUnit.SECONDS))
                    },
                )
            }
            assertTrue("Timed out waiting for sibling staging", siblingStaged.await(5, TimeUnit.SECONDS))

            val failedWriteTmp = AtomicReference<File>()
            val failedOnWrite = cache.writeInternal(
                cid = 1L,
                page = 1,
                bytes = ByteArray(128) { 6 },
                writeToTemp = { tmp, _ ->
                    failedWriteTmp.set(tmp)
                    tmp.writeBytes(byteArrayOf(9, 9))
                    throw IOException("disk full")
                },
            )
            assertFalse(failedOnWrite)
            assertFalse(failedWriteTmp.get().exists())
            assertTrue(siblingTmpRef.get().exists())
            assertArrayEquals(oldBytes, cache.read(1L, 1))

            val failedReplaceTmp = AtomicReference<File>()
            val failedOnReplace = cache.writeInternal(
                cid = 1L,
                page = 1,
                bytes = ByteArray(128) { 7 },
                beforePublish = { tmp, _ -> failedReplaceTmp.set(tmp) },
                replace = { _, _ -> false },
            )
            assertFalse(failedOnReplace)
            assertFalse(failedReplaceTmp.get().exists())
            assertTrue(siblingTmpRef.get().exists())
            assertArrayEquals(oldBytes, cache.read(1L, 1))

            releaseSibling.countDown()
            assertTrue(siblingFuture.get(5, TimeUnit.SECONDS))
            assertArrayEquals(siblingBytes, cache.read(1L, 1))
            assertEquals(0, tempFiles(root.resolve("1")).size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `cancellation during write rethrows and removes its own temp file`() {
        val oldBytes = ByteArray(64) { 2 }
        assertTrue(cache.write(1L, 1, oldBytes))
        val cancelledTmp = AtomicReference<File>()

        try {
            cache.writeInternal(
                cid = 1L,
                page = 1,
                bytes = ByteArray(64) { 8 },
                writeToTemp = { tmp, _ ->
                    cancelledTmp.set(tmp)
                    throw CancellationException("cancelled")
                },
            )
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }

        assertFalse(cancelledTmp.get().exists())
        assertArrayEquals(oldBytes, cache.read(1L, 1))
        assertEquals(0, tempFiles(root.resolve("1")).size)
    }

    @Test
    fun `prune leaves active temp file and its directory intact until publish`() {
        assertTrue(cache.write(1L, 1, ByteArray(600) { 1 }))
        assertTrue(cache.write(2L, 1, ByteArray(600) { 2 }))
        cache.file(1L, 1).setLastModified(10L)
        cache.file(2L, 1).setLastModified(20L)

        val executor = Executors.newSingleThreadExecutor()
        try {
            val activeTmpRef = AtomicReference<File>()
            val staged = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val newPageBytes = ByteArray(400) { 3 }

            val writeFuture = executor.submit<Boolean> {
                cache.writeInternal(
                    cid = 1L,
                    page = 2,
                    bytes = newPageBytes,
                    writeToTemp = { tmp, data ->
                        activeTmpRef.set(tmp)
                        staged.countDown()
                        assertTrue("Timed out waiting to release write", releaseWrite.await(5, TimeUnit.SECONDS))
                        tmp.writeBytes(data)
                    },
                )
            }
            assertTrue("Timed out waiting for temp creation", staged.await(5, TimeUnit.SECONDS))

            val activeTmp = activeTmpRef.get()
            assertTrue(activeTmp.exists())

            cache.prune(force = true)

            assertFalse(cache.file(1L, 1).exists())
            assertTrue(cache.file(2L, 1).exists())
            assertTrue("Active temp must not be deleted by prune", activeTmp.exists())
            assertTrue("Active chapter dir must not be removed by prune", activeTmp.parentFile!!.exists())

            releaseWrite.countDown()
            assertTrue(writeFuture.get(5, TimeUnit.SECONDS))
            assertArrayEquals(newPageBytes, cache.read(1L, 2))
            assertEquals(0, tempFiles(root.resolve("1")).size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `write recreates chapter dir after prune removes empty directory`() {
        assertTrue(cache.write(1L, 1, ByteArray(600) { 1 }))
        assertTrue(cache.write(2L, 1, ByteArray(600) { 2 }))
        cache.file(1L, 1).setLastModified(10L)
        cache.file(2L, 1).setLastModified(20L)

        val executor = Executors.newSingleThreadExecutor()
        try {
            val readyToRemoveDirs = CountDownLatch(1)
            val releaseRemoveDirs = CountDownLatch(1)

            val pruneFuture = executor.submit {
                cache.pruneInternal(
                    force = true,
                    beforeRemoveEmptyDirs = {
                        readyToRemoveDirs.countDown()
                        assertTrue("Timed out waiting to remove dirs", releaseRemoveDirs.await(5, TimeUnit.SECONDS))
                    },
                )
            }
            assertTrue(readyToRemoveDirs.await(5, TimeUnit.SECONDS))
            releaseRemoveDirs.countDown()
            pruneFuture.get(5, TimeUnit.SECONDS)

            assertFalse(root.resolve("1").exists())

            val bytes = ByteArray(200) { 9 }
            assertTrue(cache.write(1L, 2, bytes))
            assertArrayEquals(bytes, cache.read(1L, 2))
            assertEquals(0, tempFiles(root.resolve("1")).size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent non-forced prune skips duplicate scan while prune is active`() {
        assertTrue(cache.write(1L, 1, ByteArray(100) { 1 }))

        val executor = Executors.newSingleThreadExecutor()
        try {
            val scans = AtomicInteger(0)
            val inPrune = CountDownLatch(1)
            val releasePrune = CountDownLatch(1)

            val first = executor.submit {
                cache.pruneInternal(
                    force = true,
                    afterSnapshot = {
                        scans.incrementAndGet()
                        inPrune.countDown()
                        assertTrue("Timed out waiting to release prune", releasePrune.await(5, TimeUnit.SECONDS))
                    },
                )
            }
            assertTrue(inPrune.await(5, TimeUnit.SECONDS))

            clock += 120_000L
            cache.pruneInternal(
                force = false,
                afterSnapshot = { scans.incrementAndGet() },
            )
            assertEquals(1, scans.get())

            releasePrune.countDown()
            first.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `prune handles concurrent lastModified change during read`() {
        assertTrue(cache.write(1L, 1, ByteArray(400) { 1 }))
        assertTrue(cache.write(1L, 2, ByteArray(400) { 2 }))
        assertTrue(cache.write(2L, 1, ByteArray(400) { 3 }))
        cache.file(1L, 1).setLastModified(1L)
        cache.file(1L, 2).setLastModified(2L)
        cache.file(2L, 1).setLastModified(3L)

        clock = 2_000_000L
        cache.pruneInternal(
            force = true,
            afterSnapshot = {
                // Mutate lastModified after snapshot and before sorting.
                cache.read(1L, 1)
            },
        )

        assertTrue(cache.sizeBytes() <= 1_000L)
    }

    @Test
    fun `clear during staged write prevents resurrecting cleared page`() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val staged = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)

            val writeFuture = executor.submit<Boolean> {
                cache.writeInternal(
                    cid = 1L,
                    page = 1,
                    bytes = ByteArray(200) { 7 },
                    beforePublish = { _, _ ->
                        staged.countDown()
                        assertTrue("Timed out waiting to release write", releaseWrite.await(5, TimeUnit.SECONDS))
                    },
                )
            }
            assertTrue(staged.await(5, TimeUnit.SECONDS))

            cache.clear()
            releaseWrite.countDown()

            assertFalse(writeFuture.get(5, TimeUnit.SECONDS))
            assertNull(cache.read(1L, 1))
            assertEquals(0L, cache.sizeBytes())
        } finally {
            executor.shutdownNow()
        }
    }

    private fun tempFiles(dir: File): List<File> =
        dir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".tmp") }

    @Test fun pruneRemovesOnlyStaleOwnedStagingFiles() {
        val folder = File(root,"1").apply { mkdirs() }
        val old = File(folder,"page-1-test.tmp").apply { writeText("test"); setLastModified(1L) }
        val fresh = File(folder,"page-1-ongoing.tmp").apply { writeText("fresh") }
        val other = File(folder,"user.tmp").apply { writeText("test"); setLastModified(1L) }
        PageCache(root).prune(force = true)
        assertFalse(old.exists())
        assertTrue(fresh.exists() && other.exists())
    }
}
