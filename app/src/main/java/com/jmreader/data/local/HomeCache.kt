package com.jmreader.data.local

import com.jmreader.core.AtomicFile
import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.model.AlbumBrief

import java.io.File
import java.util.concurrent.atomic.AtomicLong

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
/**
 * 首页「最新上架」的本地快照：冷启动先垫一份旧数据，避免一直转圈。
 *
 * - 文件读写与 JSON 编解码全部在 [ioDispatcher] 上执行，避免阻塞主线程；
 * - 写入通过 [AtomicFile] 原子替换，并由 [writeMutex] 串行化；
 * - 通过单调 [version] 拒绝晚到的旧网络响应覆盖较新的磁盘快照。
 */
internal class HomeCache(
    private val dir: File,
    private val json: Json,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val writeFile: (File, ByteArray) -> Unit = AtomicFile::writeBytes,
) {

    private val file: File get() = File(dir, FILE_NAME)
    private val versionCounter = AtomicLong(0L)
    private val writeMutex = Mutex()
    private var highestVersion: Long = Long.MIN_VALUE

    fun nextVersion(): Long = versionCounter.incrementAndGet()

    suspend fun load(): List<AlbumBrief>? = withContext(ioDispatcher) {
        runCatchingCancellable {
            val f = file
            if (!f.exists()) return@runCatchingCancellable null
            val text = f.readText(Charsets.UTF_8)
            json.decodeFromString(ListSerializer(AlbumBrief.serializer()), text)
        }.getOrNull()
    }

    suspend fun save(
        list: List<AlbumBrief>,
        version: Long = nextVersion(),
    ): Boolean = withContext(ioDispatcher) {
        writeMutex.withLock {
            if (version <= highestVersion) return@withLock false
            // Advance before writing so an older in-flight response cannot regress the snapshot
            // even if this newer write hits a transient I/O error.
            highestVersion = version
            runCatchingCancellable {
                val encoded = json.encodeToString(ListSerializer(AlbumBrief.serializer()), list)
                writeFile(file, encoded.toByteArray(Charsets.UTF_8))
            }.isSuccess
        }
    }

    internal companion object {
        const val FILE_NAME = "home_cache.json"
    }
}
