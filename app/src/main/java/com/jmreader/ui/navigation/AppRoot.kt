package com.jmreader.ui.navigation

import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import android.app.Activity

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.jmreader.ui.theme.JmPalette
import com.jmreader.ui.theme.MotionEaseOut

import com.jmreader.data.JmRepository
import com.jmreader.data.update.UpdateCheckResult
import com.jmreader.data.update.UpdateInfo
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.components.LocalMetaBadgesActive
import com.jmreader.ui.detail.DetailScreen
import com.jmreader.ui.detail.DetailPreviewCache
import com.jmreader.ui.discover.DiscoverScreen
import com.jmreader.ui.discover.DiscoverState
import com.jmreader.ui.home.HomeScreen
import com.jmreader.ui.home.HomeState
import com.jmreader.ui.library.BlocksScreen
import com.jmreader.ui.library.DiagnosticsScreen
import com.jmreader.ui.library.DownloadsScreen
import com.jmreader.ui.library.LibraryScreen
import com.jmreader.ui.library.LibraryState
import com.jmreader.ui.library.StatsScreen
import com.jmreader.ui.reader.AndroidReaderSystemEffects
import com.jmreader.ui.reader.LocalReaderWindowEffects
import com.jmreader.ui.reader.ReaderScreen
import com.jmreader.ui.reader.ReaderWindowEffectsController
import com.jmreader.ui.search.AuthorWorksScreen
import com.jmreader.ui.search.SearchScreen

import kotlinx.coroutines.launch
@Composable
internal fun AppRoot(repo: JmRepository, navigation: NavigationMemory) {
    val clicks = remember { CoverClicks() }
    CompositionLocalProvider(LocalCoverClicks provides clicks) {
        AppNavigation(repo, clicks, navigation)
    }
}

private data class NavFrame(val screen: Screen?, val depth: Int)

@Composable
private fun AppNavigation(repo: JmRepository, clicks: CoverClicks, navigation: NavigationMemory) {
    var movingDetail by remember { mutableStateOf<Screen.Detail?>(null) }
    val rootMotion = remember(navigation) { RootTabMotion(navigation.tab) }
    val overlays = remember(navigation) { mutableStateListOf<Screen>().apply { addAll(navigation.stack) } }
    DisposableEffect(navigation) {
        onDispose { navigation.retain(rootMotion.settled, overlays) }
    }
    val homeState = remember { HomeState() }
    val discoverState = remember { DiscoverState() }
    val libraryState = remember { LibraryState() }
    val scope = rememberCoroutineScope()
    val container = LocalAppContainer.current
    val previewCache = remember { DetailPreviewCache() }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) previewCache.clear()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // 「我的」底栏小红点：只在有追更提醒时亮
    val member by repo.auth.member.collectAsState()
    val pendingWatchCount = member?.uid?.let { uid ->
        key(uid) { container.favoriteWatch.snapshot(uid).collectAsState().value.pendingCount }
    } ?: 0
    val toaster = rememberToaster()

    // 应用内更新：启动时查一次（15 分钟内不重复查）
    val updateChecker = container.updateChecker
    var update by remember { mutableStateOf<UpdateInfo?>(null) }
    var updating by remember { mutableStateOf(false) }
    var updateProgress by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        update = updateChecker.checkIfDue()
    }

    fun toast(text: String) {
        toaster(text, false)
    }

    fun checkUpdate() {
        scope.launch {
            // 手动检查绕过 15 分钟 TTL 与 HTTP 缓存，并把失败和「已是最新」区分开
            when (val result = updateChecker.checkManual()) {
                is UpdateCheckResult.Available -> update = result.info
                UpdateCheckResult.UpToDate -> {
                    update = null
                    toast("已是最新版本 v${updateChecker.currentVersion}")
                }
                is UpdateCheckResult.Failed -> {
                    val detail = result.message?.takeIf { it.isNotBlank() }
                    toast(if (detail != null) "檢查更新失敗：$detail" else "檢查更新失敗，請檢查網路後重試")
                }
            }
        }
    }

    fun push(vararg screens: Screen, from: Screen? = null) {
        if (overlays.lastOrNull() !== from || (from == null && rootMotion.moving)) return
        movingDetail = screens.last() as? Screen.Detail
        overlays.addAll(screens.asList())
    }

    fun pop(from: Screen? = overlays.lastOrNull()) {
        if (from != null && overlays.lastOrNull() === from) {
            movingDetail = overlays.removeAt(overlays.lastIndex) as? Screen.Detail
        }
    }

    BackHandler(enabled = overlays.isNotEmpty() || rootMotion.highlighted != RootTab.HOME || rootMotion.moving) {
        if (overlays.isNotEmpty()) pop() else rootMotion.select(RootTab.HOME)
    }

    val captureBackdrop = overlays.isEmpty() && !rootMotion.moving
    val backdrop = rememberBackdropSource(enabled = captureBackdrop)
    LaunchedEffect(rootMotion.settled, captureBackdrop) {
        if (captureBackdrop) {
            withFrameNanos { }
            backdrop.requestCapture(force = true)
        }
    }

    val currentOverlay = overlays.lastOrNull()
    val currentDepth = overlays.size
    val layoutDirection = LocalLayoutDirection.current
    val overlayOpen = overlays.isNotEmpty()
    val detailBackdrop = (currentOverlay ?: movingDetail) is Screen.Detail
    val rootRecede by animateFloatAsState(
        targetValue = if (overlayOpen) 1f else 0f,
        animationSpec = tween(if (overlayOpen) 340 else 280, easing = MotionEaseOut),
        label = "rootRecede",
    )

    Box(if (overlayOpen) Modifier.fillMaxSize().clearAndSetSemantics {} else Modifier.fillMaxSize()) {
        Scaffold(
            bottomBar = {},
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            modifier = Modifier.graphicsLayer {
                if (detailBackdrop) {
                    val s = 1f - 0.04f * rootRecede
                    scaleX = s
                    scaleY = s
                } else {
                    val dir = if (layoutDirection == LayoutDirection.Rtl) 1f else -1f
                    translationX = dir * size.width * 0.12f * rootRecede
                }
            },
        ) { padding ->
            RootTabPages(
                motion = rootMotion,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .backdropSource(backdrop),
            ) { tab ->
                val isSelected = tab == rootMotion.settled
                CompositionLocalProvider(LocalMetaBadgesActive provides (overlays.isEmpty() && isSelected)) {
                    when (tab) {
                        RootTab.HOME -> HomeScreen(
                            repo = repo,
                            state = homeState,
                            isSelected = isSelected,
                            onOpen = { push(Screen.Detail(it, clicks.launch)) },
                            onContinue = { item ->
                                push(
                                    Screen.Detail(item.albumId),
                                    Screen.Reader(item.albumId, item.cid, item.title),
                                )
                            },
                            onSearch = { push(Screen.Search()) },
                        )

                        RootTab.DISCOVER -> DiscoverScreen(
                            repo = repo,
                            state = discoverState,
                            isSelected = isSelected,
                            onOpen = { push(Screen.Detail(it, clicks.launch)) },
                            onSearchTag = { push(Screen.Search(it)) },
                        )

                        RootTab.ME -> LibraryScreen(
                            repo = repo,
                            state = libraryState,
                            onHistory = { item ->
                                scope.launch {
                                    val verified = container.downloads.verifyCompleted(item.cid).getOrNull()
                                    if (rootMotion.settled != RootTab.ME) return@launch
                                    if (verified?.isDone == true && verified.albumId == item.albumId) {
                                        push(Screen.Reader(item.albumId, item.cid, item.title))
                                    } else push(Screen.Detail(item.albumId))
                                }
                            },
                            isSelected = isSelected && overlays.isEmpty(),
                            onStats = { push(Screen.Stats) },
                            onDiagnostics = { push(Screen.Diagnostics) },
                            onOpen = { push(Screen.Detail(it, clicks.launch)) },
                            onDownloads = { push(Screen.Downloads) },
                            onBlocks = { push(Screen.Blocks) },
                            onCheckUpdate = { checkUpdate() },
                        )
                    }
                }
            }
        }

        // 悬浮玻璃底栏：单独一层盖在内容之上，采样层里不含它自己
        AnimatedVisibility(
            visible = overlays.isEmpty(),
            enter = fadeIn(tween(190, easing = MotionEaseOut)) +
                slideInVertically(tween(210, easing = MotionEaseOut)) { it / 3 },
            exit = fadeOut(tween(170, easing = MotionEaseOut)) +
                slideOutVertically(tween(200, easing = MotionEaseOut)) { it / 3 },
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            GlassBottomBar(
                motion = rootMotion,
                source = backdrop,
                meBadge = pendingWatchCount > 0,
            )
        }
        if (overlayOpen || rootRecede > 0.001f) {
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) awaitPointerEvent().changes.forEach { it.consume() }
                        }
                    }
                    .background(Color.Black.copy(alpha = (if (detailBackdrop) 0.16f else 0.10f) * rootRecede)),
            )
        }
    }
    val activity = LocalContext.current as? Activity
    val view = LocalView.current
    val readerEffects = remember(activity, view) {
        ReaderWindowEffectsController(AndroidReaderSystemEffects(activity, view))
    }
    val readerOpen = currentOverlay is Screen.Reader
    LaunchedEffect(readerOpen, JmPalette.dark, activity, view) {
        val window = activity?.window ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, view)
        val lightIcons = !readerOpen && !JmPalette.dark
        controller.isAppearanceLightStatusBars = lightIcons
        controller.isAppearanceLightNavigationBars = lightIcons
    }
    DisposableEffect(readerEffects, readerOpen) {
        if (!readerOpen) {
            readerEffects.restore()
        }
        onDispose { }
    }
    DisposableEffect(readerEffects) {
        onDispose { readerEffects.restore() }
    }

    AnimatedContent(
        targetState = NavFrame(currentOverlay, currentDepth),
        modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            val forward = targetState.depth > initialState.depth
            val detail = (if (forward) targetState else initialState).screen as? Screen.Detail
            overlayMotion(
                initialDepth = initialState.depth,
                targetDepth = targetState.depth,
                detail = detail != null,
                rtl = layoutDirection == LayoutDirection.Rtl,
            ).apply { targetContentZIndex = targetState.depth.toFloat() } using null
        },
        label = "overlayNav",
    ) { frame ->
        val current = frame.screen
        if (current == null) {
            Spacer(Modifier)
        } else {
            CompositionLocalProvider(LocalMetaBadgesActive provides (current === currentOverlay)) {
                val overlayBg = if (current is Screen.Reader) Color.Black else MaterialTheme.colorScheme.background
                val elevation = if (current !is Screen.Detail) 10.dp else 0.dp
                Box(Modifier.fillMaxSize().shadow(elevation).background(overlayBg)) {
                when (current) {
                    is Screen.Search -> SearchScreen(
                        repo = repo,
                        state = current.state,
                        onBack = { pop(current) },
                        onOpen = { push(Screen.Detail(it, clicks.launch), from = current) },
                        initialQuery = current.query,
                    )

                    is Screen.AuthorWorks -> AuthorWorksScreen(
                        repo = repo,
                        authorName = current.name,
                        state = current.state,
                        onBack = { pop(current) },
                        onOpen = { push(Screen.Detail(it, clicks.launch), from = current) },
                    )

                    is Screen.Detail -> {
                        val url = repo.coverUrl(current.id.toString(), tall = true)
                        val owner = repo.auth.accountSession
                        val cover = current.cover?.takeIf { it.matches(url, owner) }
                        val coverBitmap = cover?.bitmapFor(url, owner)
                        val leaving = current !== currentOverlay
                        val flightOrigin = when {
                            movingDetail !== current -> null
                            leaving -> cover?.returnBounds()
                            else -> cover?.origin
                        }
                        val flight = if (flightOrigin != null) {
                            val progress = transition.animateFloat(
                                transitionSpec = {
                                    tween(if (targetState == EnterExitState.Visible) DETAIL_ENTER_MS else DETAIL_RETURN_MS, easing = CoverEasing)
                                },
                                label = "coverFlight",
                            ) { if (it == EnterExitState.Visible) 1f else 0f }
                            CoverFlight(flightOrigin, coverBitmap, progress)
                        } else null
                        CompositionLocalProvider(LocalCoverFlight provides flight) {
                            DetailScreen(
                                repo = repo,
                                albumId = current.id,
                                previewCache = previewCache,
                                isActive = !leaving,
                                launchedCover = cover,
                                onBack = { pop(current) },
                                onRead = { cid, title -> push(Screen.Reader(current.id, cid, title), from = current) },
                                onOpenAuthor = { name -> push(Screen.AuthorWorks(name), from = current) },
                                onSearchTag = { tag -> push(Screen.Search(tag), from = current) },
                                onOpenAlbum = { id -> push(Screen.Detail(id, clicks.launch), from = current) },
                            )
                        }
                    }

                    is Screen.Reader -> key(current.cid) {
                        val isCurrent = current === currentOverlay
                        // 換話時整塊重建：章節、頁碼、圖片緩存、書籤全部按新 cid 重新初始化，
                        // 避免沿用上一話的滾動位置（曾出現「第 3 話第 40 頁 → 第 4 話第 40 頁」）。
                        CompositionLocalProvider(LocalReaderWindowEffects provides readerEffects) {
                            val directory = current.directory ?: remember(current.aid) { com.jmreader.ui.reader.ReaderChaptersState(current.aid, container) }
                            ReaderScreen(
                                chaptersState = directory,
                                repo = repo,
                                albumId = current.aid,
                                cid = current.cid,
                                title = current.title,
                                restoreProgress = current.restoreProgress,
                                isActive = isCurrent,
                                onBack = { pop(current) },
                                onOpenChapter = { newCid, newTitle ->
                                    if (overlays.lastOrNull() === current) {
                                        overlays[overlays.lastIndex] = Screen.Reader(
                                            aid = current.aid,
                                            cid = newCid,
                                            title = newTitle,
                                            restoreProgress = false,
                                            directory = directory,
                                        )
                                    }
                                },
                            )
                        }
                    }

                    Screen.Downloads -> DownloadsScreen(
                        onBack = { pop(current) },
                        onRead = { task -> push(Screen.Reader(task.albumId, task.cid, listOf(task.albumTitle, task.title).filter { it.isNotBlank() }.distinct().joinToString(" · ")), from = current) },
                    )

                    Screen.Blocks -> BlocksScreen(repo = repo, onBack = { pop(current) })

                    Screen.Stats -> StatsScreen(onBack = { pop(current) })

                    Screen.Diagnostics -> DiagnosticsScreen(onBack = { pop(current) })
                }
                }
            }
        }
    }

    update?.let { info ->
        UpdateDialog(
            info = info,
            currentVersion = updateChecker.currentVersion,
            updating = updating,
            progress = updateProgress,
            updateChecker = updateChecker,
            scope = scope,
            onUpdatingChange = { updating = it },
            onProgressChange = { updateProgress = it },
            onDismiss = { update = null },
        )
    }
}
