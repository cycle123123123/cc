package com.jmreader.ui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow

import com.jmreader.data.JmRepository
import com.jmreader.data.local.AlbumMeta
import com.jmreader.data.local.AlbumMetaCache

import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * 当前组合子树是否处于前台可见屏。
 * 当上层 overlay（搜索、作者作品、详情、阅读器等）盖住底栏 tab 时为 false，
 * 避免底层仍处于组合中的列表继续抢占角标请求队列。
 */
val LocalMetaBadgesActive = compositionLocalOf { true }

/**
 * 按单个作品订阅角标状态，避免全局 map 结构变更触发同屏其它卡片重组。
 * 只订阅不发请求；请求调度由 [BindGridAlbumMeta] / [BindRowAlbumMeta] 按真实视口驱动。
 */
@Composable
fun rememberAlbumMeta(albumId: String): AlbumMeta? {
    val state = remember(albumId) { mutableStateOf(AlbumMetaCache[albumId]) }
    DisposableEffect(albumId) {
        val unsubscribe = AlbumMetaCache.observe(albumId) {
            val latest = AlbumMetaCache[albumId]
            if (state.value != latest) state.value = latest
        }
        onDispose(unsubscribe)
    }
    return state.value
}

/** 根据 [LazyGridState] 的真实可见条目驱动角标调度（忽略预组合/离屏项）。 */
@Composable
fun BindGridAlbumMeta(
    repo: JmRepository,
    state: LazyGridState,
    albumIds: Set<String>,
    enabled: Boolean = true,
) {
    BindAlbumMeta(repo = repo, enabled = enabled, stateKey = state) {
        state.layoutInfo.visibleItemsInfo.mapNotNull { info ->
            (info.key as? String)?.takeIf { it in albumIds }
        }
    }
}

/** 根据 [LazyListState] 的真实可见条目驱动角标调度（用于首页分区横滑）。 */
@Composable
fun BindRowAlbumMeta(
    repo: JmRepository,
    state: LazyListState,
    albumIds: Set<String>,
    enabled: Boolean = true,
) {
    BindAlbumMeta(repo = repo, enabled = enabled, stateKey = state) {
        state.layoutInfo.visibleItemsInfo.mapNotNull { info ->
            (info.key as? String)?.takeIf { it in albumIds }
        }
    }
}

@Composable
private fun BindAlbumMeta(
    repo: JmRepository,
    enabled: Boolean,
    stateKey: Any,
    visibleIds: () -> List<String>,
) {
    if (!enabled) return
    val active = LocalMetaBadgesActive.current
    val consumer = remember(repo) { AlbumMetaCache.newConsumer(repo) }
    val currentVisibleIds by rememberUpdatedState(visibleIds)

    DisposableEffect(consumer) {
        onDispose { consumer.dispose() }
    }

    LaunchedEffect(consumer, stateKey, active) {
        if (!active) {
            consumer.setViewport(active = false, ids = emptyList())
        } else {
            snapshotFlow { currentVisibleIds() }
                .distinctUntilChanged()
                .collect { consumer.setViewport(active = true, ids = it) }
        }
    }
}
