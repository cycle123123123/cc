package com.jmreader.ui.detail

import androidx.compose.foundation.layout.imePadding
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import com.jmreader.ui.navigation.DetailCardInset
import com.jmreader.ui.navigation.DetailCoverWidth
import com.jmreader.ui.navigation.detailCoverReveal
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosFillGray
import com.jmreader.ui.theme.IosHairline
import androidx.compose.runtime.State
import android.graphics.Bitmap
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.derivedStateOf
import com.jmreader.ui.navigation.CoverLaunch
import com.jmreader.ui.navigation.DetailSideInset
import com.jmreader.ui.navigation.DetailTopInset
import com.jmreader.ui.navigation.LocalCoverFlight
import com.jmreader.ui.navigation.MovingCover
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.data.JmRepository
import com.jmreader.data.download.BatchEnqueueResult
import com.jmreader.data.download.EnqueueResult
import com.jmreader.data.model.userMessage
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.Toaster
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.components.ErrorState
import com.jmreader.ui.components.IosNavigationBar
import com.jmreader.ui.components.IosSegmentedControl
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosGroupedBg
import com.jmreader.ui.theme.IosLabelSecondary
import com.jmreader.ui.theme.MotionEaseOut

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
@Composable
internal fun DetailScreen(
    repo: JmRepository,
    albumId: Long,
    previewCache: DetailPreviewCache,
    isActive: Boolean,
    launchedCover: CoverLaunch?,
    onBack: () -> Unit,
    onRead: (Long, String) -> Unit,
    onOpenAuthor: (String) -> Unit,
    onSearchTag: (String) -> Unit,
    onOpenAlbum: ((Long) -> Unit)? = null,
) {
    val container = LocalAppContainer.current
    val coverIndex by container.favoriteCovers.index.collectAsState()
    val toast = rememberToaster()
    val scope = rememberCoroutineScope()
    // 状态挂在 albumId 上：换作品整块重建
    val member by repo.auth.member.collectAsState()
    val session = repo.auth.accountSession
    val state = remember(albumId, member?.uid, session) { DetailState(albumId, container) }
    val coverBitmap = launchedCover?.bitmapFor(repo.coverUrl(albumId.toString(), tall = true), session)

    var detailTab by remember { mutableIntStateOf(0) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var chaptersReversed by remember(albumId) { mutableStateOf(false) }

    // 章节行实时联动下载状态（已下载 / 下载中）；首次进入触发后台一次性初始化
    val downloadState by container.downloads.state.collectAsState()
    val downloadsReady = downloadState.initialized
    val taskByCid = remember(downloadState.tasks) { downloadState.tasks.associateBy { it.cid } }
    LaunchedEffect(container.downloads) { container.downloads.ensureInitialized() }

    val detail = state.detail
    val chapters = state.chapters
    val previewChapter = chapters.firstOrNull()?.id
    val previewKey = previewChapter?.let { DetailPreviewCache.Key(albumId, it, session) }
    val preview = remember(state, previewKey) {
        previewKey?.let { previewCache.get(it) ?: DetailPreviewState<android.graphics.Bitmap>(it.chapterId) }
    }
    LaunchedEffect(preview, isActive) {
        if (isActive && preview != null) preview.loadThumbnails(repo)
    }
    LaunchedEffect(preview, preview?.completed) {
        if (previewKey != null && preview?.completed == true) previewCache.put(previewKey, preview)
    }
    val displayChapters = if (chaptersReversed) chapters.asReversed() else chapters
    val comments = state.comments
    val forumTotal = if (comments.loaded) comments.total else detail?.commentTotal ?: 0

    val loggedIn = member != null

    // 續讀：優先取本作品的 history 記錄，last 只作兜底；記錄的章節必須還在目錄裡才啟用，
    // 否則（章節下架 / cid 對不上 / 目錄還沒載入）一律降級成「開始閱讀」。
    val history by container.readingHistory.history.collectAsState()
    val lastRead by container.readingHistory.last.collectAsState()
    val resume = remember(history, lastRead, chapters, albumId) {
        ResumeResolver.resolve(history, lastRead, chapters, albumId)
    }
    val resumeIndex = remember(resume, chapters) {
        ResumeResolver.indexOf(chapters, resume)
    }

    // 分頁結構由話數決定：單話本沒有「目錄」頁；索引一律由 tabs 解析，不硬編碼。
    val hasCatalog = chapters.size > 1
    val tabs = buildList {
        add("詳情")
        if (hasCatalog) add("目錄（${chapters.size}）")
        add("評論（$forumTotal）")
    }
    val catalogIndex = if (hasCatalog) 1 else -1
    val commentIndex = tabs.lastIndex
    val currentTab = detailTab.coerceIn(0, tabs.lastIndex)

    // chapters 從 1 話變成多話（或相反）時，把越界的選中項收回「詳情」
    LaunchedEffect(tabs.size) {
        if (detailTab > tabs.lastIndex) detailTab = 0
    }

    LaunchedEffect(state, reloadKey) { state.load() }
    LaunchedEffect(state) { state.refreshComments() }
    // 同作者其它作品：詳情載入後查一次，失敗或空結果整塊不渲染
    LaunchedEffect(state.detail?.id) { state.loadAuthorWorks() }

    Scaffold(
        containerColor = IosGroupedBg,
        topBar = { IosNavigationBar(title = "作品詳情", onBack = onBack) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding()) {
            val album = detail
            val listState = rememberLazyListState()
            val atTop by remember(listState) { derivedStateOf { !listState.canScrollBackward } }
            val flight = LocalCoverFlight.current?.takeIf { atTop }
            val phase = when {
                state.loading -> DetailPhase.LOADING
                album == null -> DetailPhase.ERROR
                else -> DetailPhase.READY
            }
            val contentModifier = if (flight != null) {
                Modifier.fillMaxSize().graphicsLayer {
                    val t = flight.progress.value
                    val s = 0.965f + 0.035f * t
                    scaleX = s
                    scaleY = s
                    translationY = (1f - t) * 28.dp.toPx()
                }
            } else Modifier.fillMaxSize()
            Crossfade(
                targetState = phase,
                animationSpec = tween(180, easing = MotionEaseOut),
                modifier = contentModifier,
                label = "detailPhase",
            ) { currentPhase ->
                when (currentPhase) {
                    DetailPhase.LOADING -> DetailLoadingSkeleton(
                        coverProgress = flight?.progress,
                        coverBitmap = coverBitmap,
                    )

                    DetailPhase.ERROR -> Box(Modifier.fillMaxSize()) {
                        ErrorState(
                            message = state.error ?: "載入失敗",
                            modifier = Modifier.align(Alignment.Center),
                            onRetry = { reloadKey++ },
                        )
                    }

                    DetailPhase.READY -> {
                        val readyAlbum = album ?: return@Crossfade
                        LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(start = DetailSideInset, end = DetailSideInset, top = DetailTopInset, bottom = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "header") {
                        DetailHeaderCard(
                            coverProgress = flight?.progress,
                            coverBitmap = coverBitmap,
                            repo = repo,
                            album = readyAlbum,
                            isFavorite = state.isFavorite,
                            isSingleChapter = chapters.size <= 1,
                            preview = preview,
                            forumTotal = forumTotal,
                            resumeChapter = resume,
                            resumeChapterNumber = if (resumeIndex >= 0) resumeIndex + 1 else null,
                            onReadFirst = {
                                val first = chapters.firstOrNull()
                                if (first != null) {
                                    onRead(first.id, chapterLabel(album.name, first.title))
                                } else {
                                    onRead(album.id, album.name)
                                }
                            },
                            onDownloadFirst = {
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    ensureActive()
                                    showEnqueueToast(toast, state.enqueueDownloadFirst())
                                }
                            },
                            onOpenAuthor = onOpenAuthor,
                            onFavorite = {
                                scope.launch {
                                    state.toggleFavorite()
                                        .onSuccess { fav ->
                                            toast(if (fav) "已加入收藏" else "已取消收藏")
                                        }
                                        .onFailure { toast(it.userMessage()) }
                                }
                            },
                            onLike = {
                                scope.launch {
                                    state.toggleLike().onFailure { toast(it.userMessage()) }
                                }
                            },
                            onBlockAuthor = { name ->
                                state.blockAuthor(name)
                                toast("已屏蔽作者 $name")
                            },
                            onContinue = resume?.let { rec -> { onRead(rec.cid, rec.title) } },
                        )
                    }

                    if (!state.isFavorite && member?.uid == coverIndex.uid) {
                        item(key = "suspectedFavorite") {
                            SuspectedFavorite(
                                repo = repo,
                                album = album,
                                index = coverIndex,
                                onOpenAlbum = onOpenAlbum,
                                onHide = {
                                    container.contentFilter.addAlbum(album.id.toString())
                                    toast("已隱藏此版本，可在屏蔽管理恢復")
                                    onBack()
                                },
                            )
                        }
                    }

                    item(key = "tabs") {
                        IosSegmentedControl(
                            items = tabs,
                            selectedIndex = currentTab,
                            onSelect = { detailTab = it },
                        )
                    }

                    if (currentTab == 0) {
                        item {
                            DetailInfoCard(
                                album = album,
                                onOpenAuthor = onOpenAuthor,
                                onSearchTag = onSearchTag,
                                onBlockTag = { tag ->
                                    state.blockTag(tag)
                                    toast("已屏蔽標籤：#$tag")
                                },
                            )
                        }

                        if (hasCatalog && chapters.isNotEmpty()) {
                            chapterPreviewSection(
                                chapters = displayChapters,
                                resumeCid = resume?.cid,
                                taskByCid = taskByCid,
                                downloadsReady = downloadsReady,
                                reversed = chaptersReversed,
                                onRead = { chapter -> onRead(chapter.id, chapterLabel(readyAlbum.name, chapter.title)) },
                                onToggleOrder = { chaptersReversed = !chaptersReversed },
                                onDownloadAll = {
                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        ensureActive()
                                        showBatchEnqueueToast(toast, state.enqueueAllDownloads(), "沒有可下載的章節")
                                    }
                                },
                                onDownload = { chapter ->
                                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                        ensureActive()
                                        showEnqueueToast(toast, state.enqueueDownload(chapter))
                                    }
                                },
                                onViewAll = { detailTab = catalogIndex },
                            )
                        }

                        if (state.authorWorks.isNotEmpty()) {
                            item(key = "same_author") {
                                SameAuthorSection(
                                    repo = repo,
                                    works = state.authorWorks,
                                    onOpen = { id -> onOpenAlbum?.invoke(id) },
                                )
                            }
                        }
                    }

                    if (hasCatalog && currentTab == catalogIndex) {
                        if (chapters.isNotEmpty()) {
                            item(key = "catalog_header") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = "全部 ${chapters.size} 話",
                                        fontSize = 13.sp,
                                        color = IosLabelSecondary,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { chaptersReversed = !chaptersReversed }) {
                                        Text(
                                            text = if (chaptersReversed) "倒序 ↓" else "正序 ↑",
                                            color = IosLabelSecondary,
                                            fontSize = 12.sp,
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                                ensureActive()
                                                showBatchEnqueueToast(toast, state.enqueueAllDownloads(), "章節已全部下載或排隊中")
                                            }
                                        },
                                    ) {
                                        Text("下載全部", color = IosBlue, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                        chapterItems(
                            chapters = displayChapters,
                            resumeCid = resume?.cid,
                            taskByCid = taskByCid,
                            downloadsReady = downloadsReady,
                            onRead = { chapter -> onRead(chapter.id, chapterLabel(readyAlbum.name, chapter.title)) },
                            onDownload = { chapter ->
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    ensureActive()
                                    showEnqueueToast(toast, state.enqueueDownload(chapter))
                                }
                            },
                        )
                    }

                    if (currentTab == commentIndex) {
                        commentSection(
                            comments = comments.items,
                            loading = comments.loading,
                            loaded = comments.loaded,
                            error = comments.error,
                            hasMore = comments.hasMore,
                            onNextPage = { scope.launch { state.loadMoreComments() } },
                            commentText = state.commentText,
                            onCommentTextChange = { state.commentText = it },
                            replyTo = state.replyTo,
                            onCancelReply = { state.replyTo = null },
                            loggedIn = loggedIn,
                            posting = state.posting,
                            onSubmit = {
                                scope.launch {
                                    when (val result = state.submitComment()) {
                                        DetailState.PostResult.Skipped -> Unit
                                        DetailState.PostResult.NotLoggedIn -> toast("請先登入")
                                        DetailState.PostResult.Success -> Unit
                                        is DetailState.PostResult.Failure -> toast(result.message)
                                    }
                                }
                            },
                            canDelete = { comment -> loggedIn && member?.uid == comment.uid },
                            onLike = { comment ->
                                scope.launch {
                                    state.voteComment(comment.cid)
                                        .onFailure { toast(it.userMessage()) }
                                }
                            },
                            onReply = { comment ->
                                state.replyTo = comment
                                state.commentText = ""
                            },
                            onDelete = { comment ->
                                scope.launch {
                                    state.deleteComment(comment.cid)
                                        .onSuccess { result ->
                                            toast(
                                                if (result.status == "ok") "已刪除"
                                                else (result.msg.ifBlank { "刪除失敗" }),
                                            )
                                            scope.launch { state.refreshComments() }
                                        }
                                        .onFailure { toast(it.userMessage()) }
                                }
                            },
                        )
                    }
                    }
                }
                }
            }
            if (flight != null && (state.loading || album != null)) {
                MovingCover(flight, state.loading)
            }
        }
    }
}

private enum class DetailPhase { LOADING, ERROR, READY }

@Composable
private fun DetailLoadingSkeleton(
    coverProgress: State<Float>?,
    coverBitmap: Bitmap?,
) {
    val cardShape = RoundedCornerShape(14.dp)
    val coverShape = RoundedCornerShape(12.dp)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = DetailSideInset, end = DetailSideInset, top = DetailTopInset),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(IosCardWhite)
                .border(0.5.dp, IosHairline, cardShape)
                .padding(DetailCardInset),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(DetailCoverWidth)
                        .aspectRatio(3f / 4f)
                        .graphicsLayer {
                            val progress = coverProgress?.value ?: 1f
                            alpha = detailCoverReveal(progress)
                        }
                        .clip(coverShape)
                        .background(IosFillGray)
                        .border(0.5.dp, IosHairline, coverShape),
                ) {
                    if (coverBitmap != null) {
                        Image(
                            bitmap = coverBitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f).padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.fillMaxWidth(0.92f).height(20.dp).clip(RoundedCornerShape(6.dp)).background(IosFillGray))
                    Box(Modifier.fillMaxWidth(0.68f).height(20.dp).clip(RoundedCornerShape(6.dp)).background(IosFillGray))
                    Box(Modifier.fillMaxWidth(0.45f).height(14.dp).clip(RoundedCornerShape(6.dp)).background(IosFillGray))
                    Box(Modifier.fillMaxWidth(0.70f).height(12.dp).clip(RoundedCornerShape(6.dp)).background(IosFillGray))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.width(96.dp).height(34.dp).clip(CircleShape).background(IosFillGray))
                Box(Modifier.width(72.dp).height(34.dp).clip(CircleShape).background(IosFillGray))
                Box(Modifier.width(34.dp).height(34.dp).clip(CircleShape).background(IosFillGray))
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                repeat(4) {
                    Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.width(32.dp).height(12.dp).clip(RoundedCornerShape(4.dp)).background(IosFillGray))
                        Box(Modifier.width(42.dp).height(16.dp).clip(RoundedCornerShape(4.dp)).background(IosFillGray))
                    }
                }
            }
        }
    }
}

private fun showEnqueueToast(toast: Toaster, result: EnqueueResult) {
    when (result) {
        EnqueueResult.Added -> toast("已加入下載")
        EnqueueResult.AlreadyExists -> toast("已在下載或已完成")
        is EnqueueResult.Failed -> toast("加入下載失敗：${result.message}", long = true)
    }
}

private fun showBatchEnqueueToast(toast: Toaster, result: BatchEnqueueResult, emptyMessage: String) {
    when {
        result.failed == 0 && result.added > 0 -> toast("已加入 ${result.added} 話下載")
        result.failed == 0 -> toast(emptyMessage)
        result.added == 0 -> toast(
            "加入下載失敗（${result.failed} 話）：${result.errorMessage ?: "請稍後重試"}",
            long = true,
        )
        else -> toast(
            "已加入 ${result.added} 話，${result.failed} 話失敗：${result.errorMessage ?: "請稍後重試"}",
            long = true,
        )
    }
}

internal fun chapterLabel(work: String, chapter: String): String =
    if (work.isBlank() || chapter.startsWith(work)) chapter else "$work · $chapter"
