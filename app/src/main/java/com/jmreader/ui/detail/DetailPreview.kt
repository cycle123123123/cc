package com.jmreader.ui.detail

import android.graphics.Bitmap

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository
import com.jmreader.data.model.PageImage
import com.jmreader.ui.reader.ZoomablePage
import com.jmreader.ui.theme.IosFillGray
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.MotionEaseOut

import kotlinx.coroutines.launch
/** 详情页顶部预览：从第一话随机取几页，还原后等比裁切；点开是全屏看图。 */
@Composable
internal fun PreviewStrip(
    repo: JmRepository,
    state: DetailPreviewState<Bitmap>,
) {
    val chapterId = state.chapterId
    val thumbs = state.thumbs
    val bitmapsByPage = remember(thumbs) { thumbs.associate { (page, bitmap) -> page.page to bitmap } }
    val slotBounds = remember(state) { mutableStateMapOf<Int, ViewerOrigin>() }
    var viewer by remember(state) { mutableStateOf<Pair<List<PageImage>, Int>?>(null) }
    val scope = rememberCoroutineScope()

    if (state.completed && thumbs.isEmpty()) return

    Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Text(
            text = "內頁預覽",
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = IosLabelPrimary,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        if (state.failed) {
            TextButton(onClick = { scope.launch { state.loadThumbnails(repo, retry = true) } }) { Text("預覽載入失敗，點擊重試") }
            if (thumbs.isEmpty()) return@Column
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val selectedPages = state.selectedPages
            val slotCount = if (state.comic == null) PREVIEW_COUNT else selectedPages.size
            val shape = RoundedCornerShape(10.dp)
            for (index in 0 until slotCount) {
                val page = selectedPages.getOrNull(index)
                val bitmap = page?.let { bitmapsByPage[it.page] }
                Box(
                    Modifier
                        .weight(1f)
                        .height(124.dp)
                        .onGloballyPositioned { coords ->
                            if (page != null && coords.isAttached) {
                                val origin = coords.viewerOrigin()
                                if (origin != null) slotBounds[page.page] = origin else slotBounds.remove(page.page)
                            }
                        }
                        .clip(shape)
                        .background(IosFillGray),
                ) {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = bitmap != null,
                        enter = fadeIn(tween(180, easing = MotionEaseOut)),
                        exit = ExitTransition.None,
                    ) {
                        if (page == null || bitmap == null) return@AnimatedVisibility
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "預覽第 ${page.page} 頁",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .border(0.5.dp, IosHairline, shape)
                                .clickable {
                                    val pages = thumbs.map { it.first }
                                    val clicked = pages.indexOfFirst { it.page == page.page }
                                    if (clicked >= 0) viewer = pages to clicked
                                },
                        )
                    }
                }
            }
        }
    }

    val data = state.comic
    val selection = viewer
    if (data != null && selection != null) {
        PreviewViewer(
            repo = repo,
            contentId = data.id.takeIf { it > 0 } ?: chapterId,
            chapterId = chapterId,
            scrambleId = data.scrambleId,
            pages = selection.first,
            initialIndex = selection.second,
            initialThumbs = bitmapsByPage,
            originBoundsForPage = { page -> slotBounds[page] },
            onDismiss = { viewer = null },
        )
    }
}

/** 全屏看图：左右滑动切页 + 双指/双击缩放 + 一键保存。 */
@Composable
internal fun PreviewViewer(
    repo: JmRepository,
    contentId: Long,
    chapterId: Long,
    scrambleId: Long,
    pages: List<PageImage>,
    initialIndex: Int,
    initialThumbs: Map<Int, Bitmap> = emptyMap(),
    originBoundsForPage: (Int) -> ViewerOrigin? = { null },
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val screenWidth = remember { context.resources.displayMetrics.widthPixels }
    val loadedBitmaps = remember { mutableStateMapOf<Int, Bitmap>() }
    var zoomed by remember { mutableStateOf(false) }
    val motion = rememberViewerMotion(onDismiss)
    val pager = rememberPagerState(initialPage = initialIndex, pageCount = { pages.size })

    val currentPage = pages.getOrNull(pager.currentPage) ?: return
    val currentBitmap = loadedBitmaps[currentPage.page]
    val currentThumb = initialThumbs[currentPage.page]
    val origin = originBoundsForPage(currentPage.page)
    fun requestDismiss() {
        val index = pager.currentPage
        val page = pages[index].page
        motion.dismiss(loadedBitmaps[page] ?: initialThumbs[page], originBoundsForPage(page), index)
    }
    FullscreenImageDialog(
        motion = motion,
        requestDismiss = ::requestDismiss,
        title = "第 ${currentPage.page} 頁",
        fileId = chapterId,
        pageNumber = currentPage.page,
        saveBitmap = currentBitmap,
        flightBitmap = currentThumb,
        origin = origin,
        cornerRadiusDp = 10f,
    ) { save ->
        HorizontalPager(
            state = pager,
            userScrollEnabled = !zoomed,
            modifier = Modifier.fillMaxSize(),
        ) { pageIndex ->
            val page = pages[pageIndex]
            var failed by remember(page.page) { mutableStateOf(false) }

            LaunchedEffect(page.page, failed) {
                if (failed || loadedBitmaps[page.page] != null) return@LaunchedEffect
                val loaded = runCatchingCancellable {
                    repo.loadPage(
                        cid = chapterId,
                        page = page.page,
                        url = page.image,
                        aid = contentId,
                        scrambleId = scrambleId,
                        targetWidth = screenWidth,
                    )
                }.getOrNull()
                if (loaded != null) loadedBitmaps[page.page] = loaded else failed = true
            }

            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val image = loadedBitmaps[page.page] ?: initialThumbs[page.page]
                if (image == null && !failed) CircularProgressIndicator(color = Color.White)
                AnimatedVisibility(
                    visible = image != null,
                    enter = fadeIn(tween(160, easing = MotionEaseOut)),
                    exit = ExitTransition.None,
                ) {
                    val ready = image ?: return@AnimatedVisibility
                    ZoomablePage(
                        bitmap = ready,
                        description = "第 ${page.page} 頁",
                        onTap = { requestDismiss() },
                        onZoomChanged = { if (pageIndex == pager.currentPage) zoomed = it },
                        onLongPress = { bmp -> save(bmp, page.page) },
                        onTransform = { scale, pan -> motion.updateTransform(pageIndex, scale, pan) },
                    )
                }
                if (failed) {
                    TextButton(
                        onClick = { failed = false },
                        modifier = Modifier
                            .align(if (image == null) Alignment.Center else Alignment.BottomCenter)
                            .navigationBarsPadding()
                            .padding(16.dp)
                            .background(Color(0xCC1C1C1E), CircleShape),
                    ) {
                        Text("高清圖片載入失敗，點擊重試", color = Color.White)
                    }
                }
            }
        }
    }
}

internal suspend fun DetailPreviewState<Bitmap>.loadThumbnails(
    repo: JmRepository,
    retry: Boolean = false,
) {
    load(
        read = { repo.comicRead(chapterId) },
        thumbnail = { data, page ->
            repo.loadPage(
                cid = chapterId,
                page = page.page,
                url = page.image,
                aid = data.id.takeIf { it > 0 } ?: chapterId,
                scrambleId = data.scrambleId,
                targetWidth = PREVIEW_WIDTH_PX,
                thumbnail = true,
            )
        },
        retry = retry,
    )
}

internal const val PREVIEW_COUNT = 4
internal const val PREVIEW_WIDTH_PX = 220
