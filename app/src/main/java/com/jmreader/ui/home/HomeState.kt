package com.jmreader.ui.home

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.AppSetting
import com.jmreader.data.model.PromoteSection
import com.jmreader.ui.common.PagedList
/**
 * 协调首页磁盘快照读取与网络刷新的竞态，防止晚到的缓存读取覆盖已提交的新鲜结果（含空列表）。
 */
internal class HomeCacheGuard {
    private var token = 0L
    private var networkCommitted = false

    fun beginCacheRead(): Long = token

    fun canApplyCache(
        readToken: Long,
        pagerLoaded: Boolean,
        pagerItemsEmpty: Boolean,
    ): Boolean = readToken == token && !networkCommitted && !pagerLoaded && pagerItemsEmpty

    fun onRefreshStarted() {
        token++
    }

    fun onNetworkCommitted() {
        networkCommitted = true
        token++
    }
}

/**
 * 首页状态放在 AppRoot 层保活，避免每次从详情返回都重新加载、丢失滚动位置。
 * 也修掉了「返回后第一次点击没反应」的问题。
 */
class HomeState {
    var update by mutableStateOf<AppSetting?>(null)
    val gridState = LazyGridState()

    /** 「最新上架」的分页状态：实例常驻（HomeState 在 AppRoot 保活），首次进入时懒创建。 */
    var paged: PagedList<AlbumBrief>? = null

    /** 首屏请求返回前的磁盘缓存占位（[PagedList] 不对外暴露 items 写入）。 */
    var cached by mutableStateOf<List<AlbumBrief>>(emptyList())

    /** 上一次成功刷新第一页的时间；0 表示从未加载。 */
    var loadedAt: Long = 0L

    /** 首页顶部的推广位，跟着页面一起保活，切 tab 回来不会消失。 */
    val sections = mutableStateOf<List<PromoteSection>>(emptyList())

    internal val cacheGuard = HomeCacheGuard()
}
