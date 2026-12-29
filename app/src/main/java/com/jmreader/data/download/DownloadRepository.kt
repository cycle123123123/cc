package com.jmreader.data.download

import com.jmreader.data.model.ManifestValidation
import com.jmreader.data.model.validateManifest
import com.jmreader.data.model.userMessage
import android.content.Context
import android.graphics.BitmapFactory
import com.jmreader.data.page.PageLoader

import com.jmreader.core.AtomicFile
import com.jmreader.data.JmRepository
import com.jmreader.data.model.ComicRead
import com.jmreader.data.model.PageImage

import java.io.File
import java.io.IOException

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * 下载列表的原子快照：[initialized] 为 false 时表示后台初次扫描尚未完成，
 * UI 不应把空 [tasks] 当成「沒有下載任務」或据此误判章节未下载。
 */
data class DownloadState(
    val tasks: List<DownloadTask> = emptyList(),
    val initialized: Boolean = false,
    val cleanup: Set<Long> = emptySet(),
)

/** 单条入队请求，供批量提交使用。 */
data class DownloadRequest(
    val cid: Long,
    val albumId: Long,
    val title: String,
    val chapterOrder: Int? = null,
    val albumTitle: String = "",
)

/** 单条入队结果：区分「新加入」「已在下载/已完成」与真实写盘失败。 */
sealed interface EnqueueResult {
    data object Added : EnqueueResult
    data object AlreadyExists : EnqueueResult
    data class Failed(val message: String) : EnqueueResult
}

/** 批量入队结果：统计新加入、跳过与失败数量。 */
data class BatchEnqueueResult(
    val added: Int,
    val skipped: Int,
    val failed: Int,
    val errorMessage: String? = null,
)

private class MetaWriteException(cause: Throwable) : RuntimeException(cause)
private class InvalidImageException : RuntimeException()
private class EmptyPageException(page: Int) : RuntimeException("Empty response for page $page")
private class IncompleteDownloadException(message: String) : RuntimeException(message)

/**
 * 离线下载管理。目录结构：
 *   files/downloads/{cid}/meta.json
 *   files/downloads/{cid}/{page}.bin   原始（置乱）图片字节
 *
 * 只存原始字节，阅读时按 scramble_id 还原，和网络路径共用同一套解码逻辑。
 *
 * 没有用 WorkManager：实测在部分设备/模拟器上网络能力未被标记为 VALIDATED，
 * JobScheduler 会一直不调度。这里用应用内协程队列，暂停/继续由 Job 控制；
 * 进程被杀后，下次初始化会把 running/pending 的任务重置为 paused，可手动继续。
 *
 * 初始化采用惰性、一次性后台扫描：构造时不做任何磁盘 IO，也不启动协程；
 * 首次调用 [ensureInitialized] / [awaitReady] 或队列写操作时才在 [ioDispatcher]
 * 上执行一次目录扫描、stale 复位和 `.tmp` 清理，完成后原子发布 [DownloadState]。
 */
class DownloadRepository internal constructor(
    private val root: File,
    private val scope: CoroutineScope,
    private val comicRead: suspend (Long) -> ComicRead,
    private val downloadBytes: suspend (String) -> ByteArray,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val listRootEntries: () -> Array<File> = { root.listFiles() ?: emptyArray() },
    private val afterInitialScan: (suspend () -> Unit)? = null,
    private val deleteDir: (File) -> Boolean = { it.deleteRecursively() },
    private val isDecodableImage: (ByteArray) -> Boolean = { it.isNotEmpty() },
    private val writeMetaFile: (File, String) -> Unit = { file, content -> AtomicFile.writeText(file, content) },
) {

    private val json by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
    // Network requests run concurrently. Ownership, disk writes and their published state
    // share one lock so a canceled worker cannot write after pause, deletion or replacement.
    private val stateLock = Any()
    // Short-lived scheduling lock for initJob and commandTail only.
    // Never acquires stateLock, performs IO, or starts coroutines while held so UI callers
    // entering ensureInitialized/submitCommand never block behind background disk IO.
    private val scheduleLock = Any()
    private val jobs = mutableMapOf<Long, Job>()
    private var initJob: Job? = null
    // 串行化已接受的队列命令，保证点击顺序且不随 UI 退出被取消
    private var commandTail: Job? = null

    /** 「下載全部」時限流：最多同時下 2 話，其餘排隊等許可。 */
    private val chapterGate = Semaphore(MAX_PARALLEL_CHAPTERS)

    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    /**
     * 启动一次性后台初始化（幂等、立即返回、不阻塞调用线程）。
     * 多个调用方共享同一个初始化任务，不会重复扫描目录。
     */
    fun ensureInitialized() {
        startOrGetInitJob()
    }

    /**
     * 等待一次性后台初始化完成。可重复等待；取消单个等待者只会取消该等待者自身的
     * `join()`，不会取消共享的初始化任务。
     */
    suspend fun awaitReady() {
        startOrGetInitJob().join()
    }

    private fun startOrGetInitJob(): Job {
        val (job, shouldStart) = synchronized(scheduleLock) {
            val existing = initJob
            if (existing != null) {
                existing to false
            } else {
                val created = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                    runInitialScan()
                }
                initJob = created
                created to true
            }
        }
        // 在锁外启动，避免 Unconfined 调度器在持锁期间同步执行扫描
        if (shouldStart) job.start()
        return job
    }

    private suspend fun runInitialScan() {
        val cleanup = mutableSetOf<Long>()
        val scanned = try {
            scanAndRecover(cleanup)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        afterInitialScan?.invoke()
        synchronized(stateLock) {
            _state.value = DownloadState(tasks = scanned, initialized = true, cleanup = cleanup)
        }
    }

    private fun scanAndRecover(cleanup: MutableSet<Long>): List<DownloadTask> {
        val entries = runCatching { listRootEntries() }.getOrDefault(emptyArray())
        val loaded = mutableListOf<DownloadTask>()
        for (entry in entries) {
            if (!entry.isDirectory) continue
            // 上次进程被杀可能留下半截 .tmp，启动时清掉；正式文件由原子写保证完整
            runCatching { AtomicFile.cleanupTemp(entry) }
            val meta = runCatching { readMeta(File(entry, META)) }.getOrNull()
            if (meta == null) {
                val id = entry.name.toLongOrNull()
                if (id != null && id > 0 && id.toString() == entry.name &&
                    File(entry, CLEANUP_MARKER).isFile
                ) cleanup.add(id)
                continue
            }
            val task = if (meta.isRunning || meta.status == DownloadTask.STATUS_PENDING) {
                val paused = meta.copy(
                    status = DownloadTask.STATUS_PAUSED,
                    updatedAt = System.currentTimeMillis(),
                    error = null,
                )
                val persisted = try {
                    writeMeta(paused)
                    true
                } catch (_: Throwable) {
                    false
                }
                if (persisted) paused else paused.copy(error = META_WRITE_ERROR)
            } else {
                meta
            }
            loaded.add(task)
        }
        loaded.sortByDescending { it.updatedAt }
        return loaded
    }

    /** 只读查询：先查内存快照；若尚未初始化完成，则直接按路径读单个 meta.json（不做全局扫描）。 */
    fun get(cid: Long): DownloadTask? = readTask(cid)

    private fun readTask(cid: Long): DownloadTask? {
        val snapshot = _state.value
        snapshot.tasks.firstOrNull { it.cid == cid }?.let { return it }
        if (snapshot.initialized) return null
        return runCatching { readMeta(File(dir(cid), META)) }.getOrNull()
    }

    private fun writeMeta(task: DownloadTask) {
        val target = File(dir(task.cid), META)
        // 原子写：meta.json 写到一半被杀会变成坏 JSON，任务会从列表里静默消失
        writeMetaFile(target, json.encodeToString(DownloadTask.serializer(), task))
    }

    /**
     * 先落盘再发布内存快照；写盘失败抛出 [MetaWriteException]，绝不把未持久化的
     * PENDING/RUNNING/DONE 状态发布到内存。
     */
    private fun persistOrThrow(task: DownloadTask): DownloadTask {
        val updated = task.copy(updatedAt = System.currentTimeMillis())
        try {
            writeMeta(updated)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw MetaWriteException(e)
        }
        publishTask(updated)
        return updated
    }

    /**
     * 尝试把非 DONE/非活跃状态（PAUSED/FAILED）写入磁盘并发布到内存。
     * 若写盘失败，保留磁盘原有有效文件，内存发布带错误提示的安全状态。
     */
    private fun tryWriteMetaAndPublish(
        task: DownloadTask,
        errorOnWriteFailure: String = META_WRITE_ERROR,
    ): Boolean {
        check(task.status != DownloadTask.STATUS_DONE) { "Must not publish DONE without persistence" }
        val updated = task.copy(updatedAt = System.currentTimeMillis())
        val persisted = try {
            writeMeta(updated)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        publishTask(if (persisted) updated else updated.copy(error = updated.error ?: errorOnWriteFailure))
        return persisted
    }

    private fun publishTask(task: DownloadTask) {
        // 只更新内存里的列表，避免每下载一页都重扫所有任务的 meta.json（O(n²) IO）
        val current = _state.value
        val next = current.tasks.toMutableList()
        val index = next.indexOfFirst { it.cid == task.cid }
        if (index >= 0) next[index] = task else next.add(task)
        next.sortByDescending { it.updatedAt }
        _state.value = current.copy(tasks = next, cleanup = current.cleanup - task.cid)
    }

    private fun dir(cid: Long): File = File(root, cid.toString())

    /** 写入走原子替换，所以「普通文件存在且非空」可以安全地当作该页已完成；不做全局扫描。 */
    fun readablePage(cid: Long, page: Int, url: String): File? {
        val task = readTask(cid) ?: return null
        if (page !in 1..task.totalPages) return null
        val expected = task.keys.getOrNull(page - 1)
        if (!expected.isNullOrBlank() && !url.startsWith("local://") && expected != imageKey(url)) return null
        return pageFile(cid, page)
    }

    fun pageFile(cid: Long, page: Int): File? {
        if (page <= 0) return null
        val file = File(dir(cid), "$page.bin")
        return if (file.isFile && file.length() > 0) file else null
    }

    private fun countValidPages(cid: Long, totalPages: Int): Int {
        if (totalPages <= 0) return 0
        var count = 0
        for (page in 1..totalPages) {
            if (pageFile(cid, page) != null) count++
        }
        return count
    }

    private fun countDecodablePages(cid: Long, task: DownloadTask): Int =
        (1..task.totalPages).count { page ->
            pageFile(cid, page)?.let { isDecodableImage(it.readBytes()) } == true
        }

    private fun isCompleteOnDisk(cid: Long, task: DownloadTask): Boolean =
        task.totalPages > 0 && countDecodablePages(cid, task) == task.totalPages

    /**
     * 按需校验单个已完成任务的本地页文件完整性（不做全量冷启动扫描）。
     * - 任务不存在、非 DONE 或已有活跃 worker 时原样返回；
     * - 1..totalPages 页文件均可解码时保持 DONE 且不重写 meta.json；
     * - totalPages <= 0 或缺页/无法解码时保留现有有效文件并降级为 FAILED 以便重试。
     */
    suspend fun verifyCompleted(cid: Long): Result<DownloadTask?> {
        val task = submitCommand { readTask(cid)?.takeIf { jobs[cid] == null } }.await()
            ?: return Result.success(readTask(cid))
        if (!task.isDone) return Result.success(task)
        // 解码不占用命令队列。校验期间若发生删除或重新入队，不得把旧结果写给新任务。
        val valid = try {
            withContext(ioDispatcher) { countDecodablePages(cid, task) }
        } catch (e: IOException) {
            return Result.failure(e)
        }
        return submitCommand {
            if (readTask(cid) !== task || jobs[cid] != null) Result.success(readTask(cid))
            else applyVerification(task, valid)
        }.await()
    }

    private fun applyVerification(task: DownloadTask, valid: Int): Result<DownloadTask?> {
        if (task.totalPages > 0 && valid == task.totalPages) return Result.success(task)
        val repaired = task.copy(
            completed = valid,
            status = DownloadTask.STATUS_FAILED,
            error = INCOMPLETE_ERROR,
        )
        val persisted = tryWriteMetaAndPublish(repaired)
        return if (persisted) Result.success(repaired) else Result.failure(Exception(META_WRITE_ERROR))
    }

    /**
     * 将已触发的队列命令提交到仓库 [scope] 执行：UI 等待者取消只会取消自身的 `await()`，
     * 已接受的命令仍会在初始化完成后按提交顺序执行完毕；取消仓库 [scope] 仍会正常取消命令。
     */
    private fun <T> submitCommand(block: () -> T): Deferred<T> {
        val init = startOrGetInitJob()
        val deferred = synchronized(scheduleLock) {
            val previous = commandTail
            val created = scope.async(ioDispatcher, start = CoroutineStart.LAZY) {
                init.join()
                previous?.join()
                synchronized(stateLock) {
                    block()
                }
            }
            commandTail = created
            created
        }
        deferred.invokeOnCompletion {
            synchronized(scheduleLock) {
                if (commandTail === deferred) commandTail = null
            }
        }
        deferred.start()
        return deferred
    }

    suspend fun delete(cid: Long): Result<Unit> =
        submitCommand { deleteLocked(cid) }.await()

    private fun deleteLocked(cid: Long): Result<Unit> {
        jobs.remove(cid)?.cancel()
        val target = dir(cid)
        runCatching { deleteDir(target) }.getOrDefault(false)
        val metaFile = File(target, META)
        var failureMessage: String? = if (target.exists()) DELETE_ERROR else null
        val remaining = if (!target.exists()) {
            null
        } else {
            runCatching { readMeta(metaFile) }.getOrNull()?.let { meta ->
                failureMessage = DELETE_ERROR
                if (meta.isRunning || meta.status == DownloadTask.STATUS_PENDING) {
                    val paused = meta.copy(
                        status = DownloadTask.STATUS_PAUSED,
                        updatedAt = System.currentTimeMillis(),
                        error = null,
                    )
                    val persisted = try {
                        writeMeta(paused)
                        true
                    } catch (_: Throwable) {
                        false
                    }
                    if (persisted) {
                        paused
                    } else {
                        failureMessage = "$DELETE_ERROR；$META_WRITE_ERROR"
                        paused.copy(error = META_WRITE_ERROR)
                    }
                } else {
                    meta
                }
            }
        }
        val current = _state.value
        val next = current.tasks.filterNot { it.cid == cid }.toMutableList()
        if (remaining != null) {
            next.add(remaining)
            next.sortByDescending { it.updatedAt }
        }
        val leftovers = if (target.exists() && remaining == null) {
            // 与旧版无元数据的可续传页区分，只标记用户明确删除过的目录。
            runCatching { File(target, CLEANUP_MARKER).createNewFile() }
            current.cleanup + cid
        } else current.cleanup - cid
        _state.value = DownloadState(tasks = next, initialized = true, cleanup = leftovers)
        return failureMessage?.let { Result.failure(Exception(it)) } ?: Result.success(Unit)
    }

    /** 加入下载队列；区分新加入、已在下载/已完成与本地写盘失败。 */
    suspend fun enqueue(cid: Long, albumId: Long, title: String): EnqueueResult =
        enqueue(DownloadRequest(cid, albumId, title))

    suspend fun enqueue(request: DownloadRequest): EnqueueResult =
        submitCommand { enqueueLocked(request.cid, request.albumId, request.title, request) }.await()

    /** 批量加入下载队列（单次提交，避免 UI 退出中断中段或为每话创建额外协程）。 */
    suspend fun enqueueAll(items: List<DownloadRequest>): BatchEnqueueResult {
        if (items.isEmpty()) return BatchEnqueueResult(added = 0, skipped = 0, failed = 0)
        return submitCommand {
            var added = 0
            var skipped = 0
            var failed = 0
            var errorMessage: String? = null
            for (item in items) {
                when (val result = enqueueLocked(item.cid, item.albumId, item.title, item)) {
                    EnqueueResult.Added -> added++
                    EnqueueResult.AlreadyExists -> skipped++
                    is EnqueueResult.Failed -> {
                        failed++
                        if (errorMessage == null) errorMessage = result.message
                    }
                }
            }
            BatchEnqueueResult(added = added, skipped = skipped, failed = failed, errorMessage = errorMessage)
        }.await()
    }

    private fun enqueueLocked(cid: Long, albumId: Long, title: String, request: DownloadRequest? = null): EnqueueResult {
        val existing = readTask(cid)
        if (jobs[cid] != null) return EnqueueResult.AlreadyExists
        if (existing == null && cid in _state.value.cleanup) return EnqueueResult.Failed("請先在下載管理清理殘留檔案")
        if (existing?.isDone == true) {
            try {
                if (isCompleteOnDisk(cid, existing)) return EnqueueResult.AlreadyExists
            } catch (e: IOException) {
                return EnqueueResult.Failed(e.message ?: INCOMPLETE_ERROR)
            }
        }

        val validCompleted = if (existing != null && existing.totalPages > 0) {
            countValidPages(cid, existing.totalPages)
        } else {
            existing?.completed ?: 0
        }
        val pending = DownloadTask(
            cid = cid,
            albumId = albumId,
            title = title,
            contentId = existing?.contentId,
            chapterOrder = request?.chapterOrder ?: existing?.chapterOrder,
            albumTitle = request?.albumTitle.orEmpty().ifBlank { existing?.albumTitle.orEmpty() },
            totalPages = existing?.totalPages ?: 0,
            scrambleId = existing?.scrambleId ?: 0,
            completed = validCompleted,
            keys = existing?.keys ?: emptyList(),
            status = DownloadTask.STATUS_PENDING,
            error = null,
        )
        return try {
            persistOrThrow(pending)
            start(cid, albumId, title)
            EnqueueResult.Added
        } catch (_: MetaWriteException) {
            // 初次入队写盘失败绝不添加幽灵任务，也不启动无持久记录的 worker；
            // 已有旧记录时保留其可恢复元数据，并标为失败以便重试。
            if (existing != null) {
                val safeCompleted = if (existing.isDone) validCompleted else existing.completed
                publishTask(
                    existing.copy(
                        completed = safeCompleted,
                        status = DownloadTask.STATUS_FAILED,
                        error = META_WRITE_ERROR,
                    ),
                )
            }
            EnqueueResult.Failed(META_WRITE_ERROR)
        }
    }

    suspend fun pause(cid: Long): Result<Unit> = submitCommand {
        jobs.remove(cid)?.cancel()
        val task = readTask(cid)?.takeUnless { it.isDone } ?: return@submitCommand Result.success(Unit)
        val persisted = tryWriteMetaAndPublish(task.copy(status = DownloadTask.STATUS_PAUSED, error = null))
        if (persisted) Result.success(Unit) else Result.failure(Exception(META_WRITE_ERROR))
    }.await()

    suspend fun resume(cid: Long): Result<Unit> = submitCommand {
        val task = readTask(cid) ?: return@submitCommand Result.success(Unit)
        if (jobs[cid] != null) return@submitCommand Result.success(Unit)
        if (task.isDone) {
            try {
                if (isCompleteOnDisk(cid, task)) return@submitCommand Result.success(Unit)
            } catch (e: IOException) {
                return@submitCommand Result.failure(e)
            }
        }
        val validCompleted = if (task.totalPages > 0) countValidPages(cid, task.totalPages) else task.completed
        val pending = task.copy(
            completed = validCompleted,
            status = DownloadTask.STATUS_PENDING,
            error = null,
        )
        try {
            persistOrThrow(pending)
            start(task.cid, task.albumId, task.title)
            Result.success(Unit)
        } catch (_: MetaWriteException) {
            val safeCompleted = if (task.isDone) validCompleted else task.completed
            publishTask(
                task.copy(
                    completed = safeCompleted,
                    status = DownloadTask.STATUS_FAILED,
                    error = META_WRITE_ERROR,
                ),
            )
            Result.failure(Exception(META_WRITE_ERROR))
        }
    }.await()

    /** 断网时用本地元数据构造 ComicRead（IO 线程按路径直读，不触发也不等待全局扫描）。 */
    suspend fun localComicRead(cid: Long): ComicRead? = withContext(ioDispatcher) {
        val task = readTask(cid) ?: return@withContext null
        if (task.totalPages <= 0) return@withContext null
        ComicRead(
            id = task.contentId ?: cid,
            scrambleId = task.scrambleId,
            totalPage = task.totalPages,
            name = task.title,
            // 分条还原依赖原图文件名（md5(aid+文件名)），离线时必须还原来文件名；
            // 旧任务没存 keys，用 5 位页号兜底（站点文件名就是 00001 这种）。
            images = (1..task.totalPages).map { page ->
                val key = task.keys.getOrNull(page - 1)
                    ?: page.toString().padStart(5, '0')
                PageImage(page, "local://$cid/$key")
            },
        )
    }

    private fun start(cid: Long, albumId: Long, title: String) {
        val worker = scope.launch(start = CoroutineStart.LAZY) {
            val owner = currentCoroutineContext().job
            try {
                chapterGate.withPermit {
                    downloadChapter(cid, albumId, title, owner)
                }
            } catch (_: CancellationException) {
                finishFailedWorker(cid, owner, DownloadTask.STATUS_PAUSED)
            } catch (e: Exception) {
                finishFailedWorker(cid, owner, DownloadTask.STATUS_FAILED, error = e.userMessage())
            }
        }
        jobs[cid] = worker
        worker.invokeOnCompletion {
            synchronized(stateLock) { if (jobs[cid] === worker) jobs.remove(cid) }
        }
        worker.start()
    }

    private fun finishFailedWorker(
        cid: Long,
        owner: Job,
        status: String,
        fallbackTask: DownloadTask? = null,
        error: String? = null,
    ) {
        synchronized(stateLock) {
            if (jobs[cid] !== owner) return
            jobs.remove(cid)
            val base = fallbackTask ?: readTask(cid) ?: return
            val safeStatus = if (status == DownloadTask.STATUS_DONE) DownloadTask.STATUS_FAILED else status
            tryWriteMetaAndPublish(base.copy(status = safeStatus, error = error))
        }
    }

    private inline fun writeIfOwned(cid: Long, owner: Job, write: () -> Unit) = synchronized(stateLock) {
        owner.ensureActive()
        if (jobs[cid] !== owner) throw CancellationException()
        write()
    }

    private suspend fun downloadChapter(cid: Long, albumId: Long, title: String, owner: Job) {
        val comic = comicRead(cid)
        val manifest = when (val validation = validateManifest(comic)) {
            is ManifestValidation.Invalid -> {
                val failedTask = synchronized(stateLock) {
                    owner.ensureActive()
                    if (jobs[cid] !== owner) throw CancellationException()
                    val existing = readTask(cid)
                    // 只沿用上一次已保存的清单数据，别用异常响应的页数扫描目录或构造离线章节。
                    val total = existing?.totalPages ?: 0
                    DownloadTask(
                        cid = cid,
                        albumId = albumId,
                        title = title.ifBlank { comic.name.ifBlank { existing?.title.orEmpty() } },
                        contentId = existing?.contentId,
                        chapterOrder = existing?.chapterOrder,
                        albumTitle = existing?.albumTitle.orEmpty(),
                        totalPages = total,
                        scrambleId = existing?.scrambleId ?: 0,
                        completed = countValidPages(cid, total),
                        keys = existing?.keys.orEmpty(),
                        status = DownloadTask.STATUS_FAILED,
                        error = validation.error,
                    )
                }
                finishFailedWorker(cid, owner, DownloadTask.STATUS_FAILED, failedTask, validation.error)
                return
            }
            is ManifestValidation.Valid -> validation
        }
        // 记下每页原图文件名：离线打开时要用它算分条数
        val keys = manifest.pages.map { imageKey(it.image) }
        val previous = readTask(cid)
        // 先移除已换源的旧页，再提交新键。中途退出时旧清单仍能正确重试。
        writeIfOwned(cid, owner) {
            previous?.keys?.forEachIndexed { index, old ->
                val source = manifest.pages.getOrNull(index)?.image
                // 旧版相对文件名未记录可比的远端身份。
                if (old.isNotBlank() && keys.getOrNull(index) != old &&
                    (source == null || source.startsWith("https://") || source.startsWith("http://"))
                ) {
                    val file = pageFile(cid, index + 1)
                    if (file != null && !file.delete()) throw IOException("舊頁無法替換")
                }
            }
        }
        var task = DownloadTask(
            contentId = comic.id.takeIf { it > 0 },
            chapterOrder = previous?.chapterOrder,
            albumTitle = previous?.albumTitle.orEmpty(),
            cid = cid,
            albumId = albumId,
            title = title.ifBlank { comic.name },
            totalPages = manifest.totalPages,
            scrambleId = comic.scrambleId,
            completed = countValidPages(cid, manifest.totalPages),
            keys = keys,
            status = DownloadTask.STATUS_RUNNING,
            error = null,
        )
        var lastAttemptedTask = task
        try {
            writeIfOwned(cid, owner) { persistOrThrow(task) }

            for (page in manifest.pages) {
                owner.ensureActive()
                val existing = pageFile(cid, page.page)
                if (existing != null && isDecodableImage(existing.readBytes())) continue

                val bytes = downloadBytes(page.image)
                if (bytes.isEmpty()) {
                    throw EmptyPageException(page.page)
                }
                owner.ensureActive()
                if (!isDecodableImage(bytes)) throw InvalidImageException()
                writeIfOwned(cid, owner) {
                    AtomicFile.writeBytes(File(dir(cid), "${page.page}.bin"), bytes)
                    val next = task.copy(completed = (task.completed + if (existing == null) 1 else 0).coerceAtMost(task.totalPages))
                    lastAttemptedTask = next
                    persistOrThrow(next)
                    task = next
                }
            }

            writeIfOwned(cid, owner) {
                val validCompleted = countValidPages(cid, task.totalPages)
                if (task.totalPages <= 0 || validCompleted != task.totalPages) {
                    val incomplete = task.copy(
                        completed = validCompleted,
                        status = DownloadTask.STATUS_FAILED,
                        error = INCOMPLETE_ERROR,
                    )
                    lastAttemptedTask = incomplete
                    throw IncompleteDownloadException(INCOMPLETE_ERROR)
                }
                val done = task.copy(
                    completed = validCompleted,
                    status = DownloadTask.STATUS_DONE,
                    error = null,
                )
                lastAttemptedTask = done
                persistOrThrow(done)
                task = done
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: MetaWriteException) {
            finishFailedWorker(cid, owner, DownloadTask.STATUS_FAILED, lastAttemptedTask, META_WRITE_ERROR)
        } catch (_: EmptyPageException) {
            finishFailedWorker(cid, owner, DownloadTask.STATUS_FAILED, lastAttemptedTask, EMPTY_PAGE_ERROR)
        } catch (_: InvalidImageException) {
            finishFailedWorker(cid, owner, DownloadTask.STATUS_FAILED, lastAttemptedTask, INVALID_IMAGE_ERROR)
        } catch (e: IncompleteDownloadException) {
            finishFailedWorker(cid, owner, DownloadTask.STATUS_FAILED, lastAttemptedTask, e.message ?: INCOMPLETE_ERROR)
        } catch (e: Exception) {
            finishFailedWorker(cid, owner, DownloadTask.STATUS_FAILED, lastAttemptedTask, e.userMessage())
        }
    }

    private fun imageKey(url: String): String =
        url.substringBefore('?').substringAfterLast('/').substringBeforeLast('.')

    private fun readMeta(file: File): DownloadTask? =
        if (!file.exists()) null
        else json.decodeFromString(DownloadTask.serializer(), file.readText())

    companion object {
        private const val META = "meta.json"

        internal const val META_WRITE_ERROR = "本地下載狀態保存失敗，請檢查儲存空間後重試"
        private const val CLEANUP_MARKER = ".delete-pending"
        internal const val DELETE_ERROR = "刪除失敗，本地檔案仍保留"
        internal const val INCOMPLETE_ERROR = com.jmreader.data.model.INCOMPLETE_ERROR
        internal const val INVALID_IMAGE_ERROR = "下載的圖片無法解碼，請重試"
        internal const val EMPTY_PAGE_ERROR = "圖片下載結果為空，請重試"
        internal const val EMPTY_MANIFEST_ERROR = com.jmreader.data.model.EMPTY_MANIFEST_ERROR
        internal const val INVALID_MANIFEST_ERROR = com.jmreader.data.model.INVALID_MANIFEST_ERROR

        /** 同時下載的章節數上限，避免「下載全部」一次起幾十個協程。 */
        private const val MAX_PARALLEL_CHAPTERS = 2

        @Volatile
        private var instance: DownloadRepository? = null

        fun of(context: Context): DownloadRepository =
            instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }

        private fun create(context: Context): DownloadRepository {
            val api by lazy { JmRepository.of(context) }
            return DownloadRepository(
                root = File(context.filesDir, "downloads"),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                comicRead = { api.comicRead(it) },
                downloadBytes = { api.downloadBytes(it) },
                isDecodableImage = ::isDecodableDownload,
                ioDispatcher = Dispatchers.IO,
            )
        }
    }
}

private fun isDecodableDownload(bytes: ByteArray): Boolean {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return false
    options.inJustDecodeBounds = false
    options.inSampleSize = PageLoader.computeSampleSize(options.outWidth, options.outHeight, 256)
    val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return false
    image.recycle()
    return true
}
