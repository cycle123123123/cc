package com.jmreader.data.net

import com.jmreader.data.model.JmException
import com.jmreader.data.model.ManifestValidation
import com.jmreader.data.model.validateManifest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.jmreader.core.TtlCache
import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository
import com.jmreader.data.local.HomeCache
import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.AlbumDetail
import com.jmreader.data.model.CategoryResponse
import com.jmreader.data.model.ChapterInfo
import com.jmreader.data.model.ComicRead
import com.jmreader.data.model.SearchPage

import kotlinx.serialization.builtins.ListSerializer
/** 按账号会话隔离作品详情缓存：游客为 null，不同登录会话（含同 UID 重登）互不共享。 */
internal data class AlbumCacheKey(
    val session: Any?,
    val albumId: Long,
)

/**
 * 浏览类只读接口：首页、详情、章节、阅读页、搜索、分类。
 * 缓存仍由 [com.jmreader.data.JmRepository] 构造后传入，容量与 TTL 不变。
 */
internal class CatalogApi(
    private val fetcher: ApiFetcher,
    private val albumCache: TtlCache<AlbumCacheKey, AlbumDetail>,
    private val readCache: TtlCache<Long, ComicRead>,
    private val homeCache: HomeCache,
    private val currentAccount: () -> Any? = { null },
) {
    private val albumLock = Any()
    private val albumVersions = mutableMapOf<Long, Long>()

    suspend fun latest(page: Int): List<AlbumBrief> {
        val cacheVersion = if (page == 1) homeCache.nextVersion() else 0L
        val list = fetcher.fetch("latest", mapOf("page" to page.toString()), ListSerializer(AlbumBrief.serializer()))
        if (page == 1) {
            // 缓存写入失败不应影响已成功的网络响应
            runCatchingCancellable { homeCache.save(list, cacheVersion) }
        }
        return list
    }

    /** 冷启动时先用上次的首页数据垫着，避免一直转圈。 */
    suspend fun cachedLatest(): List<AlbumBrief>? = homeCache.load()

    suspend fun album(id: Long): AlbumDetail {
        val (requestSession, startVersion) = synchronized(albumLock) {
            currentAccount() to (albumVersions[id] ?: 0L)
        }
        val key = AlbumCacheKey(requestSession, id)
        albumCache.get(key)?.let { return it }
        val album = fetcher.fetch("album", mapOf("id" to id.toString()), AlbumDetail.serializer())
        synchronized(albumLock) {
            if (currentAccount() === requestSession && (albumVersions[id] ?: 0L) == startVersion) {
                albumCache.put(key, album)
            }
        }
        return album
    }

    /** 收藏/点赞成功后失效对应会话的详情缓存，并推进版本号防止在途旧读取回填旧值。 */
    fun invalidateAlbum(id: Long, expectedSession: Any?) {
        synchronized(albumLock) {
            albumCache.remove(AlbumCacheKey(expectedSession, id))
            if (currentAccount() === expectedSession) {
                albumVersions[id] = (albumVersions[id] ?: 0L) + 1L
            }
        }
    }

    suspend fun chapter(id: Long): ChapterInfo =
        fetcher.fetch("chapter", mapOf("id" to id.toString()), ChapterInfo.serializer())

    suspend fun comicRead(id: Long): ComicRead {
        readCache.get(id)?.let { return it }
        val comic = fetcher.fetch("comic_read", mapOf("id" to id.toString()), ComicRead.serializer())
        val valid = when (val result = validateManifest(comic)) {
            is ManifestValidation.Invalid -> throw JmException.Manifest(result.error)
            is ManifestValidation.Valid -> result
        }
        if (valid.pages.any { it.image.toHttpUrlOrNull() == null }) throw JmException.Parse()
        val normalized = comic.copy(id = comic.id.takeIf { it > 0 } ?: id,
            images = valid.pages, totalPage = valid.totalPages)
        readCache.put(id, normalized)
        return normalized
    }

    /**
     * @param category 分类 slug（同人 doujin / 單本 single / 短篇 short / 韓漫 hanman…），空串表示全部
     * @param order 排序：空=默認，`mv`=最多點閱，`tf`=最多愛心（`mp` 服务端会 500，不用）
     */
    suspend fun search(query: String, page: Int, category: String = "", order: String = ""): SearchPage {
        val params = mutableMapOf("search_query" to query, "page" to page.toString())
        if (category.isNotBlank()) params["c"] = category
        if (order.isNotBlank()) params["o"] = order
        return fetcher.fetch("search", params, SearchPage.serializer())
    }

    private val categoryLock = Mutex()
    private val categoryCache = TtlCache<Unit, CategoryResponse>(1, 60_000)
    suspend fun categories(): CategoryResponse = categoryLock.withLock {
        categoryCache.get(Unit) ?: fetcher.fetch("categories", emptyMap(), CategoryResponse.serializer()).also {
            if (it.categories.any { category -> category.slug.isNotBlank() } && it.blocks.isNotEmpty()) {
                categoryCache.put(Unit, it)
            }
        }
    }

    /** 分类浏览：c = 分类 slug，o = 排序（""/mv/mp/tf/old），page 从 1 开始。 */
    suspend fun categoryList(slug: String, order: String, page: Int): SearchPage {
        val params = mutableMapOf("c" to slug, "page" to page.toString())
        if (order.isNotBlank()) params["o"] = order
        return fetcher.fetch("categories/filter", params, SearchPage.serializer())
    }
}
