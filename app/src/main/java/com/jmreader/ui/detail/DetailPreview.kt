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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.JmRepository
import com.jmreader.data.model.PageImage
import com.jmreader.ui.common.rememberToaster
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
    val slotBounds = remember(state) { mutableStateMapOf<Int, Rect>() }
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
                            if (page != null && coords.isAttached) slotBounds[page.page] = coords.boundsInWindow()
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
    originBoundsForPage: (Int) -> Rect? = { null },
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val saveWithPermission = com.jmreader.ui.reader.rememberGallerySaver()
    val toast = rememberToaster()
    val scope = rememberCoroutineScope()
    val screenWidth = remember { context.resources.displayMetrics.widthPixels }
    val loadedBitmaps = remember { mutableStateMapOf<Int, Bitmap>() }
    var zoomed by remember { mutableStateOf(false) }
    val motion = rememberViewerMotion(onDismiss)
    val pager = rememberPagerState(initialPage = initialIndex, pageCount = { pages.size })
    fun requestDismiss() = motion.dismiss(pager.currentPage)

    Dialog(
        onDismissRequest = ::requestDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        ConfigureEdgeToEdgeDialogWindow()
        val currentPage = pages.getOrNull(pager.currentPage)

        fun saveCurrent(bmp: Bitmap?, pageNumber: Int) {
            if (bmp == null) return
            scope.launch {
                val res = saveWithPermission(bmp, chapterId, pageNumber)
                toast(
                    res.fold(
                        onSuccess = { "已保存到相冊 Pictures/JMReader" },
                        onFailure = { "保存失敗：${it.message ?: "未知錯誤"}" },
                    ),
                )
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .drawBehind { drawRect(Color.Black.copy(alpha = motion.progress)) },
        ) {
            if (!motion.showingImage) {
                val currentBmp = currentPage?.let { loadedBitmaps[it.page] ?: initialThumbs[it.page] }
                FlyingViewerImage(
                    bitmap = currentBmp,
                    origin = currentPage?.let { originBoundsForPage(it.page) },
                    motion = motion,
                    cornerRadiusDp = 10f,
                )
            } else {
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
                                onLongPress = { bmp -> saveCurrent(bmp, page.page) },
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

            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .graphicsLayer {
                        val p = motion.progress
                        alpha = ((p - 0.35f) / 0.65f).coerceIn(0f, 1f)
                        translationY = -(1f - p) * 24f
                    }
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
                    .clip(CircleShape)
                    .background(Color(0xCC1C1C1E))
                    .border(0.5.dp, Color.White.copy(alpha = 0.20f), CircleShape)
                    .padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "第 ${currentPage?.page ?: 1} 頁",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                val currentBitmap = currentPage?.let { loadedBitmaps[it.page] }
                AnimatedVisibility(
                    visible = currentBitmap != null,
                    enter = fadeIn(tween(160, easing = MotionEaseOut)),
                    exit = ExitTransition.None,
                ) {
                    val bmp = currentBitmap ?: return@AnimatedVisibility
                    val pageNo = currentPage?.page ?: return@AnimatedVisibility
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0x330A84FF))
                            .clickable { saveCurrent(bmp, pageNo) }
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text("保存", color = Color(0xFF0A84FF), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                IconButton(onClick = ::requestDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "關閉", tint = Color.White)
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
            )
        },
        retry = retry,
    )
}

internal const val PREVIEW_COUNT = 4
internal const val PREVIEW_WIDTH_PX = 220
