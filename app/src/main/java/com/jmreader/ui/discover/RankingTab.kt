package com.jmreader.ui.discover

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jmreader.data.JmRepository
import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.components.AlbumGrid
import com.jmreader.ui.components.IosSegmentedControl
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosLabelSecondary
import kotlinx.coroutines.launch

// App 接口把时段编码在排序字段里，单独传网页的 t 参数会被忽略。
internal enum class RankingPeriod(val label: String, val order: String) {
    ALL("總榜", "mv"),
    MONTH("月榜", "mv_m"),
    WEEK("週榜", "mv_w"),
    DAY("日榜", "mv_t"),
}

internal class RankingState {
    var selected by mutableStateOf(RankingPeriod.ALL)
    private val boards = RankingPeriod.entries.associateWith { period ->
        CategoryState().apply {
            slug.value = "single"
            order.value = period.order
        }
    }
    val current get() = boards.getValue(selected)
}

// 屏蔽或去重后仍显示榜单原始名次。
internal fun rankingPositions(albums: List<AlbumBrief>): Map<String, Int> = buildMap {
    albums.forEachIndexed { index, album -> if (album.id !in this) put(album.id, index + 1) }
}

@Composable
internal fun RankingTab(repo: JmRepository, state: RankingState, onOpen: (Long) -> Unit, isActive: Boolean) {
    Column(Modifier.fillMaxSize()) {
        IosSegmentedControl(
            items = RankingPeriod.entries.map { it.label },
            selectedIndex = state.selected.ordinal,
            onSelect = { state.selected = RankingPeriod.entries[it] },
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        key(state.selected) {
            val board = state.current
            val pager = board.paged
            val scope = rememberCoroutineScope()
            suspend fun fetch(params: CategoryParameters, page: Int): PageResult<AlbumBrief> {
                val result = repo.categoryList(params.categoryValue, params.order, page)
                return PageResult(result.content, result.total)
            }
            LaunchedEffect(isActive, board) {
                if (isActive) board.loadIfNeeded(fetch = ::fetch)
            }
            Row(
                Modifier.padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val count = if (pager?.loaded == true) " · 共 ${pager.total} 部" else ""
                Text("單本點閱排行$count", Modifier.weight(1f), fontSize = 12.sp, color = IosLabelSecondary)
                IconButton(
                    onClick = { scope.launch { board.refreshNow(fetch = ::fetch) } },
                    enabled = pager != null && !pager.loading,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(Icons.Filled.Refresh, "刷新", Modifier.size(18.dp), tint = IosBlue)
                }
            }
            if (pager != null) {
                AlbumGrid(
                    repo = repo,
                    albums = pager.items,
                    ranks = remember(pager.items) { rankingPositions(pager.items) },
                    onOpen = onOpen,
                    state = board.gridState,
                    loading = pager.loading,
                    error = pager.error,
                    hasMore = pager.hasMore,
                    onLoadMore = {
                        scope.launch {
                            if (pager.loaded) pager.loadMore() else board.refreshNow(fetch = ::fetch)
                        }
                    },
                )
            }
        }
    }
}
