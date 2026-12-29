package com.jmreader.data.download

import kotlinx.coroutines.flow.first
import com.jmreader.data.model.ComicRead
import com.jmreader.data.model.PageImage

import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `old response after pause cannot write or remove resumed download`() = runTest {
        val requests = mutableListOf<Continuation<ByteArray>>()
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { suspendCoroutine { requests += it } },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertEquals(EnqueueResult.Added, repo.enqueue(1, 1, "chapter"))
        runCurrent()
        assertTrue(repo.pause(1).isSuccess)
        assertTrue(repo.resume(1).isSuccess)
        runCurrent()

        requests[0].resume(byteArrayOf(1))
        runCurrent()
        assertNull(repo.pageFile(1, 1))
        assertTrue(repo.get(1)?.isRunning == true)
        assertEquals(EnqueueResult.AlreadyExists, repo.enqueue(1, 1, "chapter"))

        requests[1].resume(byteArrayOf(2))
        runCurrent()
        assertArrayEquals(byteArrayOf(2), repo.pageFile(1, 1)?.readBytes())
        assertTrue(repo.get(1)?.isDone == true)
    }

    @Test
    fun `deleting blocks late writes without removing another download`() = runTest {
        val requests = mutableMapOf<String, Continuation<ByteArray>>()
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { url -> suspendCoroutine { requests[url] = it } },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        repo.enqueue(1, 1, "first")
        repo.enqueue(2, 1, "second")
        runCurrent()
        repo.delete(1)
        requests.getValue("1.jpg").resume(byteArrayOf(1))
        requests.getValue("2.jpg").resume(byteArrayOf(2))
        runCurrent()

        assertFalse(tmp.root.resolve("1").exists())
        assertNull(repo.get(1))
        assertTrue(repo.get(2)?.isDone == true)
    }

    @Test
    fun `constructor does not scan directory until initialized`() = runTest {
        val scans = AtomicInteger(0)
        writeMetaFile(
            DownloadTask(
                cid = 10,
                albumId = 1,
                title = "existing",
                totalPages = 2,
                completed = 2,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 100L,
            ),
        )

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf() },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
        )
        runCurrent()

        assertEquals(0, scans.get())
        assertFalse(repo.state.value.initialized)
        assertTrue(repo.state.value.tasks.isEmpty())
    }

    @Test
    fun `initial scan recovers stale tasks, cleans old tmp, publishes atomically, and runs once`() = runTest {
        val scans = AtomicInteger(0)
        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 1,
                title = "done",
                totalPages = 2,
                completed = 2,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 500L,
            ),
        )
        writeMetaFile(
            DownloadTask(
                cid = 2,
                albumId = 1,
                title = "stale running",
                totalPages = 2,
                completed = 1,
                status = DownloadTask.STATUS_RUNNING,
                updatedAt = 100L,
            ),
        )
        writeMetaFile(
            DownloadTask(
                cid = 3,
                albumId = 1,
                title = "stale pending",
                totalPages = 2,
                completed = 0,
                status = DownloadTask.STATUS_PENDING,
                updatedAt = 50L,
            ),
        )
        val staleTmp = File(tmp.root, "2/2.bin.tmp").apply { parentFile?.mkdirs(); writeText("half") }
        val orphanDir = File(tmp.root, "99").apply { mkdirs() }
        val orphanTmp = File(orphanDir, "meta.json.tmp").apply { writeText("half") }

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf() },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
        )

        val emissions = mutableListOf<DownloadState>()
        val collector = backgroundScope.launch { repo.state.toList(emissions) }
        runCurrent()

        repo.ensureInitialized()
        val waiter1 = async { repo.awaitReady() }
        val waiter2 = async { repo.awaitReady() }
        runCurrent()
        waiter1.await()
        waiter2.await()

        // Repeat wait after ready must not trigger another scan
        repo.awaitReady()
        collector.cancel()

        assertEquals(1, scans.get())
        assertFalse(staleTmp.exists())
        assertFalse(orphanTmp.exists())
        assertTrue(repo.state.value.initialized)
        assertEquals(3, repo.state.value.tasks.size)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(1)?.status)
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(2)?.status)
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(3)?.status)
        // Only initial Loading state and final Ready state (no intermediate partial resets)
        assertEquals(2, emissions.size)
        assertFalse(emissions[0].initialized)
        assertTrue(emissions[0].tasks.isEmpty())
        assertTrue(emissions[1].initialized)
        assertEquals(3, emissions[1].tasks.size)
        // Persisted meta.json updated to paused on disk
        assertEquals(DownloadTask.STATUS_PAUSED, readMetaFile(2).status)
        assertEquals(DownloadTask.STATUS_PAUSED, readMetaFile(3).status)
        // Descending updatedAt order
        val timestamps = repo.state.value.tasks.map { it.updatedAt }
        assertEquals(timestamps.sortedDescending(), timestamps)
    }

    @Test
    fun `cancelling one awaitReady waiter does not cancel shared initialization`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val scans = AtomicInteger(0)
        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 1,
                title = "chapter",
                totalPages = 1,
                completed = 1,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 100L,
            ),
        )

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf() },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
            afterInitialScan = { gate.await() },
        )

        val cancelledWaiter = launch { repo.awaitReady() }
        val survivingWaiter = async { repo.awaitReady() }
        runCurrent()

        cancelledWaiter.cancel()
        runCurrent()
        assertFalse(repo.state.value.initialized)
        assertFalse(survivingWaiter.isCompleted)

        gate.complete(Unit)
        runCurrent()
        survivingWaiter.await()

        assertTrue(repo.state.value.initialized)
        assertEquals(1, scans.get())
        assertEquals(1, repo.state.value.tasks.size)
    }

    @Test
    fun `mutations during initialization wait for scan, keep new task and tmp, and cannot resurrect deleted task`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val scans = AtomicInteger(0)
        val requests = mutableMapOf<String, Continuation<ByteArray>>()

        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 1,
                title = "done",
                totalPages = 1,
                completed = 1,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 300L,
            ),
        )
        File(tmp.root, "1/1.bin").writeBytes(byteArrayOf(1))
        writeMetaFile(
            DownloadTask(
                cid = 2,
                albumId = 1,
                title = "stale to delete",
                totalPages = 1,
                completed = 0,
                status = DownloadTask.STATUS_RUNNING,
                updatedAt = 200L,
            ),
        )
        writeMetaFile(
            DownloadTask(
                cid = 3,
                albumId = 1,
                title = "stale to resume",
                totalPages = 1,
                completed = 0,
                status = DownloadTask.STATUS_RUNNING,
                updatedAt = 100L,
            ),
        )

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { url -> suspendCoroutine { requests[url] = it } },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
            afterInitialScan = { gate.await() },
        )

        repo.ensureInitialized()
        runCurrent()
        assertFalse(repo.state.value.initialized)

        val enqueueDone = async { repo.enqueue(1, 1, "done") }
        val deleteStale = async { repo.delete(2) }
        val resumeStale = async { repo.resume(3) }
        val enqueueNew = async { repo.enqueue(4, 1, "new chapter") }
        runCurrent()

        // Create a fresh .tmp in task 4's dir while mutations wait behind the scan gate
        val newTmp = File(tmp.root, "4/1.bin.tmp").apply { parentFile?.mkdirs(); writeText("new") }
        gate.complete(Unit)
        runCurrent()

        assertEquals(EnqueueResult.AlreadyExists, enqueueDone.await())
        assertTrue(deleteStale.await().isSuccess)
        assertTrue(resumeStale.await().isSuccess)
        assertEquals(EnqueueResult.Added, enqueueNew.await())

        assertEquals(1, scans.get())
        assertTrue(repo.state.value.initialized)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(1)?.status)
        assertNull(repo.get(2))
        assertFalse(File(tmp.root, "2").exists())
        assertTrue(repo.get(3)?.isRunning == true)
        assertTrue(repo.get(4)?.isRunning == true)
        assertTrue(newTmp.exists())
    }

    @Test
    fun `pageFile and localComicRead work without triggering global scan`() = runTest {
        val scans = AtomicInteger(0)
        writeMetaFile(
            DownloadTask(
                cid = 7,
                albumId = 42,
                title = "offline chapter",
                totalPages = 2,
                scrambleId = 220980,
                completed = 2,
                keys = listOf("00001", "00002"),
                status = DownloadTask.STATUS_DONE,
                updatedAt = 100L,
            ),
        )
        File(tmp.root, "7/1.bin").writeBytes(byteArrayOf(1, 2, 3))

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf() },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
        )

        val page = repo.pageFile(7, 1)
        val local = repo.localComicRead(7)
        runCurrent()

        assertNotNull(page)
        assertArrayEquals(byteArrayOf(1, 2, 3), page?.readBytes())
        assertNotNull(local)
        assertEquals(7L, local?.id)
        assertEquals(220980L, local?.scrambleId)
        assertEquals(listOf("local://7/00001", "local://7/00002"), local?.images?.map { it.image })
        assertEquals(0, scans.get())
        assertFalse(repo.state.value.initialized)
    }

    @Test
    fun `missing root directory initializes empty and accepts new enqueue`() = runTest {
        val missingRoot = File(tmp.root, "does-not-exist")
        val repo = DownloadRepository(
            root = missingRoot,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf(9) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        repo.awaitReady()
        assertTrue(repo.state.value.initialized)
        assertTrue(repo.state.value.tasks.isEmpty())

        assertEquals(EnqueueResult.Added, repo.enqueue(5, 1, "fresh"))
        runCurrent()
        assertTrue(repo.get(5)?.isDone == true)
    }

    @Test
    fun `corrupted meta json is skipped while valid tasks load and new enqueue works`() = runTest {
        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 1,
                title = "valid",
                totalPages = 1,
                completed = 1,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 200L,
            ),
        )
        File(tmp.root, "2").mkdirs()
        File(tmp.root, "2/meta.json").writeText("{not valid json")

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf(5) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        repo.awaitReady()
        assertTrue(repo.state.value.initialized)
        assertEquals(listOf(1L), repo.state.value.tasks.map { it.cid })

        assertEquals(EnqueueResult.Added, repo.enqueue(2, 1, "recovered"))
        runCurrent()
        assertTrue(repo.get(2)?.isDone == true)
    }

    @Test
    fun `cancelling UI waiter after enqueue submission still completes enqueue`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf(1) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            afterInitialScan = { gate.await() },
        )

        val waiter = launch { repo.enqueue(10, 1, "chapter 10") }
        runCurrent()
        assertFalse(repo.state.value.initialized)
        assertTrue(waiter.isActive)

        waiter.cancel()
        runCurrent()
        assertTrue(waiter.isCancelled)
        assertFalse(repo.state.value.initialized)

        gate.complete(Unit)
        runCurrent()

        assertTrue(repo.state.value.initialized)
        assertTrue(repo.get(10)?.isDone == true)
        assertArrayEquals(byteArrayOf(1), repo.pageFile(10, 1)?.readBytes())
    }

    @Test
    fun `cancelling UI waiter after enqueueAll submission still enqueues entire batch`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val scans = AtomicInteger(0)
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf(7) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
            afterInitialScan = { gate.await() },
        )

        val waiter = launch {
            repo.enqueueAll(
                listOf(
                    DownloadRequest(1, 9, "c1"),
                    DownloadRequest(2, 9, "c2"),
                    DownloadRequest(3, 9, "c3"),
                ),
            )
        }
        runCurrent()
        waiter.cancel()
        runCurrent()
        assertTrue(waiter.isCancelled)

        gate.complete(Unit)
        runCurrent()

        assertEquals(1, scans.get())
        assertTrue(repo.get(1)?.isDone == true)
        assertTrue(repo.get(2)?.isDone == true)
        assertTrue(repo.get(3)?.isDone == true)
    }

    @Test
    fun `enqueueAll skips already done and duplicate chapters and counts only newly added`() = runTest {
        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 9,
                title = "done",
                totalPages = 1,
                completed = 1,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 100L,
            ),
        )
        File(tmp.root, "1/1.bin").writeBytes(byteArrayOf(1))
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf(3) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        val result = repo.enqueueAll(
            listOf(
                DownloadRequest(1, 9, "done"),
                DownloadRequest(2, 9, "c2"),
                DownloadRequest(2, 9, "c2 dup"),
                DownloadRequest(3, 9, "c3"),
            ),
        )
        runCurrent()

        assertEquals(BatchEnqueueResult(added = 2, skipped = 2, failed = 0, errorMessage = null), result)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(1)?.status)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(2)?.status)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(3)?.status)
    }

    @Test
    fun `cancelling UI waiters after pause resume and delete preserves click order`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val requests = mutableMapOf<String, Continuation<ByteArray>>()
        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 1,
                title = "paused to pause then resume",
                totalPages = 1,
                completed = 0,
                status = DownloadTask.STATUS_PAUSED,
                updatedAt = 300L,
            ),
        )
        writeMetaFile(
            DownloadTask(
                cid = 2,
                albumId = 1,
                title = "to delete",
                totalPages = 1,
                completed = 0,
                status = DownloadTask.STATUS_PAUSED,
                updatedAt = 200L,
            ),
        )
        writeMetaFile(
            DownloadTask(
                cid = 3,
                albumId = 1,
                title = "to resume then pause",
                totalPages = 1,
                completed = 0,
                status = DownloadTask.STATUS_PAUSED,
                updatedAt = 100L,
            ),
        )

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { url -> suspendCoroutine { requests[url] = it } },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            afterInitialScan = { gate.await() },
        )

        val w1 = launch { repo.pause(1) }
        val w2 = launch { repo.resume(1) }
        val w3 = launch { repo.delete(2) }
        val w4 = launch { repo.resume(3) }
        val w5 = launch { repo.pause(3) }
        runCurrent()

        listOf(w1, w2, w3, w4, w5).forEach { it.cancel() }
        runCurrent()

        gate.complete(Unit)
        runCurrent()

        assertTrue(repo.get(1)?.isRunning == true)
        assertNull(repo.get(2))
        assertFalse(File(tmp.root, "2").exists())
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(3)?.status)
    }

    @Test
    fun `cancelling repository scope cancels pending queued command`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val repoScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val repo = DownloadRepository(
            root = tmp.root,
            scope = repoScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf(1) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            afterInitialScan = { gate.await() },
        )

        val waiter = launch { repo.enqueue(99, 1, "should cancel") }
        runCurrent()

        repoScope.cancel()
        runCurrent()

        assertTrue(waiter.isCancelled)
        assertFalse(repo.state.value.initialized)
        assertFalse(File(tmp.root, "99/meta.json").exists())
    }

    @Test
    fun `failed delete returning false keeps done task consistent with disk without full scan`() = runTest {
        val scans = AtomicInteger(0)
        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 1,
                title = "protected",
                totalPages = 1,
                completed = 1,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 200L,
            ),
        )
        writeMetaFile(
            DownloadTask(
                cid = 2,
                albumId = 1,
                title = "deletable",
                totalPages = 1,
                completed = 1,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 100L,
            ),
        )
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf() },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
            deleteDir = { dir -> dir.name != "1" && dir.deleteRecursively() },
        )

        repo.awaitReady()
        assertEquals(1, scans.get())

        val deleteRes = repo.delete(1)
        assertTrue(deleteRes.isFailure)
        assertEquals(1, scans.get())
        assertEquals(DownloadTask.STATUS_DONE, repo.get(1)?.status)
        assertEquals(setOf(1L, 2L), repo.state.value.tasks.map { it.cid }.toSet())
        assertTrue(File(tmp.root, "1/meta.json").exists())

        assertTrue(repo.delete(2).isSuccess)
        assertEquals(1, scans.get())
        assertNull(repo.get(2))
        assertEquals(listOf(1L), repo.state.value.tasks.map { it.cid })
    }

    @Test
    fun `failed delete on running and pending tasks cancels worker blocks late write and shows paused`() = runTest {
        val scans = AtomicInteger(0)
        val requests = mutableMapOf<String, Continuation<ByteArray>>()
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { url -> suspendCoroutine { requests[url] = it } },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
            deleteDir = { dir -> dir.name == "2" && dir.deleteRecursively() },
        )

        // With MAX_PARALLEL_CHAPTERS = 2, tasks 1 & 2 are running and task 3 stays pending
        repo.enqueueAll(
            listOf(
                DownloadRequest(1, 1, "running fail delete"),
                DownloadRequest(2, 1, "running ok delete"),
                DownloadRequest(3, 1, "pending fail delete"),
            ),
        )
        runCurrent()
        assertEquals(1, scans.get())
        assertEquals(DownloadTask.STATUS_RUNNING, repo.get(1)?.status)
        assertEquals(DownloadTask.STATUS_RUNNING, repo.get(2)?.status)
        assertEquals(DownloadTask.STATUS_PENDING, repo.get(3)?.status)

        assertTrue(repo.delete(1).isFailure)
        assertTrue(repo.delete(3).isFailure)
        runCurrent()

        assertEquals(1, scans.get())
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(1)?.status)
        assertEquals(DownloadTask.STATUS_PAUSED, readMetaFile(1).status)
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(3)?.status)
        assertEquals(DownloadTask.STATUS_PAUSED, readMetaFile(3).status)

        // Late network response from deleted/failed task 1 must not write or change status
        requests.getValue("1.jpg").resume(byteArrayOf(42))
        runCurrent()
        assertNull(repo.pageFile(1, 1))
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(1)?.status)

        // Task 2 stays unaffected and finishes normally
        requests.getValue("2.jpg").resume(byteArrayOf(99))
        runCurrent()
        assertEquals(DownloadTask.STATUS_DONE, repo.get(2)?.status)

        // Failed-to-delete task 1 remains resumable
        repo.resume(1)
        runCurrent()
        assertEquals(DownloadTask.STATUS_RUNNING, repo.get(1)?.status)
        requests.getValue("1.jpg").resume(byteArrayOf(77))
        runCurrent()
        assertEquals(DownloadTask.STATUS_DONE, repo.get(1)?.status)
        assertArrayEquals(byteArrayOf(77), repo.pageFile(1, 1)?.readBytes())
    }

    @Test
    fun `delete returning true when meta still exists keeps task consistent with disk`() = runTest {
        val scans = AtomicInteger(0)
        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 1,
                title = "still on disk",
                totalPages = 1,
                completed = 1,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 100L,
            ),
        )
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf() },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
            deleteDir = { true },
        )

        repo.awaitReady()
        repo.delete(1)

        assertEquals(1, scans.get())
        assertEquals(DownloadTask.STATUS_DONE, repo.get(1)?.status)
    }

    @Test
    fun `delete returning false when meta is gone removes task without full scan`() = runTest {
        val scans = AtomicInteger(0)
        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 1,
                title = "meta removed",
                totalPages = 1,
                completed = 1,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 100L,
            ),
        )
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf() },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
            deleteDir = { dir ->
                File(dir, "meta.json").delete()
                false
            },
        )

        repo.awaitReady()
        assertTrue(repo.delete(1).isFailure)

        assertEquals(1, scans.get())
        assertNull(repo.get(1))
    }

    @Test
    fun `delete throwing exception keeps meta consistent and pauses running task without full scan`() = runTest {
        val scans = AtomicInteger(0)
        val requests = mutableMapOf<String, Continuation<ByteArray>>()
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { url -> suspendCoroutine { requests[url] = it } },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            listRootEntries = { countScan(scans) },
            deleteDir = { throw SecurityException("denied") },
        )

        repo.enqueue(1, 1, "throwing delete")
        runCurrent()
        assertTrue(repo.delete(1).isFailure)
        runCurrent()

        assertEquals(1, scans.get())
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(1)?.status)
        assertEquals(DownloadTask.STATUS_PAUSED, readMetaFile(1).status)
    }

    @Test
    fun `initial enqueue write failure does not start worker or publish phantom task`() = runTest {
        val failWrite = AtomicBoolean(true)
        val comicReads = AtomicInteger(0)
        val pageDownloads = AtomicInteger(0)
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = { cid ->
                comicReads.incrementAndGet()
                comic(cid)
            },
            downloadBytes = {
                pageDownloads.incrementAndGet()
                byteArrayOf(9)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { file, content ->
                if (failWrite.get()) throw IOException("disk full")
                com.jmreader.core.AtomicFile.writeText(file, content)
            },
        )

        val failed = repo.enqueue(42, 1, "cannot persist")
        runCurrent()

        assertTrue(failed is EnqueueResult.Failed)
        assertEquals(0, comicReads.get())
        assertEquals(0, pageDownloads.get())
        assertNull(repo.get(42))
        assertTrue(repo.state.value.tasks.isEmpty())
        assertFalse(File(tmp.root, "42/meta.json").exists())

        // Once disk recovers, enqueue succeeds cleanly and persists DONE
        failWrite.set(false)
        assertEquals(EnqueueResult.Added, repo.enqueue(42, 1, "cannot persist"))
        runCurrent()

        assertEquals(1, comicReads.get())
        assertEquals(1, pageDownloads.get())
        assertEquals(DownloadTask.STATUS_DONE, repo.get(42)?.status)
        assertEquals(DownloadTask.STATUS_DONE, readMetaFile(42).status)
        assertNull(repo.get(42)?.error)
    }

    @Test
    fun `enqueueAll distinguishes added skipped and write failures and continues remaining items`() = runTest {
        writeMetaFile(
            DownloadTask(
                cid = 1,
                albumId = 9,
                title = "done",
                totalPages = 1,
                completed = 1,
                status = DownloadTask.STATUS_DONE,
                updatedAt = 100L,
            ),
        )
        File(tmp.root, "1/1.bin").writeBytes(byteArrayOf(1))
        val comicReads = mutableListOf<Long>()
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = { cid ->
                comicReads += cid
                comic(cid)
            },
            downloadBytes = { byteArrayOf(3) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { file, content ->
                if (file.parentFile?.name == "2") throw IOException("readonly dir")
                com.jmreader.core.AtomicFile.writeText(file, content)
            },
        )

        val result = repo.enqueueAll(
            listOf(
                DownloadRequest(1, 9, "done"),
                DownloadRequest(2, 9, "fails"),
                DownloadRequest(3, 9, "succeeds"),
            ),
        )
        runCurrent()

        assertEquals(1, result.added)
        assertEquals(1, result.skipped)
        assertEquals(1, result.failed)
        assertNotNull(result.errorMessage)
        assertEquals(listOf(3L), comicReads)
        assertNull(repo.get(2))
        assertEquals(DownloadTask.STATUS_DONE, repo.get(1)?.status)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(3)?.status)
    }

    @Test
    fun `resume and enqueue on existing paused task preserve old meta and pages when write fails`() = runTest {
        val failWrite = AtomicBoolean(true)
        val comicReads = AtomicInteger(0)
        val downloadedPages = mutableListOf<String>()
        writeMetaFile(
            DownloadTask(
                cid = 11,
                albumId = 7,
                title = "partial",
                totalPages = 2,
                scrambleId = 12345L,
                completed = 1,
                keys = listOf("00001", "00002"),
                status = DownloadTask.STATUS_PAUSED,
                updatedAt = 100L,
            ),
        )
        File(tmp.root, "11/1.bin").writeBytes(byteArrayOf(11))

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = { cid ->
                comicReads.incrementAndGet()
                twoPageComic(cid)
            },
            downloadBytes = { url ->
                downloadedPages += url
                byteArrayOf(22)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { file, content ->
                if (failWrite.get()) throw IOException("disk full")
                com.jmreader.core.AtomicFile.writeText(file, content)
            },
        )

        repo.awaitReady()
        assertTrue(repo.resume(11).isFailure)
        runCurrent()

        assertEquals(0, comicReads.get())
        assertEquals(DownloadTask.STATUS_FAILED, repo.get(11)?.status)
        assertEquals(1, repo.get(11)?.completed)
        assertEquals(2, repo.get(11)?.totalPages)
        assertEquals(12345L, repo.get(11)?.scrambleId)
        assertEquals(listOf("00001", "00002"), repo.get(11)?.keys)
        assertNotNull(repo.get(11)?.error)
        assertEquals(DownloadTask.STATUS_PAUSED, readMetaFile(11).status)

        assertTrue(repo.enqueue(11, 7, "partial") is EnqueueResult.Failed)
        runCurrent()
        assertEquals(0, comicReads.get())
        assertEquals(DownloadTask.STATUS_FAILED, repo.get(11)?.status)
        assertEquals(listOf("00001", "00002"), repo.get(11)?.keys)

        // Recover disk and retry: reuses page 1 and only downloads page 2
        failWrite.set(false)
        assertTrue(repo.resume(11).isSuccess)
        runCurrent()

        assertEquals(listOf("11-2.jpg"), downloadedPages)
        assertArrayEquals(byteArrayOf(11), repo.pageFile(11, 1)?.readBytes())
        assertArrayEquals(byteArrayOf(22), repo.pageFile(11, 2)?.readBytes())
        assertEquals(DownloadTask.STATUS_DONE, repo.get(11)?.status)
        assertEquals(DownloadTask.STATUS_DONE, readMetaFile(11).status)
        assertNull(repo.get(11)?.error)
    }

    @Test
    fun `progress meta write failure after page 1 keeps page file fails visibly and resumes missing page only`() = runTest {
        val failProgressWrite = AtomicBoolean(true)
        val firstRunDownloads = mutableListOf<String>()
        val repo1 = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { url ->
                firstRunDownloads += url
                byteArrayOf(10)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { file, content ->
                if (failProgressWrite.get() && content.contains("\"completed\":1") && content.contains("\"status\":\"running\"")) {
                    throw IOException("meta write failed")
                }
                com.jmreader.core.AtomicFile.writeText(file, content)
            },
        )

        assertEquals(EnqueueResult.Added, repo1.enqueue(20, 5, "two pages"))
        runCurrent()

        assertEquals(listOf("20-1.jpg"), firstRunDownloads)
        assertArrayEquals(byteArrayOf(10), repo1.pageFile(20, 1)?.readBytes())
        assertNull(repo1.pageFile(20, 2))
        val afterFail = repo1.get(20)
        assertNotNull(afterFail)
        assertEquals(DownloadTask.STATUS_FAILED, afterFail?.status)
        assertEquals(1, afterFail?.completed)
        assertEquals(2, afterFail?.totalPages)
        assertNotNull(afterFail?.error)
        assertEquals(DownloadTask.STATUS_FAILED, readMetaFile(20).status)
        assertEquals(1, readMetaFile(20).completed)

        // Simulate app restart after disk recovers
        failProgressWrite.set(false)
        val secondRunDownloads = mutableListOf<String>()
        val repo2 = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { url ->
                secondRunDownloads += url
                byteArrayOf(20)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        repo2.awaitReady()
        assertEquals(DownloadTask.STATUS_FAILED, repo2.get(20)?.status)
        assertNotNull(repo2.get(20)?.error)

        assertTrue(repo2.resume(20).isSuccess)
        runCurrent()

        assertEquals(listOf("20-2.jpg"), secondRunDownloads)
        assertArrayEquals(byteArrayOf(10), repo2.pageFile(20, 1)?.readBytes())
        assertArrayEquals(byteArrayOf(20), repo2.pageFile(20, 2)?.readBytes())
        assertEquals(DownloadTask.STATUS_DONE, repo2.get(20)?.status)
        assertEquals(DownloadTask.STATUS_DONE, readMetaFile(20).status)
        assertNull(repo2.get(20)?.error)
    }

    @Test
    fun `final DONE meta write failure never publishes DONE and recovers without re-downloading pages`() = runTest {
        val failAllAfterDoneAttempt = AtomicBoolean(false)
        val firstRunDownloads = mutableListOf<String>()
        val repo1 = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { url ->
                firstRunDownloads += url
                byteArrayOf(if (url.endsWith("1.jpg")) 1 else 2)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { file, content ->
                if (content.contains("\"status\":\"done\"")) {
                    failAllAfterDoneAttempt.set(true)
                    throw IOException("cannot persist done")
                }
                if (failAllAfterDoneAttempt.get()) {
                    throw IOException("disk still unwritable")
                }
                com.jmreader.core.AtomicFile.writeText(file, content)
            },
        )

        assertEquals(EnqueueResult.Added, repo1.enqueue(30, 5, "done fail"))
        runCurrent()

        assertEquals(listOf("30-1.jpg", "30-2.jpg"), firstRunDownloads)
        assertArrayEquals(byteArrayOf(1), repo1.pageFile(30, 1)?.readBytes())
        assertArrayEquals(byteArrayOf(2), repo1.pageFile(30, 2)?.readBytes())
        // Neither memory nor disk may claim DONE
        assertEquals(DownloadTask.STATUS_FAILED, repo1.get(30)?.status)
        assertNotNull(repo1.get(30)?.error)
        assertEquals(2, repo1.get(30)?.completed)
        assertEquals(DownloadTask.STATUS_RUNNING, readMetaFile(30).status)
        assertEquals(2, readMetaFile(30).completed)

        // Restart once disk is writable again: recovers as PAUSED (not DONE), then resume downloads 0 pages
        val secondRunDownloads = mutableListOf<String>()
        val repo2 = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { url ->
                secondRunDownloads += url
                byteArrayOf(99)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        repo2.awaitReady()
        assertEquals(DownloadTask.STATUS_PAUSED, repo2.get(30)?.status)
        assertEquals(DownloadTask.STATUS_PAUSED, readMetaFile(30).status)

        assertTrue(repo2.resume(30).isSuccess)
        runCurrent()

        assertTrue(secondRunDownloads.isEmpty())
        assertEquals(DownloadTask.STATUS_DONE, repo2.get(30)?.status)
        assertEquals(DownloadTask.STATUS_DONE, readMetaFile(30).status)
        assertNull(repo2.get(30)?.error)
    }

    @Test
    fun `pause write failure cancels worker keeps old meta and allows subsequent commands`() = runTest {
        val requests = mutableMapOf<String, Continuation<ByteArray>>()
        val failWrite = AtomicBoolean(false)
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { url -> suspendCoroutine { requests[url] = it } },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { file, content ->
                if (failWrite.get()) throw IOException("pause write failed")
                com.jmreader.core.AtomicFile.writeText(file, content)
            },
        )

        assertEquals(EnqueueResult.Added, repo.enqueue(40, 1, "pausable"))
        runCurrent()
        assertEquals(DownloadTask.STATUS_RUNNING, repo.get(40)?.status)

        failWrite.set(true)
        assertTrue(repo.pause(40).isFailure)
        runCurrent()

        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(40)?.status)
        assertNotNull(repo.get(40)?.error)
        assertEquals(DownloadTask.STATUS_RUNNING, readMetaFile(40).status)

        // Late response from cancelled worker must not write
        requests.getValue("40.jpg").resume(byteArrayOf(55))
        runCurrent()
        assertNull(repo.pageFile(40, 1))
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(40)?.status)

        // Subsequent command after disk recovery still runs normally
        failWrite.set(false)
        assertTrue(repo.resume(40).isSuccess)
        runCurrent()
        requests.getValue("40.jpg").resume(byteArrayOf(66))
        runCurrent()
        assertEquals(DownloadTask.STATUS_DONE, repo.get(40)?.status)
        assertEquals(DownloadTask.STATUS_DONE, readMetaFile(40).status)
        assertNull(repo.get(40)?.error)
    }

    @Test
    fun `persistent meta write failure after page 1 preserves old meta on disk and recovers safely on restart`() = runTest {
        val failAllAfterPage1 = AtomicBoolean(false)
        val repo1 = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { byteArrayOf(7) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { file, content ->
                if (content.contains("\"completed\":1") && content.contains("\"status\":\"running\"")) {
                    failAllAfterPage1.set(true)
                }
                if (failAllAfterPage1.get()) throw IOException("disk completely unwritable")
                com.jmreader.core.AtomicFile.writeText(file, content)
            },
        )

        assertEquals(EnqueueResult.Added, repo1.enqueue(50, 1, "unwritable"))
        runCurrent()

        assertArrayEquals(byteArrayOf(7), repo1.pageFile(50, 1)?.readBytes())
        assertNull(repo1.pageFile(50, 2))
        assertEquals(DownloadTask.STATUS_FAILED, repo1.get(50)?.status)
        assertEquals(1, repo1.get(50)?.completed)
        assertNotNull(repo1.get(50)?.error)
        // Old disk meta remains valid RUNNING with completed=0
        assertEquals(DownloadTask.STATUS_RUNNING, readMetaFile(50).status)
        assertEquals(0, readMetaFile(50).completed)

        // Restart when disk is writable again: recovers as PAUSED, skips page 1, only downloads page 2
        val resumedDownloads = mutableListOf<String>()
        val repo2 = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { url ->
                resumedDownloads += url
                byteArrayOf(8)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        repo2.awaitReady()
        assertEquals(DownloadTask.STATUS_PAUSED, repo2.get(50)?.status)
        assertTrue(repo2.resume(50).isSuccess)
        runCurrent()

        assertEquals(listOf("50-2.jpg"), resumedDownloads)
        assertEquals(DownloadTask.STATUS_DONE, repo2.get(50)?.status)
        assertEquals(DownloadTask.STATUS_DONE, readMetaFile(50).status)
    }

    @Test
    fun `initial scan write failure keeps task paused with visible error`() = runTest {
        writeMetaFile(
            DownloadTask(
                cid = 60,
                albumId = 1,
                title = "stale running",
                totalPages = 2,
                completed = 1,
                status = DownloadTask.STATUS_RUNNING,
                updatedAt = 100L,
            ),
        )
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { byteArrayOf(1) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { _, _ -> throw IOException("readonly") },
        )

        repo.awaitReady()
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(60)?.status)
        assertNotNull(repo.get(60)?.error)
        assertEquals(DownloadTask.STATUS_RUNNING, readMetaFile(60).status)
    }

    @Test
    fun `legacy meta json without error field deserializes cleanly`() = runTest {
        val dir = File(tmp.root, "70").apply { mkdirs() }
        File(dir, "meta.json").writeText(
            """{"cid":70,"albumId":1,"title":"legacy","totalPages":1,"scrambleId":0,"completed":1,"keys":["00001"],"status":"done","updatedAt":123}""",
        )
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { byteArrayOf(1) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        repo.awaitReady()
        val loaded = repo.get(70)
        assertNotNull(loaded)
        assertEquals(DownloadTask.STATUS_DONE, loaded?.status)
        assertNull(loaded?.error)
    }

    @Test
    fun `failed delete with unwritable fallback paused meta keeps error visible`() = runTest {
        val requests = mutableMapOf<String, Continuation<ByteArray>>()
        val failWrite = AtomicBoolean(false)
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::comic,
            downloadBytes = { url -> suspendCoroutine { requests[url] = it } },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            deleteDir = { false },
            writeMetaFile = { file, content ->
                if (failWrite.get()) throw IOException("cannot persist paused")
                com.jmreader.core.AtomicFile.writeText(file, content)
            },
        )

        assertEquals(EnqueueResult.Added, repo.enqueue(80, 1, "locked"))
        runCurrent()
        assertEquals(DownloadTask.STATUS_RUNNING, repo.get(80)?.status)

        failWrite.set(true)
        val deleteRes = repo.delete(80)
        runCurrent()

        assertTrue(deleteRes.isFailure)
        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(80)?.status)
        assertNotNull(repo.get(80)?.error)
        assertEquals(DownloadTask.STATUS_RUNNING, readMetaFile(80).status)

        requests.getValue("80.jpg").resume(byteArrayOf(1))
        runCurrent()
        assertNull(repo.pageFile(80, 1))
    }

    @Test
    fun `ensureInitialized and UNDISPATCHED commands do not block while stateLock is held by disk IO`() {
        val ioExecutor = Executors.newFixedThreadPool(3)
        val ioDispatcher = ioExecutor.asCoroutineDispatcher()
        val repoScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        val delete1Entered = CountDownLatch(1)
        val releaseDelete1 = CountDownLatch(1)
        val ensureReturned = CountDownLatch(1)
        val uiChecksPassed = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        val cmd1Done = CompletableDeferred<Unit>()
        val worker2Done = CompletableDeferred<Unit>()
        var uiFailure: Throwable? = null

        try {
            writeMetaFile(
                DownloadTask(
                    cid = 1,
                    albumId = 1,
                    title = "slow delete",
                    totalPages = 1,
                    completed = 1,
                    status = DownloadTask.STATUS_DONE,
                    updatedAt = 200L,
                ),
            )
            writeMetaFile(
                DownloadTask(
                    cid = 2,
                    albumId = 1,
                    title = "replace after delete",
                    totalPages = 1,
                    completed = 1,
                    status = DownloadTask.STATUS_DONE,
                    updatedAt = 100L,
                ),
            )

            val repo = DownloadRepository(
                root = tmp.root,
                scope = repoScope,
                comicRead = { cid ->
                    events.add("comicRead-$cid")
                    comic(cid)
                },
                downloadBytes = {
                    byteArrayOf(7).also { worker2Done.complete(Unit) }
                },
                ioDispatcher = ioDispatcher,
                deleteDir = { dir ->
                    when (dir.name) {
                        "1" -> {
                            events.add("delete-1-start")
                            delete1Entered.countDown()
                            if (!releaseDelete1.await(5, TimeUnit.SECONDS)) {
                                events.add("delete-1-timeout")
                            }
                            val deleted = dir.deleteRecursively()
                            events.add("delete-1-end")
                            deleted
                        }
                        "2" -> {
                            events.add("delete-2")
                            dir.deleteRecursively()
                        }
                        else -> dir.deleteRecursively()
                    }
                },
            )

            runBlocking { repo.awaitReady() }

            val firstCaller = repoScope.launch {
                repo.delete(1)
                cmd1Done.complete(Unit)
            }
            assertTrue(
                "delete(1) did not enter deleteDir holding stateLock",
                delete1Entered.await(5, TimeUnit.SECONDS),
            )

            val uiThread = thread(name = "test-ui-thread") {
                try {
                    repo.ensureInitialized()
                    ensureReturned.countDown()

                    runBlocking {
                        val w2 = launch(start = CoroutineStart.UNDISPATCHED) {
                            repo.delete(2)
                        }
                        val w3 = launch(start = CoroutineStart.UNDISPATCHED) {
                            repo.enqueue(2, 1, "re-added")
                        }
                        // Both commands synchronously passed submitCommand and suspended at await().
                        assertTrue(w2.isActive)
                        assertTrue(w3.isActive)
                        uiChecksPassed.countDown()

                        // Cancelling UI waiters must not cancel accepted commands or break FIFO.
                        w2.cancel()
                        w3.cancel()
                    }
                } catch (t: Throwable) {
                    uiFailure = t
                    ensureReturned.countDown()
                    uiChecksPassed.countDown()
                }
            }

            assertTrue(
                "ensureInitialized blocked on stateLock",
                ensureReturned.await(2, TimeUnit.SECONDS),
            )
            assertTrue(
                "UNDISPATCHED submitCommand blocked on stateLock",
                uiChecksPassed.await(2, TimeUnit.SECONDS),
            )
            uiThread.join(2_000)
            assertFalse("UI thread did not exit promptly", uiThread.isAlive)
            uiFailure?.let { throw it }

            assertEquals(listOf("delete-1-start"), events.toList())
            assertTrue(firstCaller.isActive)

            releaseDelete1.countDown()
            runBlocking {
                withTimeout(5_000) {
                    cmd1Done.await()
                    worker2Done.await()
                }
            }
            runBlocking {
                withTimeout(5000) { repo.state.first { state -> state.tasks.any { it.cid == 2L && it.isDone } } }
            }

            assertEquals(
                listOf("delete-1-start", "delete-1-end", "delete-2", "comicRead-2"),
                events.toList(),
            )
            assertNull(repo.get(1))
            assertTrue(repo.get(2)?.isDone == true)
            assertEquals("re-added", repo.get(2)?.title)
        } finally {
            releaseDelete1.countDown()
            repoScope.cancel()
            ioDispatcher.close()
            ioExecutor.shutdownNow()
        }
    }

    @Test
    fun `meta publish replace failure keeps old meta intact without bak and allows retry`() = runTest {
        val failReplace = AtomicBoolean(true)
        var replaceAttempted = false
        val original = DownloadTask(
            cid = 91,
            albumId = 7,
            title = "existing",
            totalPages = 2,
            scrambleId = 123L,
            completed = 1,
            keys = listOf("00001", "00002"),
            status = DownloadTask.STATUS_PAUSED,
            updatedAt = 100L,
        )
        writeMetaFile(original)
        File(tmp.root, "91/1.bin").writeBytes(byteArrayOf(11))

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { byteArrayOf(22) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { file, content ->
                com.jmreader.core.AtomicFile.write(
                    target = file,
                    replace = { tmpFile, target ->
                        replaceAttempted = true
                        if (failReplace.get()) {
                            assertTrue(tmpFile.isFile)
                            assertTrue(target.isFile)
                            false
                        } else {
                            com.jmreader.core.AtomicFile.replaceFile(tmpFile, target)
                        }
                    },
                ) { it.writeText(content) }
            },
        )

        repo.awaitReady()
        assertTrue(repo.resume(91).isFailure)
        runCurrent()

        assertTrue(replaceAttempted)
        assertTrue(File(tmp.root, "91/meta.json").isFile)
        assertFalse(File(tmp.root, "91/meta.json.tmp").exists())
        assertFalse(File(tmp.root, "91/meta.json.bak").exists())
        assertEquals(original, readMetaFile(91))
        assertEquals(DownloadTask.STATUS_FAILED, repo.get(91)?.status)
        assertNotNull(repo.get(91)?.error)

        // Fresh repository reading before/after scan still sees the intact old task and offline page
        val repoReloaded = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { byteArrayOf(22) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )
        assertEquals(original, repoReloaded.get(91))
        assertNotNull(repoReloaded.localComicRead(91))
        repoReloaded.awaitReady()
        assertEquals(original, repoReloaded.get(91))

        // Recover replace and retry on the original repository
        failReplace.set(false)
        assertTrue(repo.resume(91).isSuccess)
        runCurrent()

        assertFalse(File(tmp.root, "91/meta.json.tmp").exists())
        assertFalse(File(tmp.root, "91/meta.json.bak").exists())
        assertEquals(DownloadTask.STATUS_DONE, repo.get(91)?.status)
        assertEquals(DownloadTask.STATUS_DONE, readMetaFile(91).status)
        assertNull(repo.get(91)?.error)
        assertArrayEquals(byteArrayOf(11), repo.pageFile(91, 1)?.readBytes())
        assertArrayEquals(byteArrayOf(22), repo.pageFile(91, 2)?.readBytes())
    }

    @Test
    fun `incomplete manifest totalPage 3 with pages 1 and 3 never marks done and allows retry`() = runTest {
        val returnFull = AtomicBoolean(false)
        val downloaded = mutableListOf<String>()
        // Pre-seed page 1 to verify completed files are preserved on manifest failure and retry
        File(tmp.root, "101/1.bin").apply { parentFile?.mkdirs(); writeBytes(byteArrayOf(11)) }

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = { cid ->
                if (!returnFull.get()) {
                    ComicRead(
                        id = cid,
                        scrambleId = 220980,
                        totalPage = 3,
                        name = "gap",
                        images = listOf(
                            PageImage(1, "00001.webp"),
                            PageImage(3, "00003.webp"),
                        ),
                    )
                } else {
                    ComicRead(
                        id = cid,
                        scrambleId = 220980,
                        totalPage = 3,
                        name = "gap",
                        images = listOf(
                            PageImage(1, "00001.webp"),
                            PageImage(2, "00002.webp"),
                            PageImage(3, "00003.webp"),
                        ),
                    )
                }
            },
            downloadBytes = { url ->
                downloaded += url
                byteArrayOf(if (url.contains("00002")) 22 else 33)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertEquals(EnqueueResult.Added, repo.enqueue(101, 7, "gap"))
        runCurrent()

        val failed = repo.get(101)
        assertNotNull(failed)
        assertEquals(DownloadTask.STATUS_FAILED, failed?.status)
        assertFalse(failed?.isDone == true)
        assertEquals(0, failed?.totalPages)
        assertEquals(0, failed?.completed)
        assertEquals(DownloadRepository.INCOMPLETE_ERROR, failed?.error)
        assertEquals(DownloadTask.STATUS_FAILED, readMetaFile(101).status)
        assertEquals(0, readMetaFile(101).completed)
        assertNull(repo.localComicRead(101))
        assertTrue(downloaded.isEmpty())
        assertArrayEquals(byteArrayOf(11), repo.pageFile(101, 1)?.readBytes())
        assertNull(repo.pageFile(101, 2))
        assertNull(repo.pageFile(101, 3))

        // Retry must NOT return AlreadyExists
        returnFull.set(true)
        assertEquals(EnqueueResult.Added, repo.enqueue(101, 7, "gap"))
        runCurrent()

        assertEquals(listOf("00002.webp", "00003.webp"), downloaded)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(101)?.status)
        assertEquals(3, repo.get(101)?.completed)
        assertEquals(3, repo.get(101)?.totalPages)
        assertNull(repo.get(101)?.error)
        assertEquals(listOf("00001", "00002", "00003"), repo.get(101)?.keys)
        assertArrayEquals(byteArrayOf(11), repo.pageFile(101, 1)?.readBytes())
        assertArrayEquals(byteArrayOf(22), repo.pageFile(101, 2)?.readBytes())
        assertArrayEquals(byteArrayOf(33), repo.pageFile(101, 3)?.readBytes())
    }

    @Test
    fun `nonempty corrupt responses fail and retry repairs a corrupt saved page`() = runTest {
        var good = false
        val requests = mutableListOf<String>()
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { url ->
                requests += url
                byteArrayOf(if (url.endsWith("2.jpg") && !good) 0 else 1)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            isDecodableImage = { it.firstOrNull() == 1.toByte() },
        )
        repo.enqueue(102, 1, "test")
        runCurrent()
        assertEquals(DownloadRepository.INVALID_IMAGE_ERROR, repo.get(102)?.error)
        assertNull(repo.pageFile(102, 2))

        good = true
        repo.resume(102)
        runCurrent()
        assertEquals(DownloadTask.STATUS_DONE, repo.get(102)?.status)
        repo.pageFile(102, 2)!!.writeBytes(byteArrayOf(0))
        assertEquals(DownloadTask.STATUS_FAILED, repo.verifyCompleted(102).getOrThrow()?.status)

        requests.clear()
        repo.resume(102)
        runCurrent()
        assertEquals(listOf("102-2.jpg"), requests)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(102)?.status)
        assertArrayEquals(byteArrayOf(1), repo.pageFile(102, 2)?.readBytes())
    }

    @Test
    fun `empty bytes response is not written to disk fails visibly and retries missing page only`() = runTest {
        val emptyPage2 = AtomicBoolean(true)
        val downloads = mutableListOf<String>()
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { url ->
                downloads += url
                when {
                    url.endsWith("1.jpg") -> byteArrayOf(10)
                    emptyPage2.get() -> ByteArray(0)
                    else -> byteArrayOf(20)
                }
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertEquals(EnqueueResult.Added, repo.enqueue(102, 1, "empty-page"))
        runCurrent()

        assertEquals(listOf("102-1.jpg", "102-2.jpg"), downloads)
        assertArrayEquals(byteArrayOf(10), repo.pageFile(102, 1)?.readBytes())
        assertFalse(File(tmp.root, "102/2.bin").exists())
        assertNull(repo.pageFile(102, 2))
        assertEquals(DownloadTask.STATUS_FAILED, repo.get(102)?.status)
        assertEquals(1, repo.get(102)?.completed)
        assertEquals(DownloadRepository.EMPTY_PAGE_ERROR, repo.get(102)?.error)
        assertEquals(DownloadTask.STATUS_FAILED, readMetaFile(102).status)

        emptyPage2.set(false)
        downloads.clear()
        assertEquals(EnqueueResult.Added, repo.enqueue(102, 1, "empty-page"))
        runCurrent()

        assertEquals(listOf("102-2.jpg"), downloads)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(102)?.status)
        assertEquals(2, repo.get(102)?.completed)
        assertNull(repo.get(102)?.error)
        assertArrayEquals(byteArrayOf(10), repo.pageFile(102, 1)?.readBytes())
        assertArrayEquals(byteArrayOf(20), repo.pageFile(102, 2)?.readBytes())
    }

    @Test
    fun `invalid manifests with empty duplicate non-contiguous negative or blank entries fail safely`() = runTest {
        val cases = listOf(
            ComicRead(id = 1, totalPage = 0, images = emptyList()) to DownloadRepository.EMPTY_MANIFEST_ERROR,
            ComicRead(id = 2, totalPage = 3, images = emptyList()) to DownloadRepository.EMPTY_MANIFEST_ERROR,
            ComicRead(id = 3, totalPage = 2, images = listOf(PageImage(1, "a.jpg"), PageImage(1, "b.jpg"))) to DownloadRepository.INVALID_MANIFEST_ERROR,
            ComicRead(id = 4, totalPage = 0, images = listOf(PageImage(1, "a.jpg"), PageImage(1, "b.jpg"))) to DownloadRepository.INVALID_MANIFEST_ERROR,
            ComicRead(id = 5, totalPage = 0, images = listOf(PageImage(1, "a.jpg"), PageImage(3, "c.jpg"))) to DownloadRepository.INCOMPLETE_ERROR,
            ComicRead(id = 6, totalPage = 2, images = listOf(PageImage(0, "a.jpg"), PageImage(1, "b.jpg"))) to DownloadRepository.INVALID_MANIFEST_ERROR,
            ComicRead(id = 7, totalPage = 3, images = listOf(PageImage(1, "a.jpg"), PageImage(2, "b.jpg"))) to DownloadRepository.INCOMPLETE_ERROR,
            ComicRead(id = 8, totalPage = 2, images = listOf(PageImage(1, "a.jpg"), PageImage(2, "   "))) to DownloadRepository.INVALID_MANIFEST_ERROR,
            ComicRead(id = 9, totalPage = -1, images = listOf(PageImage(1, "a.jpg"))) to DownloadRepository.INVALID_MANIFEST_ERROR,
            ComicRead(id = 10, totalPage = Int.MAX_VALUE, images = listOf(PageImage(1, "a.jpg"))) to DownloadRepository.INCOMPLETE_ERROR,
        )
        val downloadCalls = AtomicInteger(0)
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = { cid -> cases[cid.toInt() - 1].first },
            downloadBytes = {
                downloadCalls.incrementAndGet()
                byteArrayOf(1)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        cases.forEachIndexed { idx, (_, expectedError) ->
            val cid = (idx + 1).toLong()
            assertEquals(EnqueueResult.Added, repo.enqueue(cid, 1, "bad-$cid"))
            runCurrent()
            val task = repo.get(cid)
            assertEquals("cid=$cid status", DownloadTask.STATUS_FAILED, task?.status)
            assertEquals("cid=$cid error", expectedError, task?.error)
            assertEquals("cid=$cid meta", DownloadTask.STATUS_FAILED, readMetaFile(cid).status)
        }
        assertEquals(0, downloadCalls.get())
    }

    @Test
    fun `invalid manifest respects pause ownership while comicRead is in flight`() = runTest {
        val gate = CompletableDeferred<ComicRead>()
        val started = CompletableDeferred<Unit>()
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = {
                started.complete(Unit)
                gate.await()
            },
            downloadBytes = { byteArrayOf(1) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertEquals(EnqueueResult.Added, repo.enqueue(109, 1, "race"))
        runCurrent()
        started.await()

        assertTrue(repo.pause(109).isSuccess)
        gate.complete(ComicRead(id = 109, totalPage = 3, images = emptyList()))
        runCurrent()

        assertEquals(DownloadTask.STATUS_PAUSED, repo.get(109)?.status)
        assertNull(repo.get(109)?.error)
    }

    @Test
    fun `omitted totalPage out-of-order contiguous and lagging totalPage manifests succeed when files valid`() = runTest {
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = { cid ->
                when (cid) {
                    201L -> ComicRead(
                        id = cid,
                        totalPage = 0,
                        images = listOf(PageImage(1, "00001.jpg"), PageImage(2, "00002.jpg")),
                    )
                    202L -> ComicRead(
                        id = cid,
                        totalPage = 2,
                        images = listOf(PageImage(2, "00002.jpg"), PageImage(1, "00001.jpg")),
                    )
                    else -> ComicRead(
                        id = cid,
                        totalPage = 2,
                        images = listOf(
                            PageImage(1, "00001.jpg"),
                            PageImage(2, "00002.jpg"),
                            PageImage(3, "00003.jpg"),
                        ),
                    )
                }
            },
            downloadBytes = { byteArrayOf(7) },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertEquals(EnqueueResult.Added, repo.enqueue(201, 1, "omitted-total"))
        assertEquals(EnqueueResult.Added, repo.enqueue(202, 1, "out-of-order"))
        assertEquals(EnqueueResult.Added, repo.enqueue(203, 1, "lagging-total"))
        runCurrent()

        assertEquals(DownloadTask.STATUS_DONE, repo.get(201)?.status)
        assertEquals(2, repo.get(201)?.totalPages)
        assertEquals(2, repo.get(201)?.completed)

        assertEquals(DownloadTask.STATUS_DONE, repo.get(202)?.status)
        assertEquals(2, repo.get(202)?.totalPages)
        assertEquals(listOf("00001", "00002"), repo.get(202)?.keys)

        assertEquals(DownloadTask.STATUS_DONE, repo.get(203)?.status)
        assertEquals(3, repo.get(203)?.totalPages)
        assertEquals(3, repo.get(203)?.completed)
    }

    @Test
    fun `pre-DONE verification refuses done when a page vanishes or truncates before final persist`() = runTest {
        val downloads = mutableListOf<String>()
        var corruptOnce = true
        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { url ->
                downloads += url
                if (url.endsWith("2.jpg") && corruptOnce) {
                    corruptOnce = false
                    // Simulate page 1 becoming 0 bytes before final DONE check
                    File(tmp.root, "301/1.bin").writeBytes(ByteArray(0))
                }
                byteArrayOf(if (url.endsWith("1.jpg")) 11 else 22)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
        )

        assertEquals(EnqueueResult.Added, repo.enqueue(301, 1, "vanish"))
        runCurrent()

        assertEquals(DownloadTask.STATUS_FAILED, repo.get(301)?.status)
        assertEquals(1, repo.get(301)?.completed)
        assertEquals(DownloadRepository.INCOMPLETE_ERROR, repo.get(301)?.error)
        assertEquals(DownloadTask.STATUS_FAILED, readMetaFile(301).status)
        assertArrayEquals(byteArrayOf(22), repo.pageFile(301, 2)?.readBytes())

        downloads.clear()
        assertEquals(EnqueueResult.Added, repo.enqueue(301, 1, "vanish"))
        runCurrent()

        assertEquals(listOf("301-1.jpg"), downloads)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(301)?.status)
        assertEquals(2, repo.get(301)?.completed)
    }

    @Test
    fun `historical done tasks are not scanned on cold start and are repaired on demand`() = runTest {
        val writeCounts = mutableMapOf<Long, Int>()
        val downloaded = mutableListOf<String>()
        val failRepairMeta = AtomicBoolean(false)

        // 401: intact done task
        writeMetaFile(
            DownloadTask(cid = 401, albumId = 1, title = "intact", totalPages = 2, completed = 2, status = DownloadTask.STATUS_DONE, updatedAt = 400L),
        )
        File(tmp.root, "401/1.bin").writeBytes(byteArrayOf(1))
        File(tmp.root, "401/2.bin").writeBytes(byteArrayOf(2))

        // 402: corrupted done task missing page 2
        writeMetaFile(
            DownloadTask(cid = 402, albumId = 1, title = "missing-p2", totalPages = 2, completed = 2, status = DownloadTask.STATUS_DONE, updatedAt = 300L),
        )
        File(tmp.root, "402/1.bin").writeBytes(byteArrayOf(10))

        // 403: corrupted done task with 0-byte page 2, repaired via enqueue
        writeMetaFile(
            DownloadTask(cid = 403, albumId = 1, title = "zero-p2", totalPages = 2, completed = 2, status = DownloadTask.STATUS_DONE, updatedAt = 200L),
        )
        File(tmp.root, "403/1.bin").writeBytes(byteArrayOf(30))
        File(tmp.root, "403/2.bin").writeBytes(ByteArray(0))

        // 404: corrupted done task with totalPages=0
        writeMetaFile(
            DownloadTask(cid = 404, albumId = 1, title = "zero-total", totalPages = 0, completed = 0, status = DownloadTask.STATUS_DONE, updatedAt = 100L),
        )

        val repo = DownloadRepository(
            root = tmp.root,
            scope = backgroundScope,
            comicRead = ::twoPageComic,
            downloadBytes = { url ->
                downloaded += url
                byteArrayOf(99)
            },
            ioDispatcher = StandardTestDispatcher(testScheduler),
            writeMetaFile = { file, content ->
                val cid = file.parentFile?.name?.toLongOrNull() ?: -1L
                if (failRepairMeta.get() && cid == 404L) {
                    throw IOException("meta write failed")
                }
                writeCounts[cid] = (writeCounts[cid] ?: 0) + 1
                com.jmreader.core.AtomicFile.writeText(file, content)
            },
        )

        // Cold start must NOT scan/rewrite historical done tasks
        repo.awaitReady()
        assertTrue(writeCounts.isEmpty())
        assertEquals(DownloadTask.STATUS_DONE, repo.get(401)?.status)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(402)?.status)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(403)?.status)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(404)?.status)

        // On-demand verify on intact task does not rewrite meta.json
        val intact = repo.verifyCompleted(401).getOrThrow()
        assertEquals(DownloadTask.STATUS_DONE, intact?.status)
        assertNull(writeCounts[401])

        // On-demand verify on missing-page task downgrades to FAILED preserving page 1
        val repaired = repo.verifyCompleted(402).getOrThrow()
        assertEquals(DownloadTask.STATUS_FAILED, repaired?.status)
        assertEquals(1, repaired?.completed)
        assertEquals(DownloadRepository.INCOMPLETE_ERROR, repaired?.error)
        assertEquals(DownloadTask.STATUS_FAILED, readMetaFile(402).status)
        assertArrayEquals(byteArrayOf(10), repo.pageFile(402, 1)?.readBytes())

        // Retry via resume downloads only missing page 2
        assertTrue(repo.resume(402).isSuccess)
        runCurrent()
        assertEquals(listOf("402-2.jpg"), downloaded)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(402)?.status)
        assertArrayEquals(byteArrayOf(10), repo.pageFile(402, 1)?.readBytes())
        assertArrayEquals(byteArrayOf(99), repo.pageFile(402, 2)?.readBytes())

        // Direct enqueue on corrupted done task 403 repairs and downloads only page 2
        downloaded.clear()
        assertEquals(EnqueueResult.Added, repo.enqueue(403, 1, "zero-p2"))
        runCurrent()
        assertEquals(listOf("403-2.jpg"), downloaded)
        assertEquals(DownloadTask.STATUS_DONE, repo.get(403)?.status)
        assertArrayEquals(byteArrayOf(30), repo.pageFile(403, 1)?.readBytes())
        assertArrayEquals(byteArrayOf(99), repo.pageFile(403, 2)?.readBytes())

        // On-demand verify with unwritable meta returns failure and still downgrades memory state
        failRepairMeta.set(true)
        assertTrue(repo.verifyCompleted(404).isFailure)
        assertEquals(DownloadTask.STATUS_FAILED, repo.get(404)?.status)
        assertNotNull(repo.get(404)?.error)
    }

    private fun writeMetaFile(task: DownloadTask) {
        val dir = File(tmp.root, task.cid.toString()).apply { mkdirs() }
        File(dir, "meta.json").writeText(json.encodeToString(DownloadTask.serializer(), task))
    }

    private fun readMetaFile(cid: Long): DownloadTask =
        json.decodeFromString(DownloadTask.serializer(), File(tmp.root, "$cid/meta.json").readText())

    private fun countScan(scans: AtomicInteger): Array<File> {
        scans.incrementAndGet()
        return tmp.root.listFiles() ?: emptyArray()
    }

    private fun comic(cid: Long) = ComicRead(
        id = cid,
        totalPage = 1,
        images = listOf(PageImage(1, "$cid.jpg")),
    )

    private fun twoPageComic(cid: Long) = ComicRead(
        id = cid,
        totalPage = 2,
        images = listOf(
            PageImage(1, "$cid-1.jpg"),
            PageImage(2, "$cid-2.jpg"),
        ),
    )

    @Test fun changedRemoteKeyRequiresReplacementButHostChangeDoesNot() = runTest {
        val old = DownloadTask(810, 81, "1", 2, completed = 2, keys = listOf("keep","old"),
            status = DownloadTask.STATUS_PAUSED, albumTitle = "Book", chapterOrder = 1)
        writeMetaFile(old)
        for (page in 1..2) File(tmp.root, "810/$page.bin").writeBytes(byteArrayOf(1))
        val calls = mutableListOf<String>()
        val repo = DownloadRepository(tmp.root, backgroundScope, { ComicRead(
            id = 811, totalPage = 2, images = listOf(PageImage(1, "https://other.org/keep.jpg?ts=2"),
                PageImage(2, "https://other.org/new.jpg"))
        ) }, { calls.add(it); byteArrayOf(2) }, StandardTestDispatcher(testScheduler))
        repo.resume(810).getOrThrow()
        runCurrent()
        assertEquals(listOf("https://other.org/new.jpg"), calls)
        assertEquals(811L, repo.localComicRead(810)?.id)
        assertEquals(1, repo.get(810)?.chapterOrder)
        assertEquals("Book", repo.get(810)?.albumTitle)
        assertNull(repo.readablePage(810, 2, "https://other.org/old.jpg"))
        assertEquals(2, repo.readablePage(810, 2, "https://other.org/new.jpg")?.readBytes()?.single()?.toInt())
    }

    @Test fun cleanupRemainsRetryableAfterMetadataLossAndRestart() = runTest {
        val folder = File(tmp.root,"851").apply { mkdirs() }
        File(folder, "1.bin").writeBytes(byteArrayOf(1))
        val broken = DownloadRepository(tmp.root, backgroundScope, ::comic, { byteArrayOf(1) },
            StandardTestDispatcher(testScheduler), deleteDir = { false })
        assertTrue(broken.delete(851).isFailure)
        val repo = DownloadRepository(tmp.root, backgroundScope, ::comic, { byteArrayOf(1) },
            StandardTestDispatcher(testScheduler))
        repo.awaitReady()
        assertEquals(setOf(851L),repo.state.value.cleanup)
        assertTrue(repo.enqueue(851, 82, "1") is EnqueueResult.Failed)
        assertTrue(repo.delete(851).isSuccess)
        assertTrue(repo.state.value.cleanup.isEmpty())
    }
}
