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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal interface ReaderPrefsStorage {
    fun getFloat(key: String, default: Float): Float
    fun getBoolean(key: String, default: Boolean): Boolean
    fun getString(key: String, default: String?): String?
    fun getInt(key: String, default: Int): Int
    fun contains(key: String): Boolean
    fun getAll(): Map<String, Any?>

    fun putFloat(key: String, value: Float)
    fun putBoolean(key: String, value: Boolean)
    fun putString(key: String, value: String)

    suspend fun applyChanges(progress: Map<Long, Int>, bookmarks: Map<Long, Int?>)
    suspend fun restoreProgressAndBookmarks(progress: Map<String, Int>, bookmarks: Map<String, Int>)
}

private class SharedPrefsReaderStorage(
    private val prefs: SharedPreferences,
) : ReaderPrefsStorage {
    override fun getFloat(key: String, default: Float): Float = prefs.getFloat(key, default)
    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun getString(key: String, default: String?): String? = prefs.getString(key, default)
    override fun getInt(key: String, default: Int): Int = prefs.getInt(key, default)
    override fun contains(key: String): Boolean = prefs.contains(key)
    override fun getAll(): Map<String, Any?> = prefs.all

    override fun putFloat(key: String, value: Float) {
        prefs.edit().putFloat(key, value).apply()
    }

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override suspend fun applyChanges(progress: Map<Long, Int>, bookmarks: Map<Long, Int?>) {
        if (progress.isEmpty() && bookmarks.isEmpty()) return
        val editor = prefs.edit()
        progress.forEach { (cid, page) ->
            editor.putInt("progress_$cid", page.coerceAtLeast(0))
        }
        bookmarks.forEach { (cid, page) ->
            if (page == null) editor.remove("bookmark_$cid")
            else editor.putInt("bookmark_$cid", page.coerceAtLeast(0))
            // 清掉舊版多值格式，避免被兼容邏輯復活
            editor.remove("bookmarks_$cid")
        }
        editor.apply()
    }

    override suspend fun restoreProgressAndBookmarks(progress: Map<String, Int>, bookmarks: Map<String, Int>) {
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith("progress_") || it.startsWith("bookmark_") || it.startsWith("bookmarks_") }
            .forEach { editor.remove(it) }
        progress.forEach { (cid, page) ->
            cid.toLongOrNull()?.takeIf { it > 0 }?.let { editor.putInt("progress_$it", page.coerceAtLeast(0)) }
        }
        bookmarks.forEach { (cid, page) ->
            cid.toLongOrNull()?.takeIf { it > 0 }?.let { editor.putInt("bookmark_$it", page.coerceAtLeast(0)) }
        }
        editor.apply()
    }
}

/**
 * `jmreader_reader` 的读写封装（文件名、key、默认值、类型全部保持原样）。
 *
 * 阅读器里的进度、书签、阅读模式、亮度、翻页动画、RTL、放大点击、方向锁定都走这里，
 * UI 层不再直接持有 SharedPreferences。
 *
 * 进度写入策略：
 * - [saveProgress] 立即更新内存覆盖表，连续翻页在 [debounceMs]（默认 650ms）窗口内合并，
 *   并在后台串行队列中以单次 `edit/apply` 落盘；
 * - [saveBookmark] 与 [restoreProgress] 进入同一串行队列，保证不会与在途进度写入乱序或复活旧数据；
 * - [flush]（退出、切话、正常 `ON_STOP`）立即提交待写进度（不做主线程同步重 I/O）；
 *   `SharedPreferences.Editor.apply()` 仅表示已接受入内存并排队异步写盘，**不**代表磁盘持久化已完成；
 *   若进程在后台写入完成前被强杀或断电，尚未执行的异步写入仍可能丢失；
 * - 若底层写入抛出普通异常（如 `IOException`），失败批次会保留在后台队列中等待下次 `flush`
 *   或后续写入重试，不会立即自旋或让未处理异常逃出后台协程。
 */
class ReaderPrefs internal constructor(
    private val storage: ReaderPrefsStorage,
    private val writerScope: CoroutineScope,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
) {

    private data class ProgressEntry(val page: Int, val revision: Long)
    private data class BookmarkEntry(val page: Int?, val revision: Long)
    private data class RestoreOp(
        val revision: Long,
        val progress: Map<String, Int>,
        val bookmarks: Map<String, Int>,
    )

    private sealed interface WriteBatch {
        data class Restore(val op: RestoreOp) : WriteBatch
        data class Changes(
            val progress: Map<Long, ProgressEntry>,
            val bookmarks: Map<Long, BookmarkEntry>,
        ) : WriteBatch
    }

    private val lock = Any()
    private var revision = 0L
    private var barrierRevision = 0L
    private var flushUpToRevision = 0L
    private val pendingProgress = HashMap<Long, ProgressEntry>()
    private val pendingBookmarks = HashMap<Long, BookmarkEntry>()
    private var pendingRestore: RestoreOp? = null
    private var inFlightProgress: Map<Long, ProgressEntry> = emptyMap()
    private var inFlightBookmarks: Map<Long, BookmarkEntry> = emptyMap()
    private var inFlightRestore: RestoreOp? = null
    private var debounceJob: Job? = null
    private var debounceToken = 0L
    private var writerActive = false
    private var writerToken = 0L
    private var writerJob: Job? = null

    var brightness: Float
        get() = storage.getFloat("brightness", -1f)
        set(value) = storage.putFloat("brightness", value)

    var animate: Boolean
        get() = storage.getBoolean("animate", true)
        set(value) = storage.putBoolean("animate", value)

    var rtl: Boolean
        get() = storage.getBoolean("rtl", false)
        set(value) = storage.putBoolean("rtl", value)

    var tapWhenZoomed: Boolean
        get() = storage.getBoolean("tap_when_zoomed", false)
        set(value) = storage.putBoolean("tap_when_zoomed", value)

    var lockOrientation: Boolean
        get() = storage.getBoolean("lock_orientation", true)
        set(value) = storage.putBoolean("lock_orientation", value)

    /** 阅读模式：`vertical`（默认）/ `horizontal`。 */
    var vertical: Boolean
        get() = storage.getString("mode", "vertical") != "horizontal"
        set(value) = storage.putString("mode", if (value) "vertical" else "horizontal")

    fun progress(cid: Long): Int {
        val key = cid.toString()
        val override = synchronized(lock) {
            var bestRev = -1L
            var bestValue: Int? = null
            inFlightRestore?.let { r ->
                if (r.revision > bestRev) {
                    bestRev = r.revision
                    bestValue = r.progress[key] ?: 0
                }
            }
            pendingRestore?.let { r ->
                if (r.revision > bestRev) {
                    bestRev = r.revision
                    bestValue = r.progress[key] ?: 0
                }
            }
            inFlightProgress[cid]?.let { e ->
                if (e.revision > bestRev) {
                    bestRev = e.revision
                    bestValue = e.page
                }
            }
            pendingProgress[cid]?.let { e ->
                if (e.revision > bestRev) {
                    bestRev = e.revision
                    bestValue = e.page
                }
            }
            bestValue
        }
        return (override ?: storage.getInt("progress_$cid", 0)).coerceAtLeast(0)
    }

    fun saveProgress(cid: Long, page: Int) {
        if (cid <= 0) return
        val safePage = page.coerceAtLeast(0)
        synchronized(lock) {
            val rev = ++revision
            pendingProgress[cid] = ProgressEntry(safePage, rev)
            if (!writerActive && debounceJob == null) {
                armDebounceLocked()
            }
        }
    }

    /** 立即把尚未提交的进度/书签/恢复操作推给后台串行队列（无脏数据时为 O(1) 空操作）。 */
    fun flush() {
        synchronized(lock) {
            val maxRev = maxPendingRevisionLocked() ?: return
            cancelDebounceLocked()
            flushUpToRevision = maxOf(flushUpToRevision, maxRev)
            startWriterIfIdleLocked()
        }
    }

    /**
     * 书签只保留一条：`page == null` 表示移除。
     * 旧版本用 `bookmarks_$cid` 存逗号分隔的多值，读取时兼容并只取最后一个。
     */
    fun bookmark(cid: Long): Int? {
        val key = cid.toString()
        val resolved = synchronized(lock) {
            var bestRev = -1L
            var hasOverride = false
            var bestValue: Int? = null
            inFlightRestore?.let { r ->
                if (r.revision > bestRev) {
                    bestRev = r.revision
                    hasOverride = true
                    bestValue = r.bookmarks[key]
                }
            }
            pendingRestore?.let { r ->
                if (r.revision > bestRev) {
                    bestRev = r.revision
                    hasOverride = true
                    bestValue = r.bookmarks[key]
                }
            }
            inFlightBookmarks[cid]?.let { e ->
                if (e.revision > bestRev) {
                    bestRev = e.revision
                    hasOverride = true
                    bestValue = e.page
                }
            }
            pendingBookmarks[cid]?.let { e ->
                if (e.revision > bestRev) {
                    bestRev = e.revision
                    hasOverride = true
                    bestValue = e.page
                }
            }
            if (hasOverride) return@synchronized true to bestValue
            false to null
        }
        if (resolved.first) return resolved.second
        val keyName = "bookmark_$cid"
        return resolveBookmark(
            explicitPresent = storage.contains(keyName),
            explicitValue = storage.getInt(keyName, -1),
            legacy = storage.getString("bookmarks_$cid", null),
        )
    }

    fun saveBookmark(cid: Long, page: Int?) {
        if (cid <= 0) return
        val safePage = page?.coerceAtLeast(0)
        synchronized(lock) {
            cancelDebounceLocked()
            val rev = ++revision
            pendingBookmarks[cid] = BookmarkEntry(safePage, rev)
            flushUpToRevision = maxOf(flushUpToRevision, rev)
            startWriterIfIdleLocked()
        }
    }

    /** 备份用：所有阅读进度（key = cid 字符串），合并内存中尚未落盘的最新值。 */
    fun exportProgress(): Map<String, Int> = synchronized(lock) {
        val baseRestore = newestRestoreLocked()
        val baseRev = baseRestore?.revision ?: -1L
        val result = if (baseRestore != null) {
            baseRestore.progress.toMutableMap()
        } else {
            storage.getAll().entries
                .mapNotNull { (key, value) ->
                    if (!key.startsWith("progress_")) return@mapNotNull null
                    val cid = key.removePrefix("progress_").toLongOrNull()?.takeIf { it > 0 }?.toString() ?: return@mapNotNull null
                    (value as? Int)?.let { cid to it }
                }
                .toMap()
                .toMutableMap()
        }
        val appliedRev = HashMap<String, Long>()
        inFlightProgress.forEach { (cid, entry) ->
            if (entry.revision > baseRev) {
                val key = cid.toString()
                result[key] = entry.page
                appliedRev[key] = entry.revision
            }
        }
        pendingProgress.forEach { (cid, entry) ->
            val key = cid.toString()
            val prev = appliedRev[key] ?: baseRev
            if (entry.revision > prev) {
                result[key] = entry.page
                appliedRev[key] = entry.revision
            }
        }
        result
    }

    /** 备份用：所有书签，合并内存中尚未落盘的最新值。 */
    fun exportBookmarks(): Map<String, Int> = synchronized(lock) {
        val baseRestore = newestRestoreLocked()
        val baseRev = baseRestore?.revision ?: -1L
        val result = if (baseRestore != null) {
            baseRestore.bookmarks.toMutableMap()
        } else {
            val all = storage.getAll()
            val cids = all.keys.mapNotNull { key ->
                when {
                    key.startsWith("bookmark_") -> key.removePrefix("bookmark_")
                    key.startsWith("bookmarks_") -> key.removePrefix("bookmarks_")
                    else -> null
                }?.takeIf { (it.toLongOrNull() ?: 0L) > 0L }
            }.toSet()

            cids.mapNotNull { cid ->
                val keyName = "bookmark_$cid"
                resolveBookmark(
                    explicitPresent = all.containsKey(keyName),
                    explicitValue = (all[keyName] as? Int) ?: -1,
                    legacy = all["bookmarks_$cid"] as? String,
                )?.let { cid to it }
            }.toMap().toMutableMap()
        }
        val appliedRev = HashMap<String, Long>()
        inFlightBookmarks.forEach { (cid, entry) ->
            if (entry.revision > baseRev) {
                val key = cid.toString()
                if (entry.page == null) result.remove(key) else result[key] = entry.page
                appliedRev[key] = entry.revision
            }
        }
        pendingBookmarks.forEach { (cid, entry) ->
            val key = cid.toString()
            val prev = appliedRev[key] ?: baseRev
            if (entry.revision > prev) {
                if (entry.page == null) result.remove(key) else result[key] = entry.page
                appliedRev[key] = entry.revision
            }
        }
        result
    }

    /** 从备份恢复进度与书签（不覆盖其它阅读设置）。 */
    fun restoreProgress(progress: Map<String, Int>, bookmarks: Map<String, Int>) {
        val cleanedProgress = progress.mapNotNull { (cid, page) ->
            cid.toLongOrNull()?.takeIf { it > 0 }?.let { it.toString() to page.coerceAtLeast(0) }
        }.toMap()
        val cleanedBookmarks = bookmarks.mapNotNull { (cid, page) ->
            cid.toLongOrNull()?.takeIf { it > 0 }?.let { it.toString() to page.coerceAtLeast(0) }
        }.toMap()
        synchronized(lock) {
            cancelDebounceLocked()
            val rev = ++revision
            barrierRevision = rev
            flushUpToRevision = rev
            pendingProgress.clear()
            pendingBookmarks.clear()
            pendingRestore = RestoreOp(rev, cleanedProgress, cleanedBookmarks)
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

    private fun newestRestoreLocked(): RestoreOp? {
        val pending = pendingRestore
        val inFlight = inFlightRestore
        return when {
            pending != null && inFlight != null -> if (pending.revision >= inFlight.revision) pending else inFlight
            pending != null -> pending
            else -> inFlight
        }
    }

    private fun maxPendingRevisionLocked(): Long? {
        var maxRev = pendingRestore?.revision ?: -1L
        pendingProgress.values.forEach { if (it.revision > maxRev) maxRev = it.revision }
        pendingBookmarks.values.forEach { if (it.revision > maxRev) maxRev = it.revision }
        return maxRev.takeIf { it >= 0L }
    }

    private fun hasDuePendingLocked(): Boolean {
        val restore = pendingRestore
        if (restore != null && restore.revision <= flushUpToRevision) return true
        if (pendingProgress.values.any { it.revision <= flushUpToRevision }) return true
        if (pendingBookmarks.values.any { it.revision <= flushUpToRevision }) return true
        return false
    }

    private fun hasUnduePendingLocked(): Boolean {
        val maxRev = maxPendingRevisionLocked() ?: return false
        return maxRev > flushUpToRevision
    }

    private fun armDebounceLocked() {
        val token = ++debounceToken
        val job = writerScope.launch {
            delay(debounceMs)
            synchronized(lock) {
                if (token != debounceToken) return@synchronized
                debounceJob = null
                val maxRev = maxPendingRevisionLocked() ?: return@synchronized
                flushUpToRevision = maxOf(flushUpToRevision, maxRev)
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
        var failedBatch: WriteBatch? = null
        try {
            while (true) {
                val batch: WriteBatch = synchronized(lock) {
                    val restore = pendingRestore
                    when {
                        restore != null && restore.revision <= flushUpToRevision -> {
                            pendingRestore = null
                            inFlightRestore = restore
                            WriteBatch.Restore(restore)
                        }
                        restore == null && hasDuePendingLocked() -> {
                            val prog = HashMap<Long, ProgressEntry>()
                            val progIt = pendingProgress.entries.iterator()
                            while (progIt.hasNext()) {
                                val (cid, entry) = progIt.next()
                                if (entry.revision <= flushUpToRevision) {
                                    prog[cid] = entry
                                    progIt.remove()
                                }
                            }
                            val bms = HashMap<Long, BookmarkEntry>()
                            val bmIt = pendingBookmarks.entries.iterator()
                            while (bmIt.hasNext()) {
                                val (cid, entry) = bmIt.next()
                                if (entry.revision <= flushUpToRevision) {
                                    bms[cid] = entry
                                    bmIt.remove()
                                }
                            }
                            inFlightProgress = prog
                            inFlightBookmarks = bms
                            WriteBatch.Changes(prog, bms)
                        }
                        else -> {
                            if (writerToken == token) {
                                writerActive = false
                                writerJob = null
                            }
                            exitedNormally = true
                            if (maxPendingRevisionLocked() != null && debounceJob == null) {
                                armDebounceLocked()
                            }
                            return
                        }
                    }
                }

                when (batch) {
                    is WriteBatch.Restore -> {
                        var settled = false
                        try {
                            storage.restoreProgressAndBookmarks(batch.op.progress, batch.op.bookmarks)
                        } catch (e: CancellationException) {
                            failedBatch = batch
                            requeueRestoreAndClearInFlight(batch.op)
                            settled = true
                            throw e
                        } catch (_: Throwable) {
                            failedBatch = batch
                            requeueRestoreAndClearInFlight(batch.op)
                            settled = true
                            break
                        } finally {
                            if (!settled) {
                                synchronized(lock) {
                                    if (inFlightRestore === batch.op) inFlightRestore = null
                                }
                            }
                        }
                    }
                    is WriteBatch.Changes -> {
                        val validProg: Map<Long, Int>
                        val validBms: Map<Long, Int?>
                        synchronized(lock) {
                            validProg = batch.progress
                                .filterValues { it.revision >= barrierRevision }
                                .mapValues { it.value.page }
                            validBms = batch.bookmarks
                                .filterValues { it.revision >= barrierRevision }
                                .mapValues { it.value.page }
                        }
                        var settled = false
                        try {
                            if (validProg.isNotEmpty() || validBms.isNotEmpty()) {
                                storage.applyChanges(validProg, validBms)
                            }
                        } catch (e: CancellationException) {
                            failedBatch = batch
                            requeueChangesAndClearInFlight(batch)
                            settled = true
                            throw e
                        } catch (_: Throwable) {
                            failedBatch = batch
                            requeueChangesAndClearInFlight(batch)
                            settled = true
                            break
                        } finally {
                            if (!settled) {
                                synchronized(lock) {
                                    if (inFlightProgress === batch.progress) inFlightProgress = emptyMap()
                                    if (inFlightBookmarks === batch.bookmarks) inFlightBookmarks = emptyMap()
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            if (!exitedNormally) {
                synchronized(lock) {
                    if (writerToken == token) {
                        writerActive = false
                        writerJob = null
                        if (writerScope.isActive) {
                            val failedRestore = (failedBatch as? WriteBatch.Restore)?.op
                            val failedChanges = failedBatch as? WriteBatch.Changes
                            val hasNewerRestore = pendingRestore != null &&
                                pendingRestore !== failedRestore &&
                                pendingRestore!!.revision <= flushUpToRevision
                            val hasNewerDue = hasNewerRestore ||
                                pendingProgress.any { (cid, entry) ->
                                    entry.revision <= flushUpToRevision &&
                                        entry !== failedChanges?.progress?.get(cid)
                                } ||
                                pendingBookmarks.any { (cid, entry) ->
                                    entry.revision <= flushUpToRevision &&
                                        entry !== failedChanges?.bookmarks?.get(cid)
                                }
                            // Changes already included all due entries. A failed restore, however,
                            // blocks later changes, so their presence alone must not retry it in a loop.
                            val shouldRestartNow = if (failedRestore != null) hasNewerRestore else hasNewerDue
                            if (shouldRestartNow) {
                                startWriterIfIdleLocked()
                            } else if (hasUnduePendingLocked() && debounceJob == null) {
                                armDebounceLocked()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun requeueRestoreAndClearInFlight(op: RestoreOp) {
        synchronized(lock) {
            if (pendingRestore == null && op.revision >= barrierRevision) {
                pendingRestore = op
            }
            if (inFlightRestore === op) inFlightRestore = null
        }
    }

    private fun requeueChangesAndClearInFlight(batch: WriteBatch.Changes) {
        synchronized(lock) {
            batch.progress.forEach { (cid, entry) ->
                if (entry.revision >= barrierRevision &&
                    (pendingProgress[cid]?.revision ?: -1L) < entry.revision
                ) {
                    pendingProgress[cid] = entry
                }
            }
            batch.bookmarks.forEach { (cid, entry) ->
                if (entry.revision >= barrierRevision &&
                    (pendingBookmarks[cid]?.revision ?: -1L) < entry.revision
                ) {
                    pendingBookmarks[cid] = entry
                }
            }
            if (inFlightProgress === batch.progress) inFlightProgress = emptyMap()
            if (inFlightBookmarks === batch.bookmarks) inFlightBookmarks = emptyMap()
        }
    }

    companion object {
        internal const val DEFAULT_DEBOUNCE_MS = 650L

        @Volatile
        private var instance: ReaderPrefs? = null

        @OptIn(ExperimentalCoroutinesApi::class)
        fun of(context: Context): ReaderPrefs =
            instance ?: synchronized(this) {
                instance ?: ReaderPrefs(
                    storage = SharedPrefsReaderStorage(
                        context.applicationContext.getSharedPreferences("jmreader_reader", Context.MODE_PRIVATE),
                    ),
                    writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1)),
                ).also { instance = it }
            }
    }
}

internal fun resolveBookmark(
    explicitPresent: Boolean,
    explicitValue: Int,
    legacy: String?,
): Int? {
    if (explicitPresent) return explicitValue.takeIf { it >= 0 }
    return legacy?.split(",")
        ?.mapNotNull { it.trim().toIntOrNull() }
        ?.lastOrNull()
        ?.takeIf { it >= 0 }
}

/** `jmreader` 里 UI 层用到的零散配置。 */
class AppPrefs private constructor(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("jmreader", Context.MODE_PRIVATE)

    /** 用户点过「知道了」的协议版本号，空串表示没点过。 */
    var dismissedProtocol: String
        get() = prefs.getString("dismissed_protocol", null).orEmpty()
        set(value) = prefs.edit().putString("dismissed_protocol", value).apply()

    /** 0 = 跟隨系統，1 = 淺色，2 = 深色（見 `ThemeMode`）。 */
    var themeMode: Int
        get() = themeModeState.intValue
        set(value) {
            themeModeState.intValue = value
            prefs.edit().putInt("theme_mode", value).apply()
        }

    /** 後台多任務隱私防窺（FLAG_SECURE：隱藏多任務縮略圖 / 禁止截屏）。 */
    var privacySecure: Boolean
        get() = privacySecureState.value
        set(value) {
            privacySecureState.value = value
            prefs.edit().putBoolean("privacy_secure", value).apply()
        }

    val privacySecureState = androidx.compose.runtime.mutableStateOf(
        prefs.getBoolean("privacy_secure", false),
    )

    /** 供主题实时切换读取的快照状态（改它就会重组，不需要 recreate）。 */
    val themeModeState = androidx.compose.runtime.mutableIntStateOf(
        prefs.getInt("theme_mode", 0),
    )

    companion object {
        @Volatile
        private var instance: AppPrefs? = null

        fun of(context: Context): AppPrefs =
            instance ?: synchronized(this) {
                instance ?: AppPrefs(context.applicationContext).also { instance = it }
            }
    }
}
