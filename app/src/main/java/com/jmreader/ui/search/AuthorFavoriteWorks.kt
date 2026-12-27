package com.jmreader.ui.search

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jmreader.data.JmRepository
import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.components.AlbumGrid
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosLabelSecondary
import java.text.Normalizer
import com.jmreader.core.splitFavoriteAuthors

internal class AuthorFavoritesState {
    var selected by mutableStateOf(false)
    val grid = LazyGridState()
}


private fun authorKey(name: String) =
    Normalizer.normalize(name.trim(), Normalizer.Form.NFKC).lowercase()

internal fun favoritesByAuthor(entries: Collection<AlbumBrief>, author: String): List<AlbumBrief> {
    val key = authorKey(author)
    if (key.isBlank()) return emptyList()
    return entries.filter { album ->
        val names = album.localAuthors.ifEmpty { listOf(album.author) + splitFavoriteAuthors(album.author) }
        names.any { authorKey(it) == key }
    }
}

@Composable
internal fun AuthorFavoriteWorks(
    repo: JmRepository,
    author: String,
    state: AuthorFavoritesState,
    onOpen: (Long) -> Unit,
) {
    val index by LocalAppContainer.current.favoriteCovers.index.collectAsState()
    val member by repo.auth.member.collectAsState()
    val uid = member?.uid
    val matchesAccount = !uid.isNullOrBlank() && index.uid == uid
    val works = remember(index.entries, matchesAccount, author) {
        if (matchesAccount) favoritesByAuthor(index.entries.values, author) else emptyList()
    }
    val ready = matchesAccount && index.catalogReady
    AlbumGrid(
        repo = repo,
        albums = works,
        onOpen = onOpen,
        modifier = Modifier.fillMaxSize(),
        state = state.grid,
        applyBlockFilter = false,
        header = {
            item(span = { GridItemSpan(maxLineSpan) }) {
                when {
                    uid.isNullOrBlank() -> Text("登入後即可查看這位作者的收藏", fontSize = 14.sp, color = IosLabelSecondary)
                    ready && works.isEmpty() -> Text("你還沒有收藏這位作者的作品", fontSize = 14.sp, color = IosLabelSecondary)
                    ready -> Text("已收藏 ${works.size} 部", fontSize = 12.sp, color = IosLabelSecondary)
                    matchesAccount && !index.syncing -> Text("暫時無法讀取收藏，稍後會自動重試", fontSize = 14.sp, color = IosLabelSecondary)
                    else -> Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = IosBlue)
                        Text("正在讀取收藏", modifier = Modifier.padding(start = 8.dp), fontSize = 14.sp, color = IosLabelSecondary)
                    }
                }
            }
        },
    )
}
