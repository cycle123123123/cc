package com.jmreader.ui.search

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import com.jmreader.data.JmRepository
import com.jmreader.data.local.ContentFilter
import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.common.PagedList
import com.jmreader.ui.components.AlbumGrid
import com.jmreader.ui.theme.IosLabelSecondary
import kotlinx.coroutines.launch

@Composable
internal fun rememberAlbumQueryPager(state: AlbumQueryState): PagedList<AlbumBrief> =
    state.paged ?: remember(state) {
        PagedList<AlbumBrief>(keyOf = { it.id }) { PageResult(emptyList(), 0) }
    }

internal suspend fun AlbumQueryState.refreshSearch(
    repo: JmRepository,
    parameters: SearchParameters,
): Boolean {
    if (paged?.loading == true && submittedSearch?.parameters == parameters) return false
    val pager = pagedListForSearch(parameters, keyOf = { it.id }) { submitted, page ->
        val result = repo.search(submitted.query, page, submitted.category, submitted.order)
        PageResult(items = result.content, total = result.total)
    }
    val submission = beginSearch(parameters, pager)
    return pager.refresh() && isCurrentSearch(submission)
}

@Composable
internal fun AlbumQueryResults(
    repo: JmRepository,
    state: AlbumQueryState,
    pager: PagedList<AlbumBrief>,
    onOpen: (Long) -> Unit,
    summary: String,
) {
    val scope = rememberCoroutineScope()
    val rules by LocalAppContainer.current.contentFilter.rules.collectAsState()
    val albums = pager.items
    val hidden = remember(albums, rules) { albums.count { ContentFilter.matches(it, rules) } }
    AlbumGrid(
        repo = repo,
        albums = albums,
        onOpen = onOpen,
        modifier = Modifier.fillMaxSize(),
        state = state.gridState,
        loading = pager.loading,
        error = pager.error,
        hasMore = pager.hasMore,
        onLoadMore = { scope.launch { if (state.paged === pager) pager.loadMore() } },
        header = {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    text = if (hidden > 0) "$summary · 已屏蔽 $hidden 項" else summary,
                    fontSize = 12.sp,
                    color = IosLabelSecondary,
                )
            }
        },
    )
}
