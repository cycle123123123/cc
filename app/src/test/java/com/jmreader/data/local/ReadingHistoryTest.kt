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
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReadingHistoryTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(LastRead.serializer())

    @Test
    fun `rapid page flips coalesce into single write merging last and history`() = runTest {
        var now = 1_000L
        val storage = FakeHistoryStorage()
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        repeat(20) { page ->
            history.save(albumId = 1L, cid = 100L, title = "第一話", page = page)
        }

        // 内存立即可见最新进度，供首页继续阅读与备份快照使用
        assertEquals(19, history.last.value?.page)
        assertEquals(19, history.history.value.first().page)
        assertEquals(19, history.snapshot().first().page)

        advanceTimeBy(649L)
        runCurrent()
        assertEquals(0, storage.writeCalls)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, storage.writeCalls)
        assertEquals(0, storage.historyOnlyCalls)
        assertEquals(19, decodeLast(storage.lastJson)?.page)
        assertEquals(listOf(19), decodeHistory(storage.historyJson).map { it.page })
    }

    @Test
    fun `continuous flips write periodically per coalesce window and keep final page`() = runTest {
        var now = 1_000L
        val storage = FakeHistoryStorage()
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        for (page in 0..5) {
            history.save(1L, 100L, "第一話", page)
            if (page < 5) advanceTimeBy(300L)
        }
        runCurrent()
        assertTrue("expected coalesced writes < 6, was ${storage.writeCalls}", storage.writeCalls in 1..3)

        advanceTimeBy(700L)
        runCurrent()
        assertEquals(5, decodeLast(storage.lastJson)?.page)
        assertEquals(5, decodeHistory(storage.historyJson).first().page)
    }

    @Test
    fun `flush commits immediately without dropping last item`() = runTest {
        var now = 1_000L
        val storage = FakeHistoryStorage()
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "第一話", 8)
        advanceTimeBy(50L)
        runCurrent()
        assertEquals(0, storage.writeCalls)

        history.flush()
        runCurrent()
        assertEquals(1, storage.writeCalls)
        assertEquals(8, decodeLast(storage.lastJson)?.page)

        // 无脏数据时再次 flush 为空操作
        history.flush()
        runCurrent()
        assertEquals(1, storage.writeCalls)
    }

    @Test
    fun `chapter switch flushes old cid before new cid and keeps cid isolation`() = runTest {
        var now = 1_000L
        val storage = FakeHistoryStorage()
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "第一話", 12)
        history.save(1L, 100L, "第一話", 4)
        history.flush()
        runCurrent()

        history.save(1L, 200L, "第二話", 6)
        history.save(1L, 200L, "第二話", 1)
        history.flush()
        runCurrent()

        assertEquals(2, storage.written.size)
        val first = decodeLast(storage.written[0].first)
        val second = decodeLast(storage.written[1].first)
        assertEquals(100L, first?.cid)
        assertEquals(4, first?.page)
        assertEquals(200L, second?.cid)
        assertEquals(1, second?.page)
        assertEquals(1, history.history.value.size)
        assertEquals(200L, history.history.value.first().cid)
    }

    @Test
    fun `fast back-flip keeps final lower page over late in-flight snapshot`() = runTest {
        var now = 1_000L
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var blockFirst = true
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            if (blockFirst) {
                blockFirst = false
                started.complete(Unit)
                gate.await()
            }
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "第一話", 9)
        history.flush()
        runCurrent()
        started.await()

        // 在途期间快速回翻到第 2 页并 flush
        history.save(1L, 100L, "第一話", 2)
        history.flush()
        assertEquals(2, history.last.value?.page)

        gate.complete(Unit)
        history.awaitPending()
        runCurrent()

        assertEquals(2, decodeLast(storage.lastJson)?.page)
        assertEquals(2, decodeHistory(storage.historyJson).first().page)
        assertEquals(2, storage.writeCalls)
    }

    @Test
    fun `clear cancels pending save and does not resurrect cleared history`() = runTest {
        var now = 1_000L
        val storage = FakeHistoryStorage()
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "第一話", 5)
        history.clear()
        advanceTimeBy(1000L)
        runCurrent()

        assertNull(history.last.value)
        assertTrue(history.history.value.isEmpty())
        assertEquals(1, storage.writeCalls)
        assertNull(storage.lastJson)
        assertNull(storage.historyJson)
    }

    @Test
    fun `clear during in-flight save wins and removes both keys`() = runTest {
        var now = 1_000L
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            started.complete(Unit)
            gate.await()
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "第一話", 5)
        history.flush()
        runCurrent()
        started.await()

        history.clear()
        assertNull(history.last.value)
        assertTrue(history.history.value.isEmpty())

        gate.complete(Unit)
        history.awaitPending()
        runCurrent()

        assertNull(storage.lastJson)
        assertNull(storage.historyJson)
    }

    @Test
    fun `save immediately after clear preserves new save`() = runTest {
        var now = 1_000L
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            started.complete(Unit)
            gate.await()
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "舊", 9)
        history.flush()
        runCurrent()
        started.await()

        history.clear()
        history.save(2L, 200L, "新", 3)

        gate.complete(Unit)
        history.awaitPending()
        runCurrent()

        val last = decodeLast(storage.lastJson)
        val list = decodeHistory(storage.historyJson)
        assertEquals(2L, last?.albumId)
        assertEquals(3, last?.page)
        assertEquals(1, list.size)
        assertEquals(2L, list.first().albumId)
    }

    @Test
    fun `save after in-flight clear waits for debounce then persists new save`() = runTest {
        var now = 1_000L
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var blockFirst = true
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            if (blockFirst) {
                blockFirst = false
                started.complete(Unit)
                gate.await()
            }
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "舊", 9)
        history.clear()
        runCurrent()
        started.await()

        history.save(2L, 200L, "新", 3)
        gate.complete(Unit)
        history.awaitPending()
        runCurrent()

        // clear 已落盘
        assertNull(storage.lastJson)
        assertNull(storage.historyJson)

        // 新记录按防抖窗口正常落盘
        advanceTimeBy(650L)
        runCurrent()
        assertEquals(2L, decodeLast(storage.lastJson)?.albumId)
        assertEquals(3, decodeLast(storage.lastJson)?.page)
    }

    @Test
    fun `restore supersedes in-flight save and enforces dedup sort and 100 item cap`() = runTest {
        var now = 1_000L
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            started.complete(Unit)
            gate.await()
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(999L, 999L, "舊", 8)
        history.flush()
        runCurrent()
        started.await()

        val items = buildList {
            add(LastRead(albumId = 0L, cid = 1L, title = "無效", page = 1, updatedAt = 999_999L))
            add(LastRead(albumId = 50L, cid = 500L, title = "重複較舊", page = 1, updatedAt = 10L))
            add(LastRead(albumId = 50L, cid = 501L, title = "重複較新", page = 4, updatedAt = 500_000L))
            for (i in 1..115) {
                add(LastRead(albumId = i.toLong(), cid = i * 10L, title = "作品 $i", page = i % 10, updatedAt = i.toLong()))
            }
        }
        history.restore(items)

        gate.complete(Unit)
        history.awaitPending()
        runCurrent()

        val stored = decodeHistory(storage.historyJson)
        assertEquals(100, stored.size)
        assertEquals(50L, stored.first().albumId)
        assertEquals(501L, stored.first().cid)
        assertEquals(50L, decodeLast(storage.lastJson)?.albumId)
        assertTrue(stored.none { it.albumId == 999L || it.albumId == 0L })
    }

    @Test
    fun `legacy last_read only storage migrates into history_list and respects clear barrier`() = runTest {
        val legacyLast = json.encodeToString(
            LastRead.serializer(),
            LastRead(albumId = 42L, cid = 420L, title = "舊記錄", page = 7, updatedAt = 1234L),
        )
        val storage = FakeHistoryStorage(lastJson = legacyLast, historyJson = null)
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L)

        assertEquals(42L, history.last.value?.albumId)
        assertEquals(1, history.history.value.size)
        assertEquals(420L, history.history.value.first().cid)

        runCurrent()
        assertEquals(1, storage.historyOnlyCalls)
        assertEquals(42L, decodeHistory(storage.historyJson).first().albumId)

        // 若在迁移落盘前执行 clear，迁移写入不会复活已清除历史
        val storage2 = FakeHistoryStorage(lastJson = legacyLast, historyJson = null)
        val history2 = ReadingHistory(storage2, backgroundScope, debounceMs = 650L)
        history2.clear()
        runCurrent()

        assertNull(storage2.lastJson)
        assertNull(storage2.historyJson)
        assertEquals(0, storage2.historyOnlyCalls)
    }

    @Test
    fun `save caps history at 100 items and deduplicates same album`() = runTest {
        var now = 1_000L
        val storage = FakeHistoryStorage()
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        for (i in 1..105) {
            history.save(i.toLong(), i * 10L, "作品 $i", 1)
        }
        history.save(105L, 1051L, "作品 105 更新", 6)
        history.flush()
        runCurrent()

        assertEquals(100, history.history.value.size)
        assertEquals(105L, history.history.value.first().albumId)
        assertEquals(1051L, history.history.value.first().cid)
        assertEquals(6, history.history.value.first().page)
        assertEquals(1, history.history.value.count { it.albumId == 105L })
        assertEquals(100, decodeHistory(storage.historyJson).size)
    }

    @Test
    fun `cancelling writer scope cancels pending debounce without crashing`() = runTest {
        val storage = FakeHistoryStorage()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val history = ReadingHistory(storage, scope, debounceMs = 650L)

        history.save(1L, 100L, "第一話", 3)
        scope.cancel()
        advanceTimeBy(1000L)
        runCurrent()

        assertEquals(0, storage.writeCalls)
        assertEquals(3, history.last.value?.page)
    }

    @Test
    fun `restore empty list clears last_read and writes empty array`() = runTest {
        val storage = FakeHistoryStorage()
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L)

        history.save(1L, 100L, "第一話", 3)
        history.restore(emptyList())
        runCurrent()

        assertNull(history.last.value)
        assertTrue(history.history.value.isEmpty())
        assertNull(storage.lastJson)
        assertNotNull(storage.historyJson)
        assertTrue(decodeHistory(storage.historyJson).isEmpty())
    }

    @Test
    fun `drainLoop normal exit handoff does not wipe new writer ownership`() = runTest {
        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        var writeCount = 0
        var activeWrites = 0
        var maxConcurrentWrites = 0
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            activeWrites++
            maxConcurrentWrites = maxOf(maxConcurrentWrites, activeWrites)
            try {
                when (++writeCount) {
                    1 -> gate1.await()
                    2 -> gate2.await()
                }
            } finally {
                activeWrites--
            }
        }
        val directDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
        }
        val directScope = CoroutineScope(SupervisorJob() + directDispatcher)
        try {
            var now = 1_000L
            val history = ReadingHistory(storage, directScope, debounceMs = 0L, clock = { now++ })

            // writer #1 阻塞于 gate1（debounceMs=0 会同步触发 writer #1）
            history.save(1L, 100L, "第一話", 1)
            assertEquals(1, activeWrites)

            // 入队 rev=2 > flushUpToRevision=1，使 writer #1 正常退出分支内重入启动 writer #2（阻塞于 gate2）
            history.save(1L, 100L, "第一話", 2)
            gate1.complete(Unit)
            // 此时 writer #1 已 return，若旧 finally 误清 writerActive/writerJob，此处会启动并发 writer #3
            assertEquals(1, activeWrites)

            history.save(1L, 100L, "第一話", 3)
            history.flush()
            assertEquals(1, maxConcurrentWrites)

            gate2.complete(Unit)
            history.awaitPending()
            assertEquals(1, maxConcurrentWrites)
            assertEquals(3, decodeLast(storage.lastJson)?.page)
            assertEquals(3, writeCount)
        } finally {
            directScope.cancel()
        }
    }

    @Test
    fun `cancellation during write preserves pending op and does not swallow newer clear`() = runTest {
        var now = 1_000L
        var failNext = true
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            if (failNext) {
                failNext = false
                throw CancellationException("transient cancel")
            }
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "第一話", 7)
        history.flush()
        runCurrent()

        // 被取消的那条写入没有被吞掉：再次 flush 会提交它
        assertEquals(0, storage.writeCalls)
        assertEquals(7, history.last.value?.page)
        history.flush()
        runCurrent()
        assertEquals(1, storage.writeCalls)
        assertEquals(7, decodeLast(storage.lastJson)?.page)

        // 若取消期间已有更新的立即操作（clear），重启的 writer 会立刻执行 clear
        val started = CompletableDeferred<Unit>()
        val cancelGate = CompletableDeferred<Unit>()
        var blockOnce = true
        storage.onWrite = {
            if (blockOnce) {
                blockOnce = false
                started.complete(Unit)
                cancelGate.await()
                throw CancellationException("cancel old save")
            }
        }
        history.save(1L, 100L, "第一話", 8)
        history.flush()
        runCurrent()
        started.await()

        history.clear()
        cancelGate.complete(Unit)
        history.awaitPending()
        runCurrent()

        assertNull(storage.lastJson)
        assertNull(storage.historyJson)
    }

    @Test
    fun `async flush overwritten by subsequent save for another album keeps old cid and waits for debounce`() = runTest {
        var now = 1_000L
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var blockFirst = true
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            if (blockFirst) {
                blockFirst = false
                started.complete(Unit)
                gate.await()
            }
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "甲", 1)
        history.flush()
        runCurrent()
        started.await()

        // 在途期间 flush 了作品 1 的第 5 页，紧接着又 save 了作品 2（未 flush）
        history.save(1L, 100L, "甲", 5)
        history.flush()
        history.save(2L, 200L, "乙", 0)

        gate.complete(Unit)
        history.awaitPending()
        runCurrent()

        // 观察行为：pendingOp 为单槽，revision 被作品 2 推进到 > flushUpToRevision，
        // 因而作品 1 第 5 页在历史列表中未丢失，但随作品 2 一起延后到 debounce 窗口提交。
        assertEquals(1, storage.writeCalls)
        advanceTimeBy(650L)
        runCurrent()
        assertEquals(2, storage.writeCalls)
        val stored = decodeHistory(storage.historyJson)
        assertEquals(2L, stored[0].albumId)
        assertEquals(1L, stored[1].albumId)
        assertEquals(100L, stored[1].cid)
        assertEquals(5, stored[1].page)
    }

    @Test
    fun `ordinary IOException on save retains snapshot and retries on next flush without spinning`() = runTest {
        var now = 1_000L
        var failOnce = true
        var attempts = 0
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            attempts++
            if (failOnce) {
                failOnce = false
                throw IOException("history disk full")
            }
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "第一話", 7)
        history.flush()
        runCurrent()

        assertEquals(1, attempts)
        assertEquals(0, storage.writeCalls)
        assertEquals(7, history.last.value?.page)

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, attempts)

        history.flush()
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, storage.writeCalls)
        assertEquals(7, decodeLast(storage.lastJson)?.page)
    }

    @Test
    fun `ordinary IOException on clear retains clear barrier and retries cleanly`() = runTest {
        var now = 1_000L
        var failClear = true
        var attempts = 0
        val storage = FakeHistoryStorage()
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "舊", 9)
        history.flush()
        runCurrent()
        assertEquals(1, storage.writeCalls)

        storage.onWrite = {
            attempts++
            if (failClear) {
                failClear = false
                throw IOException("clear failed")
            }
        }
        history.clear()
        runCurrent()

        assertEquals(1, attempts)
        assertNull(history.last.value)
        assertTrue(history.history.value.isEmpty())
        assertNotNull(storage.lastJson)

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, attempts)

        history.flush()
        runCurrent()
        assertEquals(2, attempts)
        assertNull(storage.lastJson)
        assertNull(storage.historyJson)
    }

    @Test
    fun `ordinary IOException on clear followed by save replaces barrier without resurrecting old data`() = runTest {
        var now = 1_000L
        var failClear = true
        val storage = FakeHistoryStorage()
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "舊", 9)
        history.flush()
        runCurrent()

        storage.onWrite = {
            if (failClear) {
                failClear = false
                throw IOException("clear failed")
            }
        }
        history.clear()
        runCurrent()

        history.save(2L, 200L, "新", 3)
        runCurrent()

        assertEquals(2L, decodeLast(storage.lastJson)?.albumId)
        assertEquals(listOf(2L), decodeHistory(storage.historyJson).map { it.albumId })
    }

    @Test
    fun `ordinary IOException on restore retains barrier and retries on next flush`() = runTest {
        var now = 1_000L
        var failOnce = true
        var attempts = 0
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            attempts++
            if (failOnce) {
                failOnce = false
                throw IOException("restore failed")
            }
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })
        val items = listOf(LastRead(albumId = 55L, cid = 550L, title = "恢復", page = 4, updatedAt = 5_000L))

        history.restore(items)
        runCurrent()

        assertEquals(1, attempts)
        assertEquals(0, storage.writeCalls)
        assertEquals(55L, history.last.value?.albumId)

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, attempts)

        history.flush()
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, storage.writeCalls)
        assertEquals(55L, decodeLast(storage.lastJson)?.albumId)
        assertEquals(listOf(55L), decodeHistory(storage.historyJson).map { it.albumId })
    }

    @Test
    fun `ordinary IOException on legacy migration retries on flush and respects clear`() = runTest {
        val legacyLast = json.encodeToString(
            LastRead.serializer(),
            LastRead(albumId = 42L, cid = 420L, title = "舊記錄", page = 7, updatedAt = 1234L),
        )
        var failOnce = true
        val storage = FakeHistoryStorage(lastJson = legacyLast, historyJson = null)
        storage.onHistoryOnly = {
            if (failOnce) {
                failOnce = false
                throw IOException("migration failed")
            }
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L)
        runCurrent()

        assertEquals(0, storage.historyOnlyCalls)
        assertEquals(42L, history.history.value.first().albumId)

        history.flush()
        runCurrent()
        assertEquals(1, storage.historyOnlyCalls)
        assertEquals(42L, decodeHistory(storage.historyJson).first().albumId)
    }

    @Test
    fun `ordinary IOException interleaved with newer revision cancellation and clear preserves barrier`() = runTest {
        var now = 1_000L
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var failFirst = true
        val storage = FakeHistoryStorage()
        storage.onWrite = {
            if (failFirst) {
                failFirst = false
                started.complete(Unit)
                gate.await()
                throw IOException("stale save failed")
            }
        }
        val history = ReadingHistory(storage, backgroundScope, debounceMs = 650L, clock = { now++ })

        history.save(1L, 100L, "舊", 1)
        history.flush()
        runCurrent()
        started.await()

        // A flush submitted during the failing write must still persist the newer snapshot.
        history.save(1L, 100L, "新", 8)
        history.flush()
        gate.complete(Unit)
        runCurrent()
        assertEquals(8, history.last.value?.page)
        assertEquals(8, decodeLast(storage.lastJson)?.page)

        // Now IOException on save while clear barrier arrives, and clear hits CancellationException once
        val gate2 = CompletableDeferred<Unit>()
        val started2 = CompletableDeferred<Unit>()
        var step = 0
        storage.onWrite = {
            when (++step) {
                1 -> {
                    started2.complete(Unit)
                    gate2.await()
                    throw IOException("save failed before clear")
                }
                2 -> throw CancellationException("clear cancelled once")
            }
        }
        history.save(2L, 200L, "待清", 4)
        history.flush()
        runCurrent()
        started2.await()

        history.clear()
        gate2.complete(Unit)
        history.awaitPending()
        runCurrent()

        assertNull(history.last.value)
        assertEquals(8, decodeLast(storage.lastJson)?.page)

        history.flush()
        runCurrent()
        assertNull(storage.lastJson)
        assertNull(storage.historyJson)
    }

    private fun decodeLast(raw: String?): LastRead? =
        raw?.let { json.decodeFromString(LastRead.serializer(), it) }

    private fun decodeHistory(raw: String?): List<LastRead> =
        raw?.let { json.decodeFromString(listSerializer, it) }.orEmpty()
}

private class FakeHistoryStorage(
    var lastJson: String? = null,
    var historyJson: String? = null,
) : HistoryStorage {
    val written = mutableListOf<Pair<String?, String?>>()
    var writeCalls = 0
    var historyOnlyCalls = 0
    var onWrite: (suspend () -> Unit)? = null
    var onHistoryOnly: (suspend () -> Unit)? = null

    override fun readLast(): String? = lastJson
    override fun readHistory(): String? = historyJson

    override suspend fun write(lastJson: String?, historyJson: String?) {
        onWrite?.invoke()
        writeCalls++
        this.lastJson = lastJson
        this.historyJson = historyJson
        written.add(lastJson to historyJson)
    }

    override suspend fun writeHistoryOnly(historyJson: String) {
        onHistoryOnly?.invoke()
        historyOnlyCalls++
        this.historyJson = historyJson
    }
}
