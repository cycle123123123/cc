package com.jmreader.data.page

import android.graphics.Bitmap
import android.util.LruCache

import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository

import java.util.concurrent.ConcurrentHashMap

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
/**
 * 阅读器页缓存：内存 LRU + 同一页共享加载 + 预取。
 * 48MB 大约能放 6~8 页 1080 宽的位图。
 */
class PageStore(
    private val repo: JmRepository,
    private val cid: Long,
    private val aid: Long,
    private val scrambleId: Long,
    private val targetWidth: Int,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefetchGate = Semaphore(PREFETCH_PARALLELISM)
    private val prefetchJobs = ConcurrentHashMap<Int, Job>()

    private val cache = object : LruCache<Int, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }
    private val loads = PageLoads(scope, cache::get) { page, bitmap -> cache.put(page, bitmap) }

    fun cached(page: Int): Bitmap? = cache.get(page)

    suspend fun load(url: String, page: Int): Bitmap? = loads.load(page) {
        runCatchingCancellable {
            repo.loadPage(
                cid = cid,
                page = page,
                url = url,
                aid = aid,
                scrambleId = scrambleId,
                targetWidth = targetWidth,
            )
        }.getOrNull()
    }

    fun prefetch(pages: List<Pair<String, Int>>) {
        // 只保留当前窗口内的预取，快速翻页时把已经翻过去的任务取消掉
        val wanted = pages.mapTo(HashSet()) { it.second }
        for ((page, job) in prefetchJobs.toMap()) {
            if (page !in wanted && prefetchJobs.remove(page, job)) {
                job.cancel()
            }
        }

        for ((url, page) in pages) {
            if (cached(page) != null) continue
            if (prefetchJobs[page]?.isActive == true) continue

            val job = scope.launch {
                prefetchGate.withPermit {
                    load(url, page)
                }
            }
            prefetchJobs[page] = job
            job.invokeOnCompletion { prefetchJobs.remove(page, job) }
        }
    }

    fun close() {
        loads.close()
        scope.cancel()
        prefetchJobs.clear()
        cache.evictAll()
    }

    private companion object {
        /** 内存里同时保留的位图上限（约 3~4 页 1080 宽的漫画页）。 */
        const val CACHE_BYTES = 48 * 1024 * 1024

        /** 预取并发上限：之前是无限制，快速翻页会同时解码几十张 20MB 的位图。 */
        const val PREFETCH_PARALLELISM = 2
    }
}
