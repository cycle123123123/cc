package com.jmreader.ui.search

import android.content.ClipboardManager
import android.content.Context

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository
import com.jmreader.data.local.ContentFilter
import com.jmreader.data.model.AlbumBrief
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.common.PagedList
import com.jmreader.ui.components.AlbumGrid
import com.jmreader.ui.components.CategoryChips
import com.jmreader.ui.components.ErrorState
import com.jmreader.ui.components.SortChips
import com.jmreader.ui.components.loadWorkCategories
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosGroupedBg
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.IosLabelSecondary
import com.jmreader.ui.theme.IosSearchBg

import kotlinx.coroutines.launch
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    repo: JmRepository,
    state: AlbumQueryState,
    onBack: () -> Unit,
    onOpen: (Long) -> Unit,
    initialQuery: String = "",
) {
    val scope = rememberCoroutineScope()
    val container = LocalAppContainer.current
    val searchHistory = container.searchHistory
    val recent by searchHistory.keywords.collectAsState()
    val blockRules by container.contentFilter.rules.collectAsState()

    // 剪贴板车号：只在进入页面时读一次，识别到才提示，不打扰
    val context = LocalContext.current
    var clipboardId by remember { mutableStateOf<Long?>(null) }
    var clipboardDismissed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val raw = clipboard?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
        val id = raw?.let(::extractJmId)
        if (id != null && id != parseJmId(state.query)) clipboardId = id
    }

    // The overlay owns the active pager, so returning from detail keeps its results and scroll position.
    // This empty pager is only used before the first submitted search.
    val emptyPaged = remember(state) {
        PagedList<AlbumBrief>(keyOf = { it.id }) { PageResult(emptyList(), 0) }
    }
    val paged = state.paged ?: emptyPaged
    val albums = paged.items

    // 屏蔽过滤由 AlbumGrid 内部完成，这里只算计数，文案与数字语义保持不变。
    val hiddenCount = remember(albums, blockRules) {
        albums.count { ContentFilter.matches(it, blockRules) }
    }

    fun draftParameters() = SearchParameters(
        query = state.query.trim(),
        category = state.category,
        order = state.order,
    )

    suspend fun runSearch(parameters: SearchParameters) {
        if (parameters.query.isBlank()) return

        // Ignore only a duplicate submission. A changed query or filter gets a new pager even while
        // the old request is running, so the old response cannot append into the new result set.
        val activePager = state.paged
        if (activePager?.loading == true && state.submittedSearch?.parameters == parameters) return

        val nextPager = pagedListForSearch(
            parameters = parameters,
            keyOf = { it.id },
        ) { submitted, page ->
            val result = repo.search(
                query = submitted.query,
                page = page,
                category = submitted.category,
                order = submitted.order,
            )
            PageResult(items = result.content, total = result.total)
        }
        val submission = state.beginSearch(parameters, nextPager)
        nextPager.refresh()
        if (state.isCurrentSearch(submission) && nextPager.error == null) {
            state.searched = true
            searchHistory.add(parameters.query)
        }
    }

    suspend fun submitDraftSearch() {
        runSearch(draftParameters())
    }

    suspend fun searchWithCurrentFilters() {
        runSearch(state.parametersForFilterChange() ?: draftParameters())
    }

    suspend fun retrySubmittedSearch() {
        runSearch(state.parametersForRetry() ?: draftParameters())
    }

    LaunchedEffect(Unit) {
        if (!state.started) {
            state.started = true
            if (initialQuery.isNotBlank()) {
                state.query = initialQuery
                submitDraftSearch()
            }
        }
    }

    LaunchedEffect(Unit) {
        if (state.categories.isEmpty()) {
            state.categories = loadWorkCategories(repo)
        }
        if (state.hotBlocks.isEmpty()) {
            runCatchingCancellable { repo.categories() }.onSuccess { state.hotBlocks = it.blocks }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IosGroupedBg)
            .statusBarsPadding(),
    ) {
        // iOS App Store 搜索栏：浅灰圆角搜索框 + 右侧蓝色「取消」按钮
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(IosSearchBg)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = null,
                    tint = IosLabelSecondary,
                    modifier = Modifier.size(18.dp),
                )
                Box(
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                ) {
                    if (state.query.isEmpty()) {
                        Text(
                            text = "搜尋作品、作者、車號…",
                            fontSize = 14.sp,
                            color = IosLabelSecondary,
                        )
                    }
                    BasicTextField(
                        value = state.query,
                        onValueChange = { state.query = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            fontSize = 14.sp,
                            color = IosLabelPrimary,
                        ),
                        cursorBrush = SolidColor(IosBlue),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { scope.launch { submitDraftSearch() } }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (state.query.isNotEmpty()) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "清除",
                        tint = IosLabelSecondary,
                        modifier = Modifier
                            .size(16.dp)
                            .clickable { state.query = "" },
                    )
                }
            }
            if (state.query.isNotBlank()) {
                TextButton(onClick = { scope.launch { submitDraftSearch() } }) {
                    Text("搜尋", color = IosBlue, fontWeight = FontWeight.SemiBold)
                }
            }
            TextButton(onClick = onBack) {
                Text("取消", color = IosBlue, fontWeight = FontWeight.Medium)
            }
        }

        // 车号直达：搜索框里输入 4~7 位数字（可带 JM 前缀）就置顶一张卡片
        parseJmId(state.query)?.let { directId ->
            DirectIdCard(
                id = directId,
                onOpen = {
                    searchHistory.add("JM$directId")
                    onOpen(directId)
                },
            )
        }

        // 剪贴板识别到车号时的轻量提示
        val clipId = clipboardId
        if (clipId != null && !clipboardDismissed && clipId != parseJmId(state.query)) {
            ClipboardIdHint(
                id = clipId,
                onOpen = {
                    searchHistory.add("JM$clipId")
                    onOpen(clipId)
                },
                onDismiss = { clipboardDismissed = true },
            )
        }

        if (state.searched) {
            CategoryChips(
                categories = state.categories,
                selected = state.category,
                onSelect = { slug ->
                    if (slug != state.category) {
                        state.category = slug
                        scope.launch { searchWithCurrentFilters() }
                    }
                },
            )
            SortChips(
                selected = state.order,
                onSelect = { value ->
                    if (value != state.order) {
                        state.order = value
                        scope.launch { searchWithCurrentFilters() }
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
                    onRetry = { scope.launch { retrySubmittedSearch() } },
                )

                !state.searched -> Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    if (recent.isNotEmpty()) {
                        val shape = RoundedCornerShape(14.dp)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(IosCardWhite)
                                .border(0.5.dp, IosHairline, shape)
                                .padding(14.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "最近搜尋",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = IosLabelPrimary,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "清空",
                                    fontSize = 13.sp,
                                    color = IosBlue,
                                    modifier = Modifier.clickable { searchHistory.clear() },
                                )
                            }
                            FlowRow(
                                modifier = Modifier.padding(top = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                recent.forEach { keyword ->
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(IosGroupedBg)
                                            .clickable {
                                                state.query = keyword
                                                scope.launch { submitDraftSearch() }
                                            }
                                            .padding(horizontal = 12.dp, vertical = 6.dp),
                                    ) {
                                        Text(keyword, fontSize = 13.sp, color = IosLabelPrimary)
                                    }
                                }
                            }
                        }
                    }

                    state.hotBlocks.forEach { block ->
                        if (block.content.isNotEmpty()) {
                            val shape = RoundedCornerShape(14.dp)
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(shape)
                                    .background(IosCardWhite)
                                    .border(0.5.dp, IosHairline, shape)
                                    .padding(14.dp),
                            ) {
                                Text(
                                    text = block.title,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = IosLabelPrimary,
                                )
                                FlowRow(
                                    modifier = Modifier.padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    block.content.take(12).forEach { tag ->
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(IosGroupedBg)
                                                .clickable {
                                                    state.query = tag
                                                    scope.launch { submitDraftSearch() }
                                                }
                                                .padding(horizontal = 12.dp, vertical = 6.dp),
                                        ) {
                                            Text(tag, fontSize = 13.sp, color = IosBlue, fontWeight = FontWeight.Medium)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (recent.isEmpty() && state.hotBlocks.isEmpty()) {
                        Text(
                            text = "輸入關鍵字開始搜尋",
                            color = IosLabelSecondary,
                            modifier = Modifier.fillMaxWidth().padding(top = 48.dp),
                        )
                    }
                }

                albums.isEmpty() -> Text(
                    text = "沒有找到相關作品",
                    color = IosLabelSecondary,
                    modifier = Modifier.align(Alignment.Center),
                )

                else -> AlbumGrid(
                    repo = repo,
                    albums = albums,
                    onOpen = onOpen,
                    modifier = Modifier.fillMaxSize(),
                    state = state.gridState,
                    loading = paged.loading,
                    error = paged.error,
                    hasMore = paged.hasMore,
                    onLoadMore = {
                        scope.launch {
                            if (state.paged === paged) paged.loadMore()
                        }
                    },
                    header = {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Text(
                                text = if (hiddenCount > 0) {
                                    "共 ${paged.total} 個結果 · 已屏蔽 $hiddenCount 項"
                                } else {
                                    "共 ${paged.total} 個結果"
                                },
                                fontSize = 12.sp,
                                color = IosLabelSecondary,
                            )
                        }
                    },
                )
            }
        }
    }
}

/** 「直達作品 JMxxxx」置顶卡片。 */
@Composable
private fun DirectIdCard(id: Long, onOpen: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp)
            .clip(shape)
            .background(IosCardWhite)
            .border(0.5.dp, IosHairline, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = "直達作品 JM$id",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = IosLabelPrimary,
            )
            Text(
                text = "不必搜尋，直接打開這個車號",
                fontSize = 12.sp,
                color = IosLabelSecondary,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(IosBlue)
                .clickable(onClick = onOpen)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text(
                text = "立即打開 ›",
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
        }
    }
}

/** 剪贴板车号的轻量提示条，点右侧 × 可关闭。 */
@Composable
private fun ClipboardIdHint(id: Long, onOpen: () -> Unit, onDismiss: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(IosSearchBg)
            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "剪貼簿檢測到 JM$id · 點此打開",
            fontSize = 12.sp,
            color = IosBlue,
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onOpen),
        )
        Icon(
            Icons.Filled.Close,
            contentDescription = "關閉提示",
            tint = IosLabelSecondary,
            modifier = Modifier
                .size(16.dp)
                .clickable(onClick = onDismiss),
        )
    }
}
