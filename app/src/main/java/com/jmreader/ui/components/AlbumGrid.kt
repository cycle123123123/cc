package com.jmreader.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

import com.jmreader.data.JmRepository
import com.jmreader.data.local.BlockRules
import com.jmreader.data.local.ContentFilter
import com.jmreader.data.local.metaBadge
import com.jmreader.data.local.metaTopBadge
import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.OnBottomReached
import com.jmreader.ui.navigation.BottomBarMetrics
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosPink
/** 按作品 ID 稳定去重并保留首项，供 Lazy 列表在 UI 边界规避重复 key。 */
internal fun distinctAlbumsById(albums: List<AlbumBrief>): List<AlbumBrief> {
    if (albums.size <= 1) return albums
    val seen = HashSet<String>((albums.size / 0.75f).toInt() + 1)
    var result: ArrayList<AlbumBrief>? = null
    for (i in albums.indices) {
        val album = albums[i]
        if (!seen.add(album.id)) {
            if (result == null) {
                result = ArrayList<AlbumBrief>(albums.size - 1)
                for (j in 0 until i) {
                    result.add(albums[j])
                }
            }
        } else if (result != null) {
            result.add(album)
        }
    }
    return result ?: albums
}

/** 先执行屏蔽过滤再按 ID 稳定保留首项，保持屏蔽语义与角标/列表 key 一致。 */
internal fun visibleAlbums(
    albums: List<AlbumBrief>,
    rules: BlockRules,
    applyBlockFilter: Boolean = true,
): List<AlbumBrief> {
    val filtered = if (applyBlockFilter) albums.filterNot { ContentFilter.matches(it, rules) } else albums
    return distinctAlbumsById(filtered)
}

/**
 * 全站统一的 3 列作品网格：屏蔽过滤、角标、触底自动加载、底部 loading / 重试。
 * 各屏特有的顶部内容用 [header] 传入（首页的继续阅读/分区横滑、搜索计数等）。
 */
@Composable
fun AlbumGrid(
    repo: JmRepository,
    albums: List<AlbumBrief>,
    onOpen: (Long) -> Unit,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    loading: Boolean = false,
    error: String? = null,
    hasMore: Boolean = false,
    onLoadMore: (() -> Unit)? = null,
    pagingOwner: Any? = null,
    onLongClick: ((AlbumBrief) -> Unit)? = null,
    applyBlockFilter: Boolean = true,
    showMeta: Boolean = true,
    showTopBadge: Boolean = showMeta,
    compact: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = BottomBarMetrics.ContentInset),
    ranks: Map<String, Int> = emptyMap(),
    header: LazyGridScope.() -> Unit = {},
) {
    val container = LocalAppContainer.current
    val rules by container.contentFilter.rules.collectAsState()
    val shown = remember(albums, rules, applyBlockFilter) {
        visibleAlbums(albums, rules, applyBlockFilter)
    }
    val shownIds = remember(shown, showMeta) {
        if (showMeta) shown.mapTo(HashSet(shown.size)) { it.id } else emptySet()
    }

    BindGridAlbumMeta(
        repo = repo,
        state = state,
        albumIds = shownIds,
        enabled = showMeta,
    )

    if (onLoadMore != null && shown.isNotEmpty()) {
        OnBottomReached(
            gridState = state,
            enabled = !loading && error == null && hasMore,
            owner = pagingOwner,
            onLoadMore = onLoadMore,
        )
    }

    LazyVerticalGrid(
        state = state,
        columns = GridCells.Fixed(3),
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier,
    ) {
        header()
        if (albums.isNotEmpty() && shown.isEmpty() && !loading && error == null) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    if (hasMore && onLoadMore != null) {
                        Button(onClick = onLoadMore) { Text("本頁已全部屏蔽，載入下一頁") }
                    } else Text("全部結果已被屏蔽")
                }
            }
        }

        items(items = shown, key = { it.id }) { album ->
            val id = album.id
            val meta = if (showMeta) rememberAlbumMeta(id) else null
            AlbumCard(
                repo = repo,
                album = album,
                onClick = { id.toLongOrNull()?.let(onOpen) },
                onLongClick = onLongClick?.let { callback -> { callback(album) } },
                badge = if (showMeta) metaBadge(meta) else null,
                topBadge = ranks[id]?.let { "#$it" } ?: if (showTopBadge) metaTopBadge(meta) else null,
                onVisible = null,
                compact = compact,
            )
        }

        if (onLoadMore != null && (loading || error != null)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (loading) {
                        CircularProgressIndicator(color = IosBlue, strokeWidth = 2.5.dp)
                    } else {
                        Button(
                            onClick = onLoadMore,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = IosCardWhite,
                                contentColor = IosPink,
                            ),
                            elevation = ButtonDefaults.buttonElevation(defaultElevation = 1.dp),
                        ) {
                            Text("載入失敗，點擊重試", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}
