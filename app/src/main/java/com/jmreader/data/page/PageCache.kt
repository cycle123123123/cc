package com.jmreader.data.page

import com.jmreader.core.AtomicFile
import com.jmreader.core.runCatchingCancellable

import com.jmreader.data.model.JmException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

import java.io.File
import java.util.concurrent.locks.ReentrantLock

import kotlinx.coroutines.CancellationException

/**
 * 阅读页字节缓存：`cacheDir/pages/{cid}/{page}.bin`。
 *
 * 之前这个目录只写不删，看几十话就能堆到几百 MB（系统只会在空间紧张时才清 cache）。
 * 现在：
 * - 总大小超过上限时按「最久未访问」删除，读到某页会更新它的 lastModified 当作访问时间；
 * - 写入先落同目录唯一临时文件再原子发布，避免并发互踩与先删目标造成的读空洞；
 * - 一分钟内最多扫描一次目录，避免每页都遍历文件树。
 */
class PageCache(
    private val root: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val now: () -> Long = System::currentTimeMillis,
) {

    @Volatile
    private var lastPruneAt = 0L

    // 锁顺序固定为 pruneLock -> dirLock；publishLock 为叶子锁。
    private val pruneLock = ReentrantLock()
    private val dirLock = Any()
    private val activeTemps = mutableSetOf<File>()
    private val publishLock = Any()

    fun file(cid: Long, page: Int): File = File(dir(cid), "$page.bin")

    fun read(cid: Long, page: Int): ByteArray? = runCatchingCancellable {
        val target = file(cid, page)
        if (!target.isFile || target.length() <= 0L) return null
        val bytes = target.readBytes()
        if (bytes.isEmpty()) return null
        target.setLastModified(now())
        bytes
    }.getOrNull()

    internal suspend fun <T> decodeOrFetch(
        cid: Long,
        page: Int,
        fetch: suspend () -> ByteArray,
        decode: suspend (ByteArray) -> T,
    ): T {
        val cached = read(cid, page)
        if (cached != null) {
            try {
                return decode(cached)
            } catch (_: JmException.Parse) {
                // Prefetched or older cache entries can contain an invalid image.
            }
        }
        currentCoroutineContext().ensureActive()
        val bytes = fetch()
        val result = decode(bytes)
        currentCoroutineContext().ensureActive()
        write(cid, page, bytes)
        return result
    }

    fun write(cid: Long, page: Int, bytes: ByteArray): Boolean = writeInternal(cid, page, bytes)

    internal fun writeInternal(
        cid: Long,
        page: Int,
        bytes: ByteArray,
        writeToTemp: (File, ByteArray) -> Unit = { tmp, data -> tmp.writeBytes(data) },
        beforePublish: (File, File) -> Unit = { _, _ -> },
        replace: (File, File) -> Boolean = AtomicFile::replaceFile,
    ): Boolean {
        val chapterDir = dir(cid)
        val target = File(chapterDir, "$page.bin")
        var tmp: File? = null
        var published = false
        val ok = try {
            val staging = synchronized(dirLock) {
                if (!chapterDir.isDirectory && !chapterDir.mkdirs()) return false
                File.createTempFile("page-$page-", TMP_SUFFIX, chapterDir).also { activeTemps.add(it) }
            }
            tmp = staging
            writeToTemp(staging, bytes)
            beforePublish(staging, target)
            published = synchronized(publishLock) {
                replace(staging, target)
            }
            published
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            false
        } finally {
            tmp?.let { file ->
                synchronized(dirLock) {
                    activeTemps.remove(file)
                    if (!published) file.delete()
                }
            }
        }
        if (ok) {
            pruneIfDue()
        }
        return ok
    }

    fun sizeBytes(): Long = runCatchingCancellable { allFiles().sumOf { it.length() } }.getOrDefault(0L)

    fun clear() {
        pruneLock.lock()
        try {
            synchronized(dirLock) {
                runCatchingCancellable {
                    root.deleteRecursively()
                    root.mkdirs()
                }
                lastPruneAt = 0L
            }
        } finally {
            pruneLock.unlock()
        }
    }

    /** 超过上限就删到上限的 90%，避免刚好卡在边界反复扫描。 */
    fun prune(force: Boolean = false) = pruneInternal(force)

    internal fun pruneInternal(
        force: Boolean = false,
        beforeRemoveEmptyDirs: () -> Unit = {},
        afterSnapshot: (List<File>) -> Unit = {},
    ) {
        if (!force && !pruneLock.tryLock()) return
        if (force) pruneLock.lock()
        try {
            val at = now()
            val elapsed = at - lastPruneAt
            if (!force && elapsed in 0 until PRUNE_INTERVAL_MS) return
            lastPruneAt = at

            root.listFiles().orEmpty().forEach { dir ->
                dir.listFiles().orEmpty().forEach { file ->
                    if (file.name.startsWith("page-") && file.name.endsWith(TMP_SUFFIX) &&
                        at - file.lastModified() > 86_400_000L
                    ) synchronized(dirLock) {
                        if (file !in activeTemps && file.isFile) file.delete()
                    }
                }
            }
            val snapshot = allFiles().map { file ->
                CachedFile(file = file, lastModified = file.lastModified(), length = file.length())
            }
            afterSnapshot(snapshot.map { it.file })

            var total = snapshot.sumOf { it.length }
            if (total <= maxBytes) return

            val target = maxBytes * 9 / 10
            for (entry in snapshot.sortedBy { it.lastModified }) {
                if (total <= target) break
                if (entry.file.delete()) total -= entry.length
            }
            beforeRemoveEmptyDirs()
            removeEmptyDirs()
        } finally {
            pruneLock.unlock()
        }
    }

    private fun pruneIfDue() {
        val elapsed = now() - lastPruneAt
        if (elapsed !in 0 until PRUNE_INTERVAL_MS) prune()
    }

    private fun dir(cid: Long): File = File(root, cid.toString())

    private fun allFiles(): List<File> =
        root.listFiles().orEmpty()
            .flatMap { dir -> dir.listFiles().orEmpty().asList() }
            .filter { it.isFile && it.name.endsWith(".bin") }

    private fun removeEmptyDirs() {
        synchronized(dirLock) {
            root.listFiles().orEmpty()
                .filter { it.isDirectory && it.listFiles().orEmpty().isEmpty() }
                .forEach { it.delete() }
        }
    }

    private data class CachedFile(
        val file: File,
        val lastModified: Long,
        val length: Long,
    )

    companion object {
        const val DEFAULT_MAX_BYTES = 200L * 1024 * 1024
        private const val PRUNE_INTERVAL_MS = 60_000L
        private const val TMP_SUFFIX = ".tmp"
    }
}
