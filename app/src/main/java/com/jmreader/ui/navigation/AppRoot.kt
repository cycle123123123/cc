package com.jmreader.ui.navigation

import android.app.Activity

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView

import com.jmreader.data.JmRepository
import com.jmreader.data.update.UpdateCheckResult
import com.jmreader.data.update.UpdateInfo
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.components.LocalMetaBadgesActive
import com.jmreader.ui.detail.DetailScreen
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
fun AppRoot(repo: JmRepository) {
    val clicks = remember { CoverClicks() }
    CompositionLocalProvider(LocalCoverClicks provides clicks) {
        AppNavigation(repo, clicks)
    }
}

private data class NavFrame(val screen: Screen?, val depth: Int)

@Composable
private fun AppNavigation(repo: JmRepository, clicks: CoverClicks) {
    var movingDetail by remember { mutableStateOf<Screen.Detail?>(null) }
    var tab by remember { mutableStateOf(RootTab.HOME) }
    val overlays = remember { mutableStateListOf<Screen>() }
    val homeState = remember { HomeState() }
    val discoverState = remember { DiscoverState() }
    val libraryState = remember { LibraryState() }
    val scope = rememberCoroutineScope()
    val container = LocalAppContainer.current
    // 「我的」底栏小红点：只在有追更提醒时亮
    val member by repo.auth.member.collectAsState()
    val pendingWatchCount = member?.uid?.let { uid ->
        key(uid) { container.favoriteWatch.snapshot(uid).collectAsState().value.pendingCount }
    } ?: 0
    val toaster = rememberToaster()

    // 应用内更新：启动时查一次（6 小时内不重复查）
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

    fun checkUpdate(manual: Boolean) {
        scope.launch {
            if (!manual) {
                update = updateChecker.checkIfDue()
                return@launch
            }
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

    fun push(screen: Screen) {
        movingDetail = screen as? Screen.Detail
        overlays.add(screen)
    }

    fun pop() {
        if (overlays.isNotEmpty()) {
            movingDetail = overlays.removeAt(overlays.lastIndex) as? Screen.Detail
        }
    }

    BackHandler(enabled = overlays.isNotEmpty() || tab != RootTab.HOME) {
        if (overlays.isNotEmpty()) pop() else tab = RootTab.HOME
    }

    val backdrop = rememberBackdropSource(enabled = overlays.isEmpty())

    LaunchedEffect(tab, overlays.isEmpty()) {
        if (overlays.isEmpty()) {
            withFrameNanos { }
            backdrop.requestCapture(force = true)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Scaffold(bottomBar = {}) { padding ->
            CompositionLocalProvider(LocalMetaBadgesActive provides overlays.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .backdropSource(backdrop),
                ) {
                    when (tab) {
                        RootTab.HOME -> HomeScreen(
                            repo = repo,
                            state = homeState,
                            onOpen = { push(Screen.Detail(it, clicks.origin)) },
                            onContinue = { item -> push(Screen.Reader(item.albumId, item.cid, item.title)) },
                            onSearch = { push(Screen.Search()) },
                        )

                        RootTab.DISCOVER -> DiscoverScreen(
                            repo = repo,
                            state = discoverState,
                            onOpen = { push(Screen.Detail(it, clicks.origin)) },
                            onSearchTag = { push(Screen.Search(it)) },
                        )

                        RootTab.ME -> LibraryScreen(
                            repo = repo,
                            state = libraryState,
                            onStats = { push(Screen.Stats) },
                            onDiagnostics = { push(Screen.Diagnostics) },
                            onOpen = { push(Screen.Detail(it, clicks.origin)) },
                            onDownloads = { push(Screen.Downloads) },
                            onBlocks = { push(Screen.Blocks) },
                            onCheckUpdate = { checkUpdate(true) },
                        )
                    }
                }
            }
        }

        // 悬浮玻璃底栏：单独一层盖在内容之上，采样层里不含它自己
        if (overlays.isEmpty()) {
            GlassBottomBar(
                selected = tab,
                onSelect = { tab = it },
                source = backdrop,
                meBadge = pendingWatchCount > 0,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
    val currentOverlay = overlays.lastOrNull()
    val currentDepth = overlays.size
    val activity = LocalContext.current as? Activity
    val view = LocalView.current
    val readerEffects = remember(activity, view) {
        ReaderWindowEffectsController(AndroidReaderSystemEffects(activity, view))
    }
    val readerOpen = currentOverlay is Screen.Reader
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
            val change = when {
                initialState.depth == targetState.depth ->
                    fadeIn(tween(160)) togetherWith fadeOut(tween(140))
                detail?.origin != null -> {
                    val settle = spring<Float>(dampingRatio = 0.92f, stiffness = 400f)
                    if (forward) {
                        fadeIn(tween(140)) togetherWith
                            (scaleOut(settle, targetScale = 0.965f) + fadeOut(tween(210)))
                    } else {
                        (scaleIn(settle, initialScale = 0.965f) + fadeIn(tween(200))) togetherWith
                            fadeOut(tween(190, delayMillis = 70))
                    }
                }
                forward ->
                    (slideInHorizontally(spring(0.94f, 390f)) { it } + fadeIn(tween(110))) togetherWith
                        (slideOutHorizontally(tween(290)) { -it / 5 } + fadeOut(tween(260)))
                else ->
                    (slideInHorizontally(tween(280)) { -it / 5 } + fadeIn(tween(180))) togetherWith
                        (slideOutHorizontally(tween(290)) { it } + fadeOut(tween(130, 160)))
            }
            change.apply { targetContentZIndex = targetState.depth.toFloat() }
        },
        label = "overlayNav",
    ) { frame ->
        val current = frame.screen
        if (current == null) {
            Spacer(Modifier)
        } else {
            CompositionLocalProvider(LocalMetaBadgesActive provides (current === currentOverlay)) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                when (current) {
                    is Screen.Search -> SearchScreen(
                        repo = repo,
                        state = current.state,
                        onBack = { pop() },
                        onOpen = { push(Screen.Detail(it, clicks.origin)) },
                        initialQuery = current.query,
                    )

                    is Screen.AuthorWorks -> AuthorWorksScreen(
                        repo = repo,
                        authorName = current.name,
                        state = current.state,
                        onBack = { pop() },
                        onOpen = { push(Screen.Detail(it, clicks.origin)) },
                    )

                    is Screen.Detail -> {
                        val origin = current.origin
                        val flight = if (origin != null && movingDetail === current) {
                            val progress = transition.animateFloat(
                                transitionSpec = { tween(310, easing = CoverEasing) },
                                label = "coverFlight",
                            ) { if (it == EnterExitState.Visible) 1f else 0f }
                            CoverFlight(origin, progress)
                        } else null
                        CompositionLocalProvider(LocalCoverFlight provides flight) {
                            DetailScreen(
                                repo = repo,
                                albumId = current.id,
                                onBack = { pop() },
                                onRead = { cid, title -> push(Screen.Reader(current.id, cid, title)) },
                                onOpenAuthor = { name -> push(Screen.AuthorWorks(name)) },
                                onSearchTag = { tag -> push(Screen.Search(tag)) },
                                onOpenAlbum = { id -> push(Screen.Detail(id, clicks.origin)) },
                            )
                        }
                    }

                    is Screen.Reader -> key(current.cid) {
                        val isCurrent = current === currentOverlay
                        // 換話時整塊重建：章節、頁碼、圖片緩存、書籤全部按新 cid 重新初始化，
                        // 避免沿用上一話的滾動位置（曾出現「第 3 話第 40 頁 → 第 4 話第 40 頁」）。
                        CompositionLocalProvider(LocalReaderWindowEffects provides readerEffects) {
                            ReaderScreen(
                                repo = repo,
                                albumId = current.aid,
                                cid = current.cid,
                                title = current.title,
                                restoreProgress = current.restoreProgress,
                                isActive = isCurrent,
                                onBack = {
                                    if (overlays.lastOrNull() === current) pop()
                                },
                                onOpenChapter = { newCid, newTitle ->
                                    if (overlays.lastOrNull() === current) {
                                        overlays[overlays.lastIndex] = Screen.Reader(
                                            aid = current.aid,
                                            cid = newCid,
                                            title = newTitle,
                                            restoreProgress = false,
                                        )
                                    }
                                },
                            )
                        }
                    }

                    Screen.Downloads -> DownloadsScreen(
                        onBack = { pop() },
                        onRead = { task -> push(Screen.Reader(task.albumId, task.cid, task.title)) },
                    )

                    Screen.Blocks -> BlocksScreen(repo = repo, onBack = { pop() })

                    Screen.Stats -> StatsScreen(onBack = { pop() })

                    Screen.Diagnostics -> DiagnosticsScreen(onBack = { pop() })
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
