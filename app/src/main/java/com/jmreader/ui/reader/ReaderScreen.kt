package com.jmreader.ui.reader

import com.jmreader.data.model.ChapterEntry
import com.jmreader.data.model.ComicRead
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.lazy.LazyListState
import android.graphics.Bitmap
import android.os.SystemClock

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

import com.jmreader.core.JmConfig
import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository
import com.jmreader.data.page.PageStore
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.theme.IosBlue

import kotlinx.coroutines.launch
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReaderScreen(
    repo: JmRepository,
    albumId: Long,
    cid: Long,
    title: String,
    chaptersState: ReaderChaptersState,
    restoreProgress: Boolean = true,
    isActive: Boolean = true,
    onBack: () -> Unit = {},
    onOpenChapter: (Long, String) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val saveWithPermission = com.jmreader.ui.reader.rememberGallerySaver()
    val container = LocalAppContainer.current
    val readerPrefs = container.readerPrefs

    // 阅读统计：单调时钟仅累计本话活跃、前台、可读时长（少于 5 秒且没翻页的会话丢弃）
    val readingStats = container.readingStats
    val sessionTimer = remember(cid) { ReaderSessionTimer(SystemClock::elapsedRealtime) }
    val seenPages = remember(cid) { mutableSetOf<Int>() }
    val toast = rememberToaster()
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    // 當前話的正文與目錄。session 綁在 cid 上：切話時整個重建，
    // 由 ReaderSessionState.current 保證不會把上一話的圖/頁碼串到新的一話。
    val session = remember(cid) { ReaderSessionState(albumId, cid, container) }
    // 目錄按 albumId 保活：切下一話時 cid 變了但目錄不能丟
    var retry by remember(cid) { mutableIntStateOf(0) }
    var uiVisible by remember { mutableStateOf(true) }
    var zoomed by remember { mutableStateOf(false) }
    // 条漫整体缩放：1f..3f，切话/切模式归位
    var vScale by remember(cid) { mutableFloatStateOf(1f) }
    var vOffsetX by remember(cid) { mutableFloatStateOf(0f) }
    var viewportWidth by remember { mutableIntStateOf(0) }
    var saveTarget by remember { mutableStateOf<Pair<Bitmap, Int>?>(null) }
    var shard by remember { mutableIntStateOf(repo.imageShard) }
    // 上下工具列共用圖源選擇面板。
    var bottomSourceMenu by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var brightness by remember { mutableFloatStateOf(readerPrefs.brightness) }
    var animate by remember { mutableStateOf(readerPrefs.animate) }
    var rtl by remember { mutableStateOf(readerPrefs.rtl) }
    var tapWhenZoomed by remember { mutableStateOf(readerPrefs.tapWhenZoomed) }
    var lockOrientation by remember { mutableStateOf(readerPrefs.lockOrientation) }
    val configuration = LocalConfiguration.current
    // 書籤只保留最近添加的一頁（null = 沒有書籤）
    var bookmark by remember(cid) { mutableStateOf(readerPrefs.bookmark(cid)) }
    val pageState = remember(cid) {
        ReaderPageState(
            cid = cid,
            restoreProgress = restoreProgress,
            savedPage = readerPrefs.progress(cid),
            initialMode = if (readerPrefs.vertical) ReaderMode.VERTICAL else ReaderMode.HORIZONTAL,
        )
    }
    val mode = pageState.mode

    // 统一管理阅读器窗口副作用（亮度、方向锁定、系统栏、音量键监听）：
    // 切话重叠期仅活动章节持有所有权，真正退出时由宿主统一恢复。
    val activity = context as? android.app.Activity
    val hostEffects = LocalReaderWindowEffects.current
    val activeEffects = hostEffects ?: remember(activity, view) {
        ReaderWindowEffectsController(AndroidReaderSystemEffects(activity, view))
    }
    val effectOwner = remember { Any() }
    val isLandscape = configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    DisposableEffect(activeEffects, effectOwner, isActive, brightness, lockOrientation, isLandscape, uiVisible) {
        if (isActive) {
            activeEffects.activate(
                owner = effectOwner,
                state = ReaderWindowState(
                    brightness = brightness,
                    lockOrientation = lockOrientation,
                    isLandscape = isLandscape,
                    systemBarsVisible = uiVisible,
                ),
            )
        } else {
            activeEffects.detachOwner(effectOwner)
        }
        onDispose {
            activeEffects.detachOwner(effectOwner)
        }
    }
    if (hostEffects == null) {
        DisposableEffect(activeEffects) {
            onDispose { activeEffects.restore() }
        }
    }

    LaunchedEffect(cid, retry) {
        session.load()
    }

    LaunchedEffect(albumId) {
        chaptersState.load()
    }

    val data = session.current
    val images = data?.images ?: emptyList()
    val chapters = chaptersState.chapters

    val pagerState = rememberPagerState(initialPage = pageState.initialSeedPage, pageCount = { session.current?.images?.size ?: 0 })
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = pageState.initialSeedPage)

    val currentAlbumId by rememberUpdatedState(albumId)
    val currentTitle by rememberUpdatedState(title)
    val currentIsActive by rememberUpdatedState(isActive)
    val currentOnBack by rememberUpdatedState(onBack)
    val currentOnOpenChapter by rememberUpdatedState(onOpenChapter)

    val progressController = remember(pageState, cid, listState, pagerState) {
        ReaderProgressController(
            pageState = pageState,
            cid = cid,
            currentIndex = {
                if (pageState.mode == ReaderMode.VERTICAL) listState.firstVisibleItemIndex
                else pagerState.currentPage
            },
            saveProgress = { page ->
                readerPrefs.saveProgress(cid, page)
                container.readingHistory.save(currentAlbumId, cid, currentTitle, page)
            },
            flush = {
                readerPrefs.flush()
                container.readingHistory.flush()
            },
        )
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val windowInfo = LocalWindowInfo.current
    var isResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var resumeGeneration by remember(lifecycleOwner) { mutableIntStateOf(0) }
    val accounted = remember(sessionTimer) { ReaderAccounting() }
    fun flushStats() {
        accounted.flush(sessionTimer.elapsedMillis() / 1000, seenPages.size) { seconds, pages ->
            readingStats.record(seconds, pages, currentAlbumId)
        }
    }
    DisposableEffect(lifecycleOwner, progressController, sessionTimer) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isResumed = true
                    resumeGeneration++
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isResumed = false
                    sessionTimer.setReadable(false)
                }
                Lifecycle.Event.ON_STOP -> {
                    isResumed = false
                    sessionTimer.setReadable(false)
                    flushStats()
                    progressController.captureAndFlushOnStop(isActive = currentIsActive)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        val currentlyResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        isResumed = currentlyResumed
        if (currentlyResumed) {
            resumeGeneration++
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(cid, progressController, sessionTimer) {
        onDispose {
            // 退出或切话销毁时确保旧 cid 冻结并立即提交待落盘进度
            progressController.onDisposed()
            sessionTimer.finishSeconds()
            flushStats()
        }
    }

    // store 綁定當前 cid：換話時舊 store 必須立刻作廢，
    // 否則它會用舊 cid 讀寫 PageCache（緩存鍵是 cid+頁碼），把上一話的圖當成新一話的圖。
    val store = remember(cid, data, shard) {
        data?.let {
            PageStore(
                repo = repo,
                cid = cid,
                aid = it.id,
                scrambleId = it.scrambleId,
                targetWidth = context.resources.displayMetrics.widthPixels,
            )
        }
    }
    DisposableEffect(store) {
        onDispose { store?.close() }
    }

    val isReadable = isActive &&
        isResumed &&
        windowInfo.isWindowFocused &&
        !progressController.leaving &&
        session.error == null &&
        data != null &&
        store != null &&
        images.isNotEmpty()
    DisposableEffect(sessionTimer, isReadable, resumeGeneration) {
        sessionTimer.setReadable(isReadable)
        onDispose { }
    }

    // 章节数据到达或更新（含本地元数据切线上）时同步页码策略；
    // 仅在首次拿到有效页数时复位缩放，后续刷新保持用户当前页。
    LaunchedEffect(pageState, data) {
        val comic = data ?: return@LaunchedEffect
        if (!pageState.hasInitializedChapter) {
            zoomed = false
        }
        pageState.onDataLoaded(comic.images.size)
    }

    // 待对齐目标变化时把当前容器滚动到目标页，再开放进度写入。
    LaunchedEffect(pageState, pageState.mode, pageState.pendingAlignment) {
        val pending = pageState.pendingAlignment ?: return@LaunchedEffect
        if (pageState.mode == ReaderMode.VERTICAL) {
            listState.scrollToItem(pending.targetPage)
        } else {
            pagerState.scrollToPage(pending.targetPage)
        }
        pageState.confirmAligned(pending.token)
    }

    val currentIndex = pageState.currentPage

    // 跳頁（設定彈窗與底欄進度條共用）
    fun jumpToPage(target: Int) {
        if (images.isEmpty()) return
        val safe = ReaderGeometry.clampPage(target, images.size)
        scope.launch {
            if (pageState.mode == ReaderMode.VERTICAL) listState.scrollToItem(safe) else pagerState.scrollToPage(safe)
        }
    }

    // 書籤只保留一條：page == null 表示移除
    fun setBookmark(page: Int?) {
        bookmark = page
        readerPrefs.saveBookmark(cid, page)
    }

    // 圖源測速（底欄「圖源」菜單用）
    fun benchmarkSources() {
        val sample = images.firstOrNull()?.image.orEmpty()
        scope.launch {
            val best = repo.benchmarkImageHosts(sample)
            if (best != null) {
                shard = repo.imageShard
                toast("已選 圖源 ${best.first}（${best.second}ms）", false)
            } else {
                toast("測速失敗，請稍後再試", false)
            }
        }
    }

    fun handleBack() {
        sessionTimer.setReadable(false)
        val firstLeave = !progressController.leaving
        progressController.captureAndFlushOnLeave()
        if (firstLeave) currentOnBack()
    }

    BackHandler(enabled = isActive) {
        handleBack()
    }

    fun openChapter(newCid: Long, newTitle: String) {
        if (newCid != cid) {
            // 切话前立刻暂停计时并落盘旧 cid，避免退出动画期重叠计时或惯性滚动覆盖进度
            sessionTimer.setReadable(false)
            progressController.captureAndFlushOnLeave()
        } else {
            readerPrefs.flush()
            container.readingHistory.flush()
        }
        currentOnOpenChapter(newCid, com.jmreader.ui.detail.chapterLabel(chaptersState.workTitle, newTitle))
    }

    // 阅读进度：仅在本章节位置就绪、页列表非空且当前可交互时记录，避免写入旧 cid 或切模式过渡位置
    LaunchedEffect(pageState, pageState.mode, pageState.positionReady, progressController.leaving, isActive) {
        if (progressController.leaving || !isActive || !pageState.canPersistProgress(cid)) return@LaunchedEffect
        snapshotFlow {
            progressController.currentIndex()
        }.collect { index ->
            progressController.onObservedIndex(index, isActive = currentIsActive)
        }
    }

    ReaderPrefetch(repo, cid, data, chapters, currentIndex, mode, store, shard, isActive)
    ReaderVolumeKeys(session, pageState, listState, pagerState, isActive)

    // 竖向缩放与统一的「zoomed」状态保持一致（横向由页面自己回调）
    LaunchedEffect(mode, vScale) {
        if (mode == ReaderMode.VERTICAL) zoomed = vScale > 1.01f
    }

    fun toggleMode() {
        val nextMode = pageState.toggleMode()
        readerPrefs.vertical = (nextMode == ReaderMode.VERTICAL)
        // 切模式时把条漫缩放归位，避免横向页继承 2x 缩放
        vScale = 1f
        vOffsetX = 0f
        zoomed = false
    }

    fun clampVerticalX(value: Float, scale: Float): Float =
        ReaderGeometry.clampPanX(value, scale, viewportWidth)

    /** 双击缩放：以双击点的横坐标为中心，平滑放大/还原。 */
    fun zoomVerticalTo(target: Float, focusX: Float) {
        val startScale = vScale
        val startOffset = vOffsetX
        val targetOffset = ReaderGeometry.panForScale(target, focusX, viewportWidth)
        scope.launch {
            animate(0f, 1f, animationSpec = tween(220)) { t, _ ->
                vScale = startScale + (target - startScale) * t
                vOffsetX = startOffset + (targetOffset - startOffset) * t
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when {
            session.error != null -> com.jmreader.ui.components.ErrorState(
                message = session.error.orEmpty(),
                onRetry = { retry++ },
                modifier = Modifier.align(Alignment.Center),
            )

            data == null || store == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))

            else -> {
                val pageStore = store
                if (mode == ReaderMode.VERTICAL) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .onSizeChanged { viewportWidth = it.width }
                            .graphicsLayer {
                                scaleX = vScale
                                scaleY = vScale
                                translationX = vOffsetX
                            }
                            .pointerInput(cid) {
                                // 双指时捏合缩放与平移；单指处于放大态时也允许左右平移看边角对白
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    do {
                                        val event = awaitPointerEvent()
                                        if (event.changes.size >= 2) {
                                            val next = ReaderGeometry.clampScale(vScale * event.calculateZoom())
                                            vScale = next
                                            vOffsetX = if (next <= 1.01f) {
                                                0f
                                            } else {
                                                clampVerticalX(vOffsetX + event.calculatePan().x, next)
                                            }
                                            event.changes.forEach { it.consume() }
                                        } else if (event.changes.size == 1 && vScale > 1.01f) {
                                            val dx = event.calculatePan().x
                                            if (dx != 0f) {
                                                vOffsetX = clampVerticalX(vOffsetX + dx, vScale)
                                            }
                                        }
                                    } while (event.changes.any { it.pressed })
                                }
                            },
                    ) {
                        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                            items(items = images, key = { it.page }) { page ->
                                VerticalPage(
                                    store = pageStore,
                                    url = page.image,
                                    page = page.page,
                                    onVisible = { seenPages.add(page.page) },
                                    activePage = images.getOrNull(currentIndex)?.page == page.page && isReadable,
                                    onTap = { uiVisible = !uiVisible },
                                    onDoubleTap = { offset ->
                                        if (vScale > 1.01f) zoomVerticalTo(1f, offset.x)
                                        else zoomVerticalTo(2f, offset.x)
                                    },
                                    onLongPress = { bitmap -> saveTarget = bitmap to page.page },
                                )
                            }
                            if (chapters.size > 1) {
                                item(key = "footer_next") {
                                    val index = chapters.indexOfFirst { it.id == cid }
                                    val next = if (index >= 0) chapters.getOrNull(index + 1) else null
                                    VerticalNextChapterFooter(
                                        nextTitle = next?.title,
                                        hasChapters = true,
                                        onNext = next?.let { chapter -> { openChapter(chapter.id, chapter.title) } },
                                    )
                                }
                            }
                        }
                    }
                } else {
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxSize(),
                        userScrollEnabled = !zoomed,
                        reverseLayout = rtl,
                    ) { index ->
                        val page = images.getOrNull(index)
                        if (page != null) {
                            HorizontalPage(
                                store = pageStore,
                                url = page.image,
                                page = page.page,
                                onTap = { offset ->
                                    if (zoomed && !tapWhenZoomed) {
                                        uiVisible = !uiVisible
                                    } else {
                                        val third = context.resources.displayMetrics.widthPixels / 3f
                                        when {
                                            offset.x < third -> {
                                                val delta = if (rtl) 1 else -1
                                                val target = ReaderGeometry.stepPage(
                                                    pagerState.currentPage,
                                                    delta,
                                                    images.size,
                                                )
                                                scope.launch { pagerState.animateScrollToPage(target) }
                                            }
                                            offset.x > third * 2 -> {
                                                val delta = if (rtl) -1 else 1
                                                val target = ReaderGeometry.stepPage(
                                                    pagerState.currentPage,
                                                    delta,
                                                    images.size,
                                                )
                                                scope.launch { pagerState.animateScrollToPage(target) }
                                            }
                                            else -> uiVisible = !uiVisible
                                        }
                                    }
                                },
                                onVisible = { seenPages.add(page.page) },
                                activePage = index == currentIndex && isReadable,
                                onZoomChanged = { if (index == pagerState.currentPage) zoomed = it },
                                onLongPress = { bitmap -> saveTarget = bitmap to page.page },
                                animate = animate,
                                pageOffset = (pagerState.currentPage - index) + pagerState.currentPageOffsetFraction,
                            )
                        }
                    }
                }
            }
        }

        val sourceLabel = when (shard) {
            JmConfig.IMAGE_SHARD_AUTO -> "自動"
            JmConfig.IMAGE_SHARD_BEST -> "最優"
            else -> "圖源 $shard"
        }

        AnimatedVisibility(
            visible = uiVisible,
            enter = slideInVertically(spring(0.88f, 520f)) { -it / 2 } + fadeIn(tween(155)),
            exit = slideOutVertically(tween(170)) { -it / 2 } + fadeOut(tween(145)),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            ReaderTopBar(
                title = title,
                sourceLabel = sourceLabel,
                onBack = { handleBack() },
                onOpenSource = { bottomSourceMenu = true },
            )
        }

        AnimatedVisibility(
            visible = uiVisible,
            enter = slideInVertically(spring(0.88f, 520f)) { it / 2 } + fadeIn(tween(155)),
            exit = slideOutVertically(tween(170)) { it / 2 } + fadeOut(tween(145)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            val seriesIndex = chapters.indexOfFirst { it.id == cid }
            ReaderBottomBar(
                index = currentIndex,
                total = images.size,
                previous = if (seriesIndex > 0) chapters[seriesIndex - 1] else null,
                next = if (seriesIndex >= 0) chapters.getOrNull(seriesIndex + 1) else null,
                hasChapters = chapters.size > 1,
                onPrevious = { chapter -> chapter?.let { openChapter(it.id, it.title) } },
                onNext = { chapter -> chapter?.let { openChapter(it.id, it.title) } },
                onJump = { jumpToPage(it) },
                isVertical = mode == ReaderMode.VERTICAL,
                onToggleMode = { toggleMode() },
                isBookmarked = bookmark == currentIndex,
                onToggleBookmark = { setBookmark(if (bookmark == currentIndex) null else currentIndex) },
                onOpenSource = { bottomSourceMenu = true },
                onOpenSettings = { showSettings = true },
            )
        }

        // 全屏沉浸时的迷你页码胶囊（右下角）
        AnimatedVisibility(
            visible = !uiVisible && images.isNotEmpty(),
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(120)),
            modifier = Modifier.align(Alignment.BottomEnd),
        ) {
            Row(
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.navigationBarsIgnoringVisibility)
                    .padding(end = 12.dp, bottom = 10.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.52f))
                    .padding(horizontal = 9.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = buildString {
                        if (bookmark == currentIndex) append("★ ")
                        append("${currentIndex + 1} / ${images.size}")
                    },
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                )
            }
        }

        if (bottomSourceMenu) {
            ReaderSourceSheet(
                shard = shard,
                onPick = { value ->
                    repo.imageShard = value
                    shard = value
                    bottomSourceMenu = false
                },
                onBenchmark = {
                    bottomSourceMenu = false
                    benchmarkSources()
                },
                onDismiss = { bottomSourceMenu = false },
            )
        }

        if (showSettings) {
            ReaderSettingsDialog(
                brightness = brightness,
                onBrightness = {
                    brightness = it
                    readerPrefs.brightness = it
                },
                animate = animate,
                onAnimate = {
                    animate = it
                    readerPrefs.animate = it
                },
                rtl = rtl,
                onRtl = {
                    rtl = it
                    readerPrefs.rtl = it
                },
                tapWhenZoomed = tapWhenZoomed,
                onTapWhenZoomed = {
                    tapWhenZoomed = it
                    readerPrefs.tapWhenZoomed = it
                },
                lockOrientation = lockOrientation,
                onLockOrientation = {
                    lockOrientation = it
                    readerPrefs.lockOrientation = it
                },
                index = currentIndex,
                total = images.size,
                onJump = { jumpToPage(it) },
                bookmark = bookmark,
                onAddBookmark = { setBookmark(currentIndex) },
                onRemoveBookmark = { setBookmark(null) },
                onJumpBookmark = { jumpToPage(it) },
                onDismiss = { showSettings = false },
            )
        }

        saveTarget?.let { (bitmap, page) ->
            AlertDialog(
                onDismissRequest = { saveTarget = null },
                title = { Text("保存圖片") },
                text = { Text("保存第 $page 頁到相冊（Pictures/JMReader）？") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            saveTarget = null
                            scope.launch {
                                val result = saveWithPermission(bitmap, cid, page)
                                toast(
                                    result.fold(
                                        onSuccess = { "已保存到相冊 Pictures/JMReader" },
                                        onFailure = { "保存失敗：${it.message ?: "未知錯誤"}" },
                                    ),
                                )
                            }
                        },
                    ) {
                        Text("保存", color = IosBlue)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { saveTarget = null }) { Text("取消") }
                },
            )
        }
    }
}

/** 条漫末尾的「下一话」衔接条；最后一话时提示一下。 */
@Composable
private fun VerticalNextChapterFooter(
    nextTitle: String?,
    hasChapters: Boolean,
    onNext: (() -> Unit)?,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 20.dp)
            .height(72.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (onNext != null) Color(0xFF1F1F22) else Color.Transparent)
            .then(
                if (onNext != null) Modifier.clickable(onClick = onNext) else Modifier,
            ),
        contentAlignment = Alignment.Center,
    ) {
        when {
            nextTitle != null -> Text(
                text = "下一話：$nextTitle →",
                color = Color.White,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp),
            )

            hasChapters -> Text(
                text = "已是最後一話",
                color = Color.White.copy(alpha = 0.45f),
                fontSize = 13.sp,
            )
        }
    }
}


@Composable
private fun ReaderPrefetch(
    repo: JmRepository,
    cid: Long,
    data: ComicRead?,
    chapters: List<ChapterEntry>,
    currentIndex: Int,
    mode: ReaderMode,
    store: PageStore?,
    shard: Int,
    isActive: Boolean,
) {
    // 预取当前页和后 3 页（首次打开时就是 1-4 页）
    LaunchedEffect(currentIndex, data, mode, cid, store, isActive) {
        if (!isActive) return@LaunchedEffect
        val comic = data ?: return@LaunchedEffect
        if (comic.images.isEmpty()) return@LaunchedEffect
        if (currentIndex !in comic.images.indices) return@LaunchedEffect
        val next = comic.images.subList(currentIndex, minOf(comic.images.size, currentIndex + 4)).map { it.image to it.page }
        store?.prefetch(next)
    }

    // 首次进入阅读器时后台测一次图源，之后 24 小时内不再测
    LaunchedEffect(data?.images?.firstOrNull()?.image, isActive) {
        if (!isActive) return@LaunchedEffect
        val sample = data?.images?.firstOrNull()?.image ?: return@LaunchedEffect
        runCatchingCancellable { repo.maybeAutoBenchmarkImageHost(sample) }
    }

    // 快看到末尾时预取下一话的前 3 页：以当前话与候选 nextCid 为稳定 key，
    // 留在末三页时不因翻页取消重启，离开窗口取消，完成后才标记以便未完成时重试。
    val prefetchedChapters = remember(cid, shard) { mutableSetOf<Long>() }
    val nextPrefetchCid = nextChapterToPrefetch(
        cid = cid,
        pageCount = data?.images?.size ?: 0,
        currentIndex = currentIndex,
        chapters = chapters,
    )
    LaunchedEffect(cid, nextPrefetchCid, shard, isActive) {
        if (!isActive) return@LaunchedEffect
        val nextCid = nextPrefetchCid ?: return@LaunchedEffect
        runChapterPrefetch(nextCid, prefetchedChapters) { check(repo.prefetchChapter(it)) }
    }
}

@Composable
private fun ReaderVolumeKeys(
    session: ReaderSessionState,
    pageState: ReaderPageState,
    listState: LazyListState,
    pagerState: PagerState,
    isActive: Boolean,
) {
    val currentIsActive by rememberUpdatedState(isActive)
    val mode = pageState.mode
    val cid = session.cid
    // 音量键翻页：仅当前活动章节订阅，避免切话动画期间旧章节消费事件
    LaunchedEffect(isActive, mode, cid, session.current?.id) {
        if (!isActive) return@LaunchedEffect
        ReaderKeyBus.events.collect { keyCode ->
            if (!currentIsActive) return@collect
            val total = session.current?.images?.size ?: return@collect
            if (total == 0 || !pageState.positionReady) return@collect
            val step = if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1
            val now = pageState.currentPage
            val target = ReaderGeometry.stepPage(now, step, total)
            if (mode == ReaderMode.VERTICAL) listState.animateScrollToItem(target)
            else pagerState.animateScrollToPage(target)
        }
    }
}
