package com.jmreader.ui.library

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.BuildConfig
import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository
import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.Member
import com.jmreader.data.model.userMessage
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.common.PagedList
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.components.AlbumGrid
import com.jmreader.ui.components.IosFilterPill
import com.jmreader.ui.components.IosSegmentedControl
import com.jmreader.ui.navigation.BottomBarMetrics
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosBlueSoft
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.IosLabelSecondary
import com.jmreader.ui.theme.IosPink
import com.jmreader.ui.theme.MotionEaseOut

import kotlinx.coroutines.launch
@Composable
internal fun LibraryContent(
    repo: JmRepository,
    state: LibraryState,
    member: Member,
    isSelected: Boolean,
    onOpen: (Long) -> Unit,
    onHistory: (com.jmreader.data.local.LastRead) -> Unit,
    onDownloads: () -> Unit,
    onBlocks: () -> Unit,
    onStats: () -> Unit,
    onDiagnostics: () -> Unit,
    onClearCache: () -> Unit,
    onCheckUpdate: () -> Unit,
) {
    var tab by state.tab
    var query by state.query
    // 三个子 tab 共用一个滚动状态：切换时**不发** scrollToItem，位置原地不动
    val gridState = state.gridState
    var searchOpen by state.searchOpen

    // 云端收藏夹列表（分页之外的数据，仍由页面维护）
    var folders by state.folders
    var folderId by state.folderId

    val accountSession: Any? = repo.auth.accountSession
    val currentAccount: () -> Any? = { repo.auth.accountSession }
    val emptyPaged = remember(state) {
        PagedList<AlbumBrief>(keyOf = { it.id }) { PageResult(emptyList(), 0) }
    }
    val favoritesPaged = state.activeFavoritesPager(accountSession, folderId) ?: emptyPaged
    val historyPaged = state.activeHistoryPager(accountSession) ?: emptyPaged

    var showFolders by state.showFolders
    var newFolderName by state.newFolderName
    var renameTarget by state.renameTarget
    var renameText by state.renameText
    var moveTarget by state.moveTarget
    val scope = rememberCoroutineScope()
    val container = LocalAppContainer.current
    val toast = rememberToaster()

    // 追更提醒（只查韓漫連載），數字來自本地緩存
    val watchSnapshot = key(member.uid) {
        container.favoriteWatch.snapshot(member.uid).collectAsState().value
    }
    LaunchedEffect(member.uid, accountSession, favoritesPaged, favoritesPaged.items) {
        val items = favoritesPaged.items
        if (items.isNotEmpty()) container.favoriteCovers.observeFavorites(member.uid, accountSession, items)
    }

    val readingHistory = container.readingHistory
    val localHistory by readingHistory.history.collectAsState()
    var showClearHistory by state.showClearHistory
    // 换账号（含登出后再登录）时清空上一个账号的数据，避免看到别人的收藏
    LaunchedEffect(member.uid, accountSession) {
        state.syncAccount(member.uid, accountSession)
    }

    // 只在「收藏夹变了 / 首次进入 / 过了保鲜期」时请求，切回本页不重复拉
    val favoriteChange by repo.favoriteChanges.collectAsState()
    LaunchedEffect(isSelected, member.uid, accountSession, folderId, tab, favoriteChange) {
        if (isSelected && tab == 0) {
            if (state.seenFavoriteChange != favoriteChange) state.favoritesAt = 0
            state.loadFavoritesIfNeeded(
                uid = member.uid,
                accountSession = accountSession,
                currentAccount = currentAccount,
                onAuthError = { repo.auth.clearMember(accountSession) },
                fetch = { page, fid -> repo.favorites(page, fid) },
            )
            if (state.favoritesAt > 0) state.seenFavoriteChange = favoriteChange
        }
    }

    LaunchedEffect(isSelected, member.uid, accountSession, tab) {
        if (isSelected && tab == 1) {
            state.loadHistoryIfNeeded(
                uid = member.uid,
                accountSession = accountSession,
                currentAccount = currentAccount,
                onAuthError = { repo.auth.clearMember(accountSession) },
                fetch = { page -> repo.history(page) },
            )
        }
    }

    // 三個 tab 各自的滚动位置由 gridStates 保留，无需再手动 scrollToItem(0)

    // 本地歷史 tab 不分頁；雲端兩個 tab 各自走 PagedList
    val cloudTab = tab != 2
    val paged = if (tab == 0) favoritesPaged else historyPaged
    val list = if (cloudTab) paged.items else emptyList()
    val shown = remember(list, query) {
        if (query.isBlank()) {
            list
        } else {
            list.filter { it.name.contains(query, true) || it.author.contains(query, true) }
        }
    }
    // 首屏（列表为空）的加载 / 错误 / 空态仍然画在骨架里；触底加载和底部 loading 交给 AlbumGrid
    val firstScreen = cloudTab && shown.isEmpty()

    AlbumGrid(
        repo = repo,
        albums = if (cloudTab) shown else emptyList(),
        onOpen = onOpen,
        modifier = Modifier.fillMaxSize(),
        state = gridState,
        loading = !firstScreen && paged.loading,
        error = if (firstScreen) null else paged.error,
        hasMore = cloudTab && paged.hasMore,
        pagingOwner = paged,
        onLoadMore = if (!cloudTab) null else ({
            val activeTab = tab
            val active = paged
            val expectedSession = accountSession
            scope.launch {
                if (!state.isAccountActive(expectedSession, currentAccount)) return@launch
                val current = when (activeTab) {
                    0 -> state.activeFavoritesPager(expectedSession, state.folderId.value)
                    1 -> state.activeHistoryPager(expectedSession)
                    else -> null
                }
                if (state.tab.intValue == activeTab && current === active) {
                    active.loadMore()
                }
            }
        }),
        onLongClick = if (tab == 0) ({ album: AlbumBrief -> moveTarget = album }) else null,
        applyBlockFilter = false,
        showMeta = false,
        contentPadding = PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp, bottom = BottomBarMetrics.ContentInset),
        header = {
            if (watchSnapshot.updates.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    WatchUpdatesCard(
                        updates = watchSnapshot.updates,
                        onOpen = { id ->
                            container.favoriteWatch.acknowledge(member.uid, id)
                            onOpen(id)
                        },
                        onDismiss = { container.favoriteWatch.clearUpdates(member.uid) },
                    )
                }
            }

            item(span = { GridItemSpan(maxLineSpan) }) {
                AccountCard(
                    member = member,
                    onLogout = { scope.launch { repo.logout() } },
                )
            }

            item(span = { GridItemSpan(maxLineSpan) }) {
                SettingsGroup(
                    onDownloads = onDownloads,
                    onBlocks = onBlocks,
                    onStats = onStats,
                    onDiagnostics = onDiagnostics,
                    onClearCache = onClearCache,
                    onCheckUpdate = onCheckUpdate,
                    versionName = com.jmreader.BuildConfig.VERSION_NAME,
                )
            }

            item(span = { GridItemSpan(maxLineSpan) }) {
                IosSegmentedControl(
                    items = listOf("雲端收藏", "雲端歷史", "本地歷史"),
                    selectedIndex = tab,
                    onSelect = { tab = it },
                )
            }

            if (tab == 2) {
                localHistoryEntries(repo, localHistory, onHistory) { showClearHistory = true }
            } else {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    LazyRow(
                        contentPadding = PaddingValues(0.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (tab == 0) {
                            item {
                                IosFilterPill(
                                    selected = folderId.isBlank(),
                                    label = "全部",
                                    onClick = { folderId = "" },
                                )
                            }
                            items(items = folders, key = { it.fid }) { folder ->
                                IosFilterPill(
                                    selected = folderId == folder.fid,
                                    label = folder.name,
                                    onClick = { folderId = folder.fid },
                                )
                            }
                            item {
                                IosFilterPill(
                                    selected = false,
                                    label = "管理收藏夾",
                                    onClick = { showFolders = true },
                                )
                            }
                        }
                        item {
                            IosFilterPill(
                                selected = searchOpen,
                                label = if (searchOpen) "收起搜尋" else "🔍 篩選",
                                onClick = {
                                    searchOpen = !searchOpen
                                    if (!searchOpen) query = ""
                                },
                            )
                        }
                    }
                }

                item(key = "searchBox", span = { GridItemSpan(maxLineSpan) }) {
                    AnimatedVisibility(
                        visible = searchOpen,
                        enter = expandVertically(tween(180, easing = MotionEaseOut)) + fadeIn(tween(150)),
                        exit = shrinkVertically(tween(150)) + fadeOut(tween(120)),
                    ) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = {
                                Text(
                                    if (tab == 0) "搜尋收藏（已載入 ${favoritesPaged.items.size} 筆）"
                                    else "搜尋歷史（已載入 ${historyPaged.items.size} 筆）",
                                )
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                when {
                    paged.loading && shown.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(color = IosBlue)
                        }
                    }
                    paged.error != null && shown.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = paged.error.orEmpty() + " · 點擊重試",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().clickable { scope.launch { paged.refresh() } }.padding(vertical = 48.dp),
                        )
                    }
                    shown.isEmpty() -> item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = when {
                                    query.isNotBlank() -> "沒有符合的結果"
                                    tab == 0 -> "收藏夾還沒有作品"
                                    else -> "還沒有閱讀記錄"
                                },
                                fontSize = 14.sp,
                                color = IosLabelSecondary,
                            )
                        }
                    }
                }
            }
        },
    )

    FolderManageDialog(
        visible = showFolders,
        folders = folders,
        newName = newFolderName,
        onNewNameChange = { newFolderName = it },
        onAdd = { name ->
            val sessionAtStart = accountSession
            scope.launch {
                runCatchingCancellable { repo.addFavoriteFolder(name) }
                    .onSuccess {
                        if (state.isAccountActive(sessionAtStart, currentAccount)) {
                            newFolderName = ""
                            state.refreshActiveFavorites(sessionAtStart, currentAccount)
                        }
                    }
                    .onFailure { toast(it.userMessage()) }
            }
        },
        onRenameClick = { folder ->
            renameTarget = folder
            renameText = folder.name
        },
        onDeleteClick = { folder ->
            val sessionAtStart = accountSession
            scope.launch {
                runCatchingCancellable { repo.deleteFavoriteFolder(folder.fid) }
                    .onSuccess {
                        state.onFavoriteFolderDeleted(
                            deletedFid = folder.fid,
                            expectedSession = sessionAtStart,
                            currentAccount = currentAccount,
                        )
                    }
                    .onFailure { toast(it.userMessage()) }
            }
        },
        onDismiss = { showFolders = false },
    )

    FolderRenameDialog(
        folder = renameTarget,
        text = renameText,
        onTextChange = { renameText = it },
        onConfirm = { name ->
            val folder = renameTarget ?: return@FolderRenameDialog
            val sessionAtStart = accountSession
            scope.launch {
                runCatchingCancellable { repo.renameFavoriteFolder(folder.fid, name) }
                    .onSuccess {
                        if (state.isAccountActive(sessionAtStart, currentAccount)) {
                            renameTarget = null
                            state.refreshActiveFavorites(sessionAtStart, currentAccount)
                        }
                    }
                    .onFailure { toast(it.userMessage()) }
            }
        },
        onDismiss = { renameTarget = null },
    )

    moveTarget?.let { album ->
        MoveToFolderDialog(
            folders = folders,
            onPick = { folder ->
                val aid = album.id.toLongOrNull()
                moveTarget = null
                if (aid != null) {
                    val sessionAtStart = accountSession
                    scope.launch {
                        runCatchingCancellable { repo.moveFavorite(folder.fid, aid) }
                            .onSuccess {
                                if (state.isAccountActive(sessionAtStart, currentAccount)) {
                                    toast("已移動到 ${folder.name}")
                                    state.refreshActiveFavorites(sessionAtStart, currentAccount)
                                }
                            }
                            .onFailure { toast(it.userMessage()) }
                    }
                }
            },
            onDismiss = { moveTarget = null },
        )
    }

    LocalHistoryClearDialog(
        visible = showClearHistory,
        count = localHistory.size,
        onDismiss = { showClearHistory = false },
        onConfirm = {
            readingHistory.clear()
            showClearHistory = false
        },
    )
}

/**
 * 已登入的帳號卡：和未登入的登入提示卡同一套視覺
 * （12dp 圓角白卡、40dp 圓形頭像位、16/12sp 兩行文字）。
 */
@Composable
private fun AccountCard(
    member: Member,
    onLogout: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(IosCardWhite)
            .border(0.5.dp, IosHairline, shape)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(IosBlueSoft),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = member.username.take(1).uppercase().ifBlank { "J" },
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = IosBlue,
            )
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(
                text = member.username.ifBlank { "已登入" },
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = IosLabelPrimary,
            )
            Text(
                text = "UID ${member.uid} · 收藏 ${member.totalFavorites} · Lv.${member.level}",
                fontSize = 12.sp,
                color = IosLabelSecondary,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        Box(
            modifier = Modifier
                .clip(CircleShape)
                .clickable(onClick = onLogout)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = "登出",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = IosPink,
            )
        }
    }
}
