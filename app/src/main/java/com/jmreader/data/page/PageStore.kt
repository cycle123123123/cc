package com.jmreader.data.page

import android.graphics.Bitmap
import android.util.LruCache

import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
/**
 * 阅读器页缓存：内存 LRU + 同一页共享加载 + 受限预取调度。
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

    private val cache = object : LruCache<Int, Bitmap>(minOf(CACHE_BYTES.toLong(), Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }
    private val loads = PageLoads(
        scope = scope,
        cached = cache::get,
        cache = { page, bitmap -> cache.put(page, bitmap) },
        maxConcurrent = MAX_CONCURRENT_LOADS,
        maxPrefetch = PREFETCH_PARALLELISM,
        onDiscard = { bitmap ->
            if (!bitmap.isRecycled) bitmap.recycle()
        },
    )

    fun cached(page: Int): Bitmap? = cache.get(page)

    suspend fun load(url: String, page: Int): Bitmap? = loads.load(page) { fetchPage(url, page) }

    fun prefetch(pages: List<Pair<String, Int>>) {
        loads.updatePrefetch(
            pages.map { (url, page) ->
                page to suspend { fetchPage(url, page) }
            }
        )
    }

    fun close() {
        loads.close()
        scope.cancel()
        cache.evictAll()
    }

    private suspend fun fetchPage(url: String, page: Int): Bitmap? =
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

    private companion object {
        /** 内存里同时保留的位图上限（约 3~4 页 1080 宽的漫画页）。 */
        const val CACHE_BYTES = 48 * 1024 * 1024

        /** 取页 + 解码总并发上限（为前台可见页预留 2 个容量）。 */
        const val MAX_CONCURRENT_LOADS = 4

        /** 纯预取并发上限：避免快速翻页时后台抢占全部解码与网络槽位。 */
        const val PREFETCH_PARALLELISM = 2
    }
}
