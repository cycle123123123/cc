package com.jmreader.data.local

import android.content.Context
import android.content.SharedPreferences

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
/** 最近一次阅读：哪本作品、哪一话、第几页。 */
@Serializable
data class LastRead(
    val albumId: Long,
    val cid: Long,
    val title: String,
    val page: Int,
    val updatedAt: Long = 0,
)

internal interface HistoryStorage {
    fun readLast(): String?
    fun readHistory(): String?
    suspend fun write(lastJson: String?, historyJson: String?)
    suspend fun writeHistoryOnly(historyJson: String)
}

private class SharedPrefsHistoryStorage(
    private val prefs: SharedPreferences,
) : HistoryStorage {
    override fun readLast(): String? = prefs.getString(ReadingHistory.KEY_LAST, null)
    override fun readHistory(): String? = prefs.getString(ReadingHistory.KEY_HISTORY, null)

    override suspend fun write(lastJson: String?, historyJson: String?) {
        val editor = prefs.edit()
        if (lastJson != null) editor.putString(ReadingHistory.KEY_LAST, lastJson)
        else editor.remove(ReadingHistory.KEY_LAST)
        if (historyJson != null) editor.putString(ReadingHistory.KEY_HISTORY, historyJson)
        else editor.remove(ReadingHistory.KEY_HISTORY)
        editor.apply()
    }

    override suspend fun writeHistoryOnly(historyJson: String) {
        prefs.edit().putString(ReadingHistory.KEY_HISTORY, historyJson).apply()
    }
}

/**
 * 阅读历史单例，首页用它显示「繼續閱讀」，我的页用它显示本地历史。
 *
 * 持久化策略：
 * - [save] 立即更新内存 [last] / [history]，但不阻塞主线程做全量 JSON 序列化或重复 `edit/apply`；
 * - 连续翻页在 [debounceMs]（默认 650ms）窗口内合并为一次后台串行写入，
 *   且 `last_read` 与 `history_list` 合并为单次 `edit/apply`；
 * - [flush]（退出、切话、正常 `ON_STOP`）立即取消等待并提交到同一后台串行队列（不做主线程同步重 I/O）；
 * - `SharedPreferences.Editor.apply()` 仅表示已接受入内存并排队异步写盘，**不**代表磁盘持久化已完成；
 *   若在后台写入完成前进程被强杀或断电，尚未执行的异步写入仍可能丢失（区别于正常生命周期 flush）；
 * - 若底层写入抛出普通异常（如 `IOException`），失败快照会保留在后台队列中等待下次 `flush`
 *   或后续写入重试，不会立即自旋或让未处理异常逃出后台协程。
 */
class ReadingHistory internal constructor(
    private val storage: HistoryStorage,
    private val writerScope: CoroutineScope,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private data class PendingWrite(
        val revision: Long,
        val last: LastRead?,
        val history: List<LastRead>,
        val writeLast: Boolean,
        val removeHistory: Boolean,
        val isBarrier: Boolean,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val listSerializer = ListSerializer(LastRead.serializer())
    private val lock = Any()

    private val _last = MutableStateFlow(loadLast())
    val last: StateFlow<LastRead?> = _last.asStateFlow()

    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<LastRead>> = _history.asStateFlow()

    private var revision = 0L
    private var barrierRevision = 0L
    private var flushUpToRevision = 0L
    private var pendingOp: PendingWrite? = null
    private var debounceJob: Job? = null
    private var debounceToken = 0L
    private var writerActive = false
    private var writerToken = 0L
    private var writerJob: Job? = null

    init {
        // 兼容旧版本：以前只存 last_read，第一次升级时把它补进历史列表（同作品不重复）。
        val latest = _last.value
        if (latest != null) {
            val existing = _history.value.firstOrNull { it.albumId == latest.albumId }
            val merged = when {
                existing == null -> (_history.value + latest)
                latest.updatedAt > existing.updatedAt -> _history.value.map {
                    if (it.albumId == latest.albumId) latest else it
                }
                else -> _history.value
            }.sortedByDescending { it.updatedAt }.take(MAX_ITEMS)
            if (merged != _history.value) {
                synchronized(lock) {
                    _history.value = merged
                    val rev = ++revision
                    pendingOp = PendingWrite(
                        revision = rev,
                        last = latest,
                        history = merged,
                        writeLast = false,
                        removeHistory = false,
                        isBarrier = false,
                    )
                    flushUpToRevision = rev
                    startWriterIfIdleLocked()
                }
            }
        }
    }

    fun save(albumId: Long, cid: Long, title: String, page: Int) {
        val safePage = page.coerceAtLeast(0)
        synchronized(lock) {
            val item = LastRead(albumId, cid, title, safePage, clock())
            val current = _history.value
            // 同一作品只保留最新一条，最新的排最前，最多 100 条。
            val updated = if (current.isNotEmpty() && current[0].albumId == albumId) {
                buildList(current.size) {
                    add(item)
                    for (i in 1 until current.size) add(current[i])
                }
            } else {
                (listOf(item) + current.filterNot { it.albumId == albumId }).take(MAX_ITEMS)
            }
            _last.value = item
            _history.value = updated

            val rev = ++revision
            val replacesBarrier = pendingOp?.isBarrier == true
            pendingOp = PendingWrite(
                revision = rev,
                last = item,
                history = updated,
                writeLast = true,
                removeHistory = false,
                isBarrier = replacesBarrier,
            )
            if (replacesBarrier) {
                // 若上一条待写操作是 clear/restore 屏障，必须立即覆盖在途旧快照，
                // 避免在防抖窗口内磁盘仍残留被清除/被替换的旧记录。
                flushUpToRevision = maxOf(flushUpToRevision, rev)
                startWriterIfIdleLocked()
            } else if (!writerActive && debounceJob == null) {
                armDebounceLocked()
            }
        }
    }

    /** 立即把尚未提交的最新快照推给后台串行写入队列（无脏数据时为 O(1) 空操作）。 */
    fun flush() {
        synchronized(lock) {
            val pending = pendingOp ?: return
            cancelDebounceLocked()
            flushUpToRevision = maxOf(flushUpToRevision, pending.revision)
            startWriterIfIdleLocked()
        }
    }

    fun clear() {
        synchronized(lock) {
            cancelDebounceLocked()
            _last.value = null
            _history.value = emptyList()

            val rev = ++revision
            barrierRevision = rev
            flushUpToRevision = rev
            pendingOp = PendingWrite(
                revision = rev,
                last = null,
                history = emptyList(),
                writeLast = true,
                removeHistory = true,
                isBarrier = true,
            )
            startWriterIfIdleLocked()
        }
    }

    /** 导出用的只读快照（始终反映最新内存状态，不依赖落盘是否完成）。 */
    fun snapshot(): List<LastRead> = _history.value

    /** 从备份恢复：按时间倒序去重，最多保留 100 条，并同步「最近一次阅读」。 */
    fun restore(items: List<LastRead>) {
        val cleaned = items
            .filter { it.albumId > 0 && it.cid > 0 }
            .sortedByDescending { it.updatedAt }
            .distinctBy { it.albumId }
            .take(MAX_ITEMS)
        val latest = cleaned.firstOrNull()
        synchronized(lock) {
            cancelDebounceLocked()
            _history.value = cleaned
            _last.value = latest

            val rev = ++revision
            barrierRevision = rev
            flushUpToRevision = rev
            pendingOp = PendingWrite(
                revision = rev,
                last = latest,
                history = cleaned,
                writeLast = true,
                removeHistory = false,
                isBarrier = true,
            )
            startWriterIfIdleLocked()
        }
    }

    /** 测试辅助：等待当前已启动的后台写入任务完成。 */
    internal suspend fun awaitPending() {
        while (true) {
            val job = synchronized(lock) { writerJob?.takeIf { it.isActive } } ?: return
            job.join()
        }
    }

    private fun armDebounceLocked() {
        val token = ++debounceToken
        val job = writerScope.launch {
            delay(debounceMs)
            synchronized(lock) {
                if (token != debounceToken) return@synchronized
                debounceJob = null
                val pending = pendingOp ?: return@synchronized
                flushUpToRevision = maxOf(flushUpToRevision, pending.revision)
                startWriterIfIdleLocked()
            }
        }
        if (debounceToken == token && job.isActive) {
            debounceJob = job
        }
    }

    private fun cancelDebounceLocked() {
        debounceToken++
        debounceJob?.cancel()
        debounceJob = null
    }

    private fun startWriterIfIdleLocked() {
        if (writerActive) return
        writerActive = true
        val token = ++writerToken
        val job = writerScope.launch { drainLoop(token) }
        if (writerActive && writerToken == token) {
            writerJob = job
        }
    }

    private suspend fun drainLoop(token: Long) {
        var exitedNormally = false
        var failedOp: PendingWrite? = null
        try {
            while (true) {
                val op = synchronized(lock) {
                    val candidate = pendingOp
                    if (candidate == null || candidate.revision > flushUpToRevision) {
                        if (writerToken == token) {
                            writerActive = false
                            writerJob = null
                        }
                        exitedNormally = true
                        if (candidate != null && debounceJob == null) {
                            armDebounceLocked()
                        }
                        return
                    }
                    pendingOp = null
                    candidate
                }
                val lastJson = if (op.writeLast) {
                    op.last?.let {
                        runCatching { json.encodeToString(LastRead.serializer(), it) }.getOrNull()
                    }
                } else {
                    null
                }
                val historyJson = if (op.removeHistory) {
                    null
                } else {
                    runCatching { json.encodeToString(listSerializer, op.history) }.getOrNull()
                }
                val skip = synchronized(lock) {
                    op.revision < barrierRevision ||
                        (!op.isBarrier && pendingOp != null && pendingOp!!.isBarrier && pendingOp!!.revision > op.revision)
                }
                if (!skip) {
                    try {
                        when {
                            op.writeLast -> if (op.removeHistory || historyJson != null) {
                                storage.write(lastJson, historyJson)
                            }
                            historyJson != null -> storage.writeHistoryOnly(historyJson)
                        }
                    } catch (e: CancellationException) {
                        failedOp = op
                        requeueIfCurrent(op)
                        throw e
                    } catch (_: Throwable) {
                        failedOp = op
                        requeueIfCurrent(op)
                        break
                    }
                }
            }
        } finally {
            if (!exitedNormally) {
                synchronized(lock) {
                    if (writerToken == token) {
                        writerActive = false
                        writerJob = null
                        val pending = pendingOp
                        if (pending != null && writerScope.isActive) {
                            if (pending.revision <= flushUpToRevision) {
                                if (pending !== failedOp) {
                                    startWriterIfIdleLocked()
                                }
                            } else if (debounceJob == null) {
                                armDebounceLocked()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun requeueIfCurrent(op: PendingWrite) {
        synchronized(lock) {
            if (pendingOp == null && op.revision >= barrierRevision) {
                pendingOp = op
            }
        }
    }

    private fun loadLast(): LastRead? =
        storage.readLast()?.let {
            runCatching { json.decodeFromString(LastRead.serializer(), it) }.getOrNull()
        }

    private fun loadHistory(): List<LastRead> {
        val raw = storage.readHistory() ?: return emptyList()
        val parsed = runCatching { json.decodeFromString(listSerializer, raw) }.getOrNull().orEmpty()
        // distinctBy 保留第一条（最新的一条），再按时间倒序兜底。
        return parsed.distinctBy { it.albumId }
            .sortedByDescending { it.updatedAt }
            .take(MAX_ITEMS)
    }

    companion object {
        internal const val KEY_LAST = "last_read"
        internal const val KEY_HISTORY = "history_list"
        internal const val MAX_ITEMS = 100
        internal const val DEFAULT_DEBOUNCE_MS = 650L

        @Volatile
        private var instance: ReadingHistory? = null

        @OptIn(ExperimentalCoroutinesApi::class)
        fun of(context: Context): ReadingHistory =
            instance ?: synchronized(this) {
                instance ?: ReadingHistory(
                    storage = SharedPrefsHistoryStorage(
                        context.applicationContext.getSharedPreferences("jmreader_history", Context.MODE_PRIVATE),
                    ),
                    writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
                ).also { instance = it }
            }
    }
}
