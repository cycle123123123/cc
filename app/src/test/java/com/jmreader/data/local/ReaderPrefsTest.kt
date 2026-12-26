package com.jmreader.data.local

import java.io.IOException

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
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

    @Test
    fun `rapid page flips coalesce into single edit apply write`() = runTest {
        val storage = FakeReaderPrefsStorage()
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        repeat(20) { page ->
            prefs.saveProgress(101L, page)
        }

        // 内存立即可见最新页码，落盘尚未发生
        assertEquals(19, prefs.progress(101L))
        assertEquals(mapOf("101" to 19), prefs.exportProgress())
        advanceTimeBy(649L)
        runCurrent()
        assertEquals(0, storage.applyCalls)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, storage.applyCalls)
        assertEquals(19, storage.data["progress_101"])
    }

    @Test
    fun `continuous flips coalesce per window and retain final page`() = runTest {
        val storage = FakeReaderPrefsStorage()
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        // 每 300ms 翻一页，共 6 页（t = 0, 300, 600, 900, 1200, 1500）
        for (i in 0..5) {
            prefs.saveProgress(101L, i)
            if (i < 5) advanceTimeBy(300L)
        }
        runCurrent()
        assertTrue("expected coalesced writes < 6, was ${storage.applyCalls}", storage.applyCalls in 1..3)

        advanceTimeBy(700L)
        runCurrent()
        assertEquals(5, storage.data["progress_101"])
        assertEquals(5, prefs.progress(101L))
    }

    @Test
    fun `flush commits immediately without waiting for debounce and duplicate flush is noop`() = runTest {
        val storage = FakeReaderPrefsStorage()
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.saveProgress(101L, 7)
        advanceTimeBy(50L)
        runCurrent()
        assertEquals(0, storage.applyCalls)

        prefs.flush()
        runCurrent()
        assertEquals(1, storage.applyCalls)
        assertEquals(7, storage.data["progress_101"])

        prefs.flush()
        runCurrent()
        assertEquals(1, storage.applyCalls)
    }

    @Test
    fun `chapter switch flushes old cid before new cid and isolates progress`() = runTest {
        val storage = FakeReaderPrefsStorage()
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        // 旧话快速回翻后末页为 3
        prefs.saveProgress(100L, 10)
        prefs.saveProgress(100L, 3)
        prefs.flush()
        runCurrent()

        // 新话翻页并回翻到 2
        prefs.saveProgress(200L, 8)
        prefs.saveProgress(200L, 2)
        prefs.flush()
        runCurrent()

        assertEquals(listOf("apply:{100=3}", "apply:{200=2}"), storage.events)
        assertEquals(3, prefs.progress(100L))
        assertEquals(2, prefs.progress(200L))
        assertEquals(3, storage.data["progress_100"])
        assertEquals(2, storage.data["progress_200"])
    }

    @Test
    fun `late stale in-flight snapshot does not overwrite newer page after flush`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val storage = FakeReaderPrefsStorage()
        var blockFirst = true
        val dispatcher = StandardTestDispatcher(testScheduler)
        val writerScope = TestScope(dispatcher)
        val prefs = ReaderPrefs(storage, writerScope, debounceMs = 650L)

        storage.onApply = {
            if (blockFirst) {
                blockFirst = false
                started.complete(Unit)
                gate.await()
            }
        }

        // 先触发 page 9 在途写入（阻塞于 gate）
        prefs.saveProgress(101L, 9)
        prefs.flush()
        runCurrent()
        started.await()

        // 在途期间快速回翻到 page 2 并再次 flush
        prefs.saveProgress(101L, 2)
        prefs.flush()
        assertEquals(2, prefs.progress(101L))
        assertEquals(mapOf("101" to 2), prefs.exportProgress())

        // 放行旧快照写入
        gate.complete(Unit)
        prefs.awaitPending()
        runCurrent()

        assertEquals(2, storage.data["progress_101"])
        assertEquals(2, prefs.progress(101L))
        assertEquals(2, storage.applyCalls)
    }

    @Test
    fun `restoreProgress clears pending writes and exports restored data immediately`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val storage = FakeReaderPrefsStorage(
            initial = mutableMapOf("progress_100" to 12, "bookmarks_100" to "1,5,9"),
        )
        storage.onRestore = { gate.await() }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.saveProgress(100L, 15)
        prefs.restoreProgress(progress = mapOf("200" to 4, "bad" to 9), bookmarks = mapOf("200" to 1))
        runCurrent()

        // 恢复尚未落盘时，读取与导出都应立即看到恢复结果且不复活 100
        assertEquals(0, prefs.progress(100L))
        assertEquals(4, prefs.progress(200L))
        assertNull(prefs.bookmark(100L))
        assertEquals(1, prefs.bookmark(200L))
        assertEquals(mapOf("200" to 4), prefs.exportProgress())
        assertEquals(mapOf("200" to 1), prefs.exportBookmarks())

        gate.complete(Unit)
        advanceTimeBy(1000L)
        runCurrent()

        assertEquals(1, storage.restoreCalls)
        assertEquals(0, storage.applyCalls)
        assertNull(storage.data["progress_100"])
        assertNull(storage.data["bookmarks_100"])
        assertEquals(4, storage.data["progress_200"])
        assertEquals(1, storage.data["bookmark_200"])
    }

    @Test
    fun `restoreProgress during in-flight save wins and never resurrects stale progress`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val storage = FakeReaderPrefsStorage()
        storage.onApply = {
            started.complete(Unit)
            gate.await()
        }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.saveProgress(100L, 12)
        prefs.flush()
        runCurrent()
        started.await()

        prefs.restoreProgress(progress = mapOf("200" to 6), bookmarks = emptyMap())
        assertEquals(0, prefs.progress(100L))
        assertEquals(mapOf("200" to 6), prefs.exportProgress())

        gate.complete(Unit)
        prefs.awaitPending()
        runCurrent()

        assertEquals(1, storage.restoreCalls)
        assertNull(storage.data["progress_100"])
        assertEquals(6, storage.data["progress_200"])
    }

    @Test
    fun `saveProgress after restoreProgress keeps restored entries and writes new progress`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val storage = FakeReaderPrefsStorage(initial = mutableMapOf("progress_999" to 3))
        storage.onRestore = {
            started.complete(Unit)
            gate.await()
        }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.restoreProgress(progress = mapOf("200" to 4), bookmarks = mapOf("200" to 2))
        runCurrent()
        started.await()

        prefs.saveProgress(100L, 7)
        assertEquals(mapOf("200" to 4, "100" to 7), prefs.exportProgress())

        gate.complete(Unit)
        prefs.flush()
        prefs.awaitPending()
        runCurrent()

        assertNull(storage.data["progress_999"])
        assertEquals(4, storage.data["progress_200"])
        assertEquals(2, storage.data["bookmark_200"])
        assertEquals(7, storage.data["progress_100"])
        assertEquals(listOf("restore:{200=4}", "apply:{100=7}"), storage.events)
    }

    @Test
    fun `legacy bookmark read export and removal stay compatible`() = runTest {
        val storage = FakeReaderPrefsStorage(
            initial = mutableMapOf("bookmarks_100" to "1, 4, bad, 9", "bookmark_200" to 3, "bookmarks_200" to "7"),
        )
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        assertEquals(9, prefs.bookmark(100L))
        assertEquals(3, prefs.bookmark(200L))
        assertEquals(mapOf("100" to 9, "200" to 3), prefs.exportBookmarks())

        prefs.saveBookmark(100L, null)
        assertNull(prefs.bookmark(100L))
        assertEquals(mapOf("200" to 3), prefs.exportBookmarks())

        runCurrent()
        assertNull(storage.data["bookmark_100"])
        assertNull(storage.data["bookmarks_100"])
        assertEquals(3, storage.data["bookmark_200"])
    }

    @Test
    fun `cancelling writer scope cancels pending debounce without crashing`() = runTest {
        val storage = FakeReaderPrefsStorage()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val prefs = ReaderPrefs(storage, scope, debounceMs = 650L)

        prefs.saveProgress(101L, 4)
        scope.cancel()
        advanceTimeBy(1000L)
        runCurrent()

        assertEquals(0, storage.applyCalls)
        assertEquals(4, prefs.progress(101L))
    }

    @Test
    fun `progress and bookmark saved before flush merge into single edit apply`() = runTest {
        val storage = FakeReaderPrefsStorage()
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.saveProgress(101L, 6)
        prefs.saveBookmark(101L, 6)
        runCurrent()

        assertEquals(1, storage.applyCalls)
        assertEquals(6, storage.data["progress_101"])
        assertEquals(6, storage.data["bookmark_101"])
    }

    @Test
    fun `drainLoop normal exit handoff does not wipe new writer ownership`() = runTest {
        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        var applyCount = 0
        var activeApplies = 0
        var maxConcurrentApplies = 0
        val storage = FakeReaderPrefsStorage()
        storage.onApply = {
            activeApplies++
            maxConcurrentApplies = maxOf(maxConcurrentApplies, activeApplies)
            try {
                when (++applyCount) {
                    1 -> gate1.await()
                    2 -> gate2.await()
                }
            } finally {
                activeApplies--
            }
        }
        val directDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        }
        val directScope = CoroutineScope(SupervisorJob() + directDispatcher)
        try {
            val prefs = ReaderPrefs(storage, directScope, debounceMs = 0L)

            // writer #1 阻塞于 gate1（debounceMs=0 会同步触发 writer #1）
            prefs.saveProgress(101L, 1)
            assertEquals(1, activeApplies)

            // 入队 rev=2 > flushUpToRevision=1，使 writer #1 正常退出分支内重入启动 writer #2（阻塞于 gate2）
            prefs.saveProgress(101L, 2)
            gate1.complete(Unit)
            assertEquals(1, activeApplies)

            // 若旧 finally 误清 writerActive/writerJob，此处会启动并发 writer #3
            prefs.saveProgress(101L, 3)
            prefs.flush()
            assertEquals(1, maxConcurrentApplies)

            gate2.complete(Unit)
            prefs.awaitPending()
            assertEquals(1, maxConcurrentApplies)
            assertEquals(3, storage.data["progress_101"])
            assertEquals(3, applyCount)
        } finally {
            directScope.cancel()
        }
    }

    @Test
    fun `cancellation preserves unpersisted changes and immediately drains newer flush`() = runTest {
        var failNext = true
        val storage = FakeReaderPrefsStorage()
        storage.onApply = {
            if (failNext) {
                failNext = false
                throw CancellationException("transient cancel")
            }
        }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.saveProgress(101L, 9)
        prefs.saveBookmark(101L, 9)
        runCurrent()

        // 取消不得吞掉未落盘数据：内存读取/导出仍可见，再次 flush 正常提交
        assertEquals(0, storage.applyCalls)
        assertEquals(9, prefs.progress(101L))
        assertEquals(9, prefs.bookmark(101L))
        assertEquals(mapOf("101" to 9), prefs.exportProgress())
        assertEquals(mapOf("101" to 9), prefs.exportBookmarks())

        prefs.flush()
        runCurrent()
        assertEquals(1, storage.applyCalls)
        assertEquals(9, storage.data["progress_101"])
        assertEquals(9, storage.data["bookmark_101"])

        // 取消期间若已有更新的 restoreProgress，重启的 writer 立即执行
        val started = CompletableDeferred<Unit>()
        val cancelGate = CompletableDeferred<Unit>()
        var blockOnce = true
        storage.onApply = {
            if (blockOnce) {
                blockOnce = false
                started.complete(Unit)
                cancelGate.await()
                throw CancellationException("cancel old save")
            }
        }
        prefs.saveProgress(101L, 12)
        prefs.flush()
        runCurrent()
        started.await()

        prefs.restoreProgress(progress = mapOf("200" to 5), bookmarks = mapOf("200" to 2))
        cancelGate.complete(Unit)
        prefs.awaitPending()
        runCurrent()

        assertEquals(1, storage.restoreCalls)
        assertNull(storage.data["progress_101"])
        assertEquals(5, storage.data["progress_200"])
        assertEquals(2, storage.data["bookmark_200"])
    }

    @Test
    fun `cancellation during restore keeps restored state visible and persists on retry`() = runTest {
        var failRestore = true
        val storage = FakeReaderPrefsStorage(initial = mutableMapOf("progress_100" to 8))
        storage.onRestore = {
            if (failRestore) {
                failRestore = false
                throw CancellationException("restore cancelled")
            }
        }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.restoreProgress(progress = mapOf("300" to 4), bookmarks = mapOf("300" to 1))
        runCurrent()

        assertEquals(0, storage.restoreCalls)
        assertEquals(0, prefs.progress(100L))
        assertEquals(4, prefs.progress(300L))
        assertEquals(mapOf("300" to 4), prefs.exportProgress())

        // 取消期间新增的 debounced 进度会在防抖触发时先落盘 restore 再写新进度
        prefs.saveProgress(301L, 6)
        advanceTimeBy(650L)
        runCurrent()

        assertEquals(1, storage.restoreCalls)
        assertEquals(1, storage.applyCalls)
        assertNull(storage.data["progress_100"])
        assertEquals(4, storage.data["progress_300"])
        assertEquals(1, storage.data["bookmark_300"])
        assertEquals(6, storage.data["progress_301"])
    }

    @Test
    fun `async flush overwritten by newer save on same cid keeps latest and preserves other flushed cid`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var blockFirst = true
        val storage = FakeReaderPrefsStorage()
        storage.onApply = {
            if (blockFirst) {
                blockFirst = false
                started.complete(Unit)
                gate.await()
            }
        }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.saveProgress(100L, 1)
        prefs.flush()
        runCurrent()
        started.await()

        // 在途期间 flush 了 200 和 300，然后 200 被新 save 覆盖（未再 flush）
        prefs.saveProgress(200L, 5)
        prefs.saveProgress(300L, 8)
        prefs.flush()
        prefs.saveProgress(200L, 6)

        gate.complete(Unit)
        prefs.awaitPending()
        runCurrent()

        // 观察行为：300 立即提交；200 因 revision > flushUpToRevision 延后到 debounce，但内存中始终是 6
        assertEquals(8, storage.data["progress_300"])
        assertNull(storage.data["progress_200"])
        assertEquals(6, prefs.progress(200L))

        advanceTimeBy(650L)
        runCurrent()
        assertEquals(6, storage.data["progress_200"])
    }

    @Test
    fun `ordinary IOException on progress and bookmark retains batch and retries on next flush without spinning`() = runTest {
        var failRemaining = 1
        var attempts = 0
        val storage = FakeReaderPrefsStorage()
        storage.onApply = {
            attempts++
            if (failRemaining > 0) {
                failRemaining--
                throw IOException("disk full")
            }
        }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.saveProgress(101L, 9)
        prefs.saveBookmark(101L, 4)
        runCurrent()

        // Fails once, does not escape launch, does not spin, keeps memory readable
        assertEquals(1, attempts)
        assertEquals(0, storage.applyCalls)
        assertEquals(9, prefs.progress(101L))
        assertEquals(4, prefs.bookmark(101L))
        assertEquals(mapOf("101" to 9), prefs.exportProgress())
        assertEquals(mapOf("101" to 4), prefs.exportBookmarks())

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, attempts)

        // Next flush retries and persists both progress and bookmark
        prefs.flush()
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, storage.applyCalls)
        assertEquals(9, storage.data["progress_101"])
        assertEquals(4, storage.data["bookmark_101"])
    }

    @Test
    fun `ordinary IOException on restore retains barrier and retries on next flush or later save`() = runTest {
        var failRestore = true
        var restoreAttempts = 0
        val storage = FakeReaderPrefsStorage(initial = mutableMapOf("progress_100" to 8, "bookmark_100" to 2))
        storage.onRestore = {
            restoreAttempts++
            if (failRestore) {
                failRestore = false
                throw IOException("restore io failed")
            }
        }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.restoreProgress(progress = mapOf("300" to 4), bookmarks = mapOf("300" to 1))
        runCurrent()

        assertEquals(1, restoreAttempts)
        assertEquals(0, storage.restoreCalls)
        assertEquals(0, prefs.progress(100L))
        assertEquals(4, prefs.progress(300L))
        assertEquals(1, prefs.bookmark(300L))

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, restoreAttempts)

        // Subsequent save retries restore barrier BEFORE applying new progress
        prefs.saveProgress(301L, 6)
        advanceTimeBy(650L)
        runCurrent()
        assertEquals(2, restoreAttempts)
        assertEquals(1, storage.restoreCalls)
        assertEquals(1, storage.applyCalls)
        assertEquals(listOf("restore:{300=4}", "apply:{301=6}"), storage.events)
        assertNull(storage.data["progress_100"])
        assertNull(storage.data["bookmark_100"])
        assertEquals(4, storage.data["progress_300"])
        assertEquals(1, storage.data["bookmark_300"])
        assertEquals(6, storage.data["progress_301"])
    }

    @Test
    fun `ordinary IOException on old save does not overwrite newer revision or restore barrier`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var failFirst = true
        val storage = FakeReaderPrefsStorage()
        storage.onApply = {
            if (failFirst) {
                failFirst = false
                started.complete(Unit)
                gate.await()
                throw IOException("stale apply failed")
            }
        }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.saveProgress(101L, 5)
        prefs.flush()
        runCurrent()
        started.await()

        // Newer revision on same cid (undue) arrives while old batch is in flight
        prefs.saveProgress(101L, 12)
        gate.complete(Unit)
        runCurrent()

        assertEquals(12, prefs.progress(101L))
        assertEquals(0, storage.applyCalls)

        advanceTimeBy(650L)
        runCurrent()
        assertEquals(1, storage.applyCalls)
        assertEquals(12, storage.data["progress_101"])

        // Now test IOException interleaved with CancellationException and newer restore barrier
        val restoreStarted = CompletableDeferred<Unit>()
        val restoreGate = CompletableDeferred<Unit>()
        var attempt = 0
        storage.onApply = {
            when (++attempt) {
                1 -> {
                    restoreStarted.complete(Unit)
                    restoreGate.await()
                    throw IOException("io during restore")
                }
            }
        }
        var cancelOnce = true
        storage.onRestore = {
            if (cancelOnce) {
                cancelOnce = false
                throw CancellationException("cancel restore once")
            }
        }

        prefs.saveProgress(101L, 99)
        prefs.flush()
        runCurrent()
        restoreStarted.await()

        prefs.restoreProgress(progress = mapOf("500" to 3), bookmarks = mapOf("500" to 2))
        restoreGate.complete(Unit)
        prefs.awaitPending()
        runCurrent()

        // Restore barrier ran immediately after IOException, was cancelled once, and stayed retained
        assertEquals(0, storage.restoreCalls)
        assertEquals(0, prefs.progress(101L))
        assertEquals(3, prefs.progress(500L))
        assertEquals(2, prefs.bookmark(500L))

        // Next flush finishes the retained restore without resurrecting 101=99
        prefs.flush()
        runCurrent()
        assertEquals(1, storage.restoreCalls)
        assertNull(storage.data["progress_101"])
        assertEquals(3, storage.data["progress_500"])
        assertEquals(2, storage.data["bookmark_500"])
    }

    @Test
    fun `ordinary IOException on restore followed by in-flight bookmark preserves barrier ordering`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var failOnce = true
        var restoreAttempts = 0
        val storage = FakeReaderPrefsStorage(initial = mutableMapOf("progress_99" to 1))
        storage.onRestore = {
            restoreAttempts++
            if (failOnce) {
                failOnce = false
                started.complete(Unit)
                gate.await()
                throw IOException("restore failed")
            }
        }
        val prefs = ReaderPrefs(storage, backgroundScope, debounceMs = 650L)

        prefs.restoreProgress(progress = mapOf("400" to 2), bookmarks = emptyMap())
        runCurrent()
        started.await()

        prefs.saveBookmark(400L, 1)
        gate.complete(Unit)
        runCurrent()

        // No spin after IOException; bookmark must NOT bypass failed restore
        assertEquals(1, restoreAttempts)
        assertEquals(0, storage.restoreCalls)
        assertEquals(0, storage.applyCalls)
        assertEquals(2, prefs.progress(400L))
        assertEquals(1, prefs.bookmark(400L))

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, restoreAttempts)

        // Next flush applies restore first, then bookmark
        prefs.flush()
        runCurrent()
        assertEquals(2, restoreAttempts)
        assertEquals(1, storage.restoreCalls)
        assertEquals(1, storage.applyCalls)
        assertEquals(listOf("restore:{400=2}", "apply:{}|{400=1}"), storage.events)
        assertNull(storage.data["progress_99"])
        assertEquals(2, storage.data["progress_400"])
        assertEquals(1, storage.data["bookmark_400"])
    }
}

private class FakeReaderPrefsStorage(
    initial: MutableMap<String, Any?> = mutableMapOf(),
) : ReaderPrefsStorage {
    val data: MutableMap<String, Any?> = initial
    val events = mutableListOf<String>()
    var applyCalls = 0
    var restoreCalls = 0
    var onApply: (suspend () -> Unit)? = null
    var onRestore: (suspend () -> Unit)? = null

    override fun getFloat(key: String, default: Float): Float = (data[key] as? Float) ?: default
    override fun getBoolean(key: String, default: Boolean): Boolean = (data[key] as? Boolean) ?: default
    override fun getString(key: String, default: String?): String? = (data[key] as? String) ?: default
    override fun getInt(key: String, default: Int): Int = (data[key] as? Int) ?: default
    override fun contains(key: String): Boolean = data.containsKey(key)
    override fun getAll(): Map<String, Any?> = data.toMap()

    override fun putFloat(key: String, value: Float) {
        data[key] = value
    }

    override fun putBoolean(key: String, value: Boolean) {
        data[key] = value
    }

    override fun putString(key: String, value: String) {
        data[key] = value
    }

    override suspend fun applyChanges(progress: Map<Long, Int>, bookmarks: Map<Long, Int?>) {
        onApply?.invoke()
        applyCalls++
        progress.forEach { (cid, page) -> data["progress_$cid"] = page }
        bookmarks.forEach { (cid, page) ->
            if (page == null) data.remove("bookmark_$cid") else data["bookmark_$cid"] = page
            data.remove("bookmarks_$cid")
        }
        if (bookmarks.isEmpty()) {
            events.add("apply:$progress")
        } else {
            events.add("apply:$progress|$bookmarks")
        }
    }

    override suspend fun restoreProgressAndBookmarks(progress: Map<String, Int>, bookmarks: Map<String, Int>) {
        onRestore?.invoke()
        restoreCalls++
        val keysToRemove = data.keys.filter {
            it.startsWith("progress_") || it.startsWith("bookmark_") || it.startsWith("bookmarks_")
        }
        keysToRemove.forEach { data.remove(it) }
        progress.forEach { (cid, page) -> data["progress_$cid"] = page }
        bookmarks.forEach { (cid, page) -> data["bookmark_$cid"] = page }
        events.add("restore:$progress")
    }
}
