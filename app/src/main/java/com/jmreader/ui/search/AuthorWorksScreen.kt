package com.jmreader.ui.search

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import com.jmreader.ui.components.IosSegmentedControl
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp

import com.jmreader.data.JmRepository
import com.jmreader.ui.components.CategoryChips
import com.jmreader.ui.components.ErrorState
import com.jmreader.ui.components.IosNavigationBar
import com.jmreader.ui.components.SortChips
import com.jmreader.ui.components.loadWorkCategories
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosGroupedBg
import com.jmreader.ui.theme.IosLabelSecondary
import com.jmreader.ui.theme.MotionEaseOut

import kotlinx.coroutines.launch
@Composable
fun AuthorWorksScreen(
    repo: JmRepository,
    authorName: String,
    state: AlbumQueryState,
    onBack: () -> Unit,
    onOpen: (Long) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val favorites = state.authorFavorites

    val paged = rememberAlbumQueryPager(state)
    val albums = paged.items

    fun currentParameters() = SearchParameters(
        query = authorName,
        category = state.category,
        order = state.order,
    )

    suspend fun runSearch(parameters: SearchParameters) {
        state.refreshSearch(repo, parameters)
    }

    LaunchedEffect(authorName) {
        if (!state.started) {
            state.started = true
            runSearch(currentParameters())
        }
        if (state.categories.isEmpty()) {
            state.categories = loadWorkCategories(repo)
        }
    }

    Scaffold(
        containerColor = IosGroupedBg,
        topBar = { IosNavigationBar(title = authorName, onBack = onBack) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            IosSegmentedControl(
                items = listOf("作品", "已收藏"),
                selectedIndex = if (favorites.selected) 1 else 0,
                onSelect = { favorites.selected = it == 1 },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            Crossfade(
                targetState = favorites.selected,
                animationSpec = tween(150, easing = MotionEaseOut),
                label = "authorTab",
            ) { showFavorites ->
                if (showFavorites) {
                    AuthorFavoriteWorks(repo, authorName, favorites, onOpen)
                } else {
                    Column(Modifier.fillMaxSize()) {
                        if (albums.isNotEmpty() || state.category.isNotBlank()) {
                            CategoryChips(
                                categories = state.categories,
                                selected = state.category,
                                onSelect = { slug ->
                                    if (slug != state.category) {
                                        state.category = slug
                                        scope.launch { runSearch(currentParameters()) }
                                    }
                                },
                            )
                            SortChips(
                                selected = state.order,
                                onSelect = { value ->
                                    if (value != state.order) {
                                        state.order = value
                                        scope.launch { runSearch(currentParameters()) }
                                    }
                                },
                            )
                        }
                        Box(Modifier.fillMaxSize()) {
                            when {
                                paged.loading && albums.isEmpty() ->
                                    CircularProgressIndicator(color = IosBlue, modifier = Modifier.align(Alignment.Center))

                                paged.error != null && albums.isEmpty() -> ErrorState(
                                    message = paged.error!!,
                                    modifier = Modifier.align(Alignment.Center),
                                    onRetry = {
                                        scope.launch { runSearch(state.parametersForRetry() ?: currentParameters()) }
                                    },
                                )

                                albums.isEmpty() -> Text(
                                    text = "沒有找到作品",
                                    color = IosLabelSecondary,
                                    modifier = Modifier.align(Alignment.Center),
                                )

                                else -> AlbumQueryResults(repo, state, paged, onOpen, "共 ${paged.total} 部")
                            }
                        }
                    }
                }
            }
        }
    }
}
