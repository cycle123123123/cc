package com.jmreader.ui.detail

import android.graphics.Bitmap

import androidx.compose.foundation.Image
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import android.graphics.drawable.BitmapDrawable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.drawable.toBitmap

import com.jmreader.core.formatCount
import com.jmreader.data.JmRepository
import com.jmreader.data.local.LastRead
import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.AlbumDetail
import com.jmreader.ui.common.formatEpochSeconds
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.components.AlbumCard
import com.jmreader.ui.components.distinctAlbumsById
import com.jmreader.ui.reader.ZoomablePage
import com.jmreader.ui.reader.savePageToGallery
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosBlueSoft
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosFillGray
import com.jmreader.ui.theme.IosGroupedBg
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.IosLabelSecondary
import com.jmreader.ui.theme.IosPink
import com.jmreader.ui.theme.IosSeparator
import com.jmreader.ui.theme.JmPalette
import com.jmreader.ui.theme.MotionEaseOut

import kotlinx.coroutines.launch

import com.jmreader.ui.navigation.DetailCoverWidth
import com.jmreader.ui.navigation.detailCoverReveal
import com.jmreader.ui.navigation.DetailCardInset
import androidx.compose.runtime.State
import androidx.compose.ui.graphics.graphicsLayer
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
/** iOS App Store 风格四栏横向数据条（上下细线 + 竖向短分割线） */
@Composable
internal fun DetailStatsRow(
    pages: String,
    views: String,
    likes: String,
    comments: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider(thickness = 0.5.dp, color = IosSeparator)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DetailStatCell(top = "頁數", value = pages, sub = "頁", modifier = Modifier.weight(1f))
            VerticalShortDivider()
            DetailStatCell(top = "點閱", value = views, sub = "次", modifier = Modifier.weight(1f))
            VerticalShortDivider()
            DetailStatCell(top = "喜愛", value = likes, sub = "讚", modifier = Modifier.weight(1f))
            VerticalShortDivider()
            DetailStatCell(top = "討論", value = comments, sub = "則", modifier = Modifier.weight(1f))
        }
        HorizontalDivider(thickness = 0.5.dp, color = IosSeparator)
    }
}

@Composable
private fun VerticalShortDivider() {
    Box(
        Modifier
            .width(0.5.dp)
            .height(28.dp)
            .background(IosSeparator),
    )
}

@Composable
private fun DetailStatCell(top: String, value: String, sub: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = top,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = IosLabelSecondary,
        )
        Text(
            text = value,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = IosLabelPrimary,
            modifier = Modifier.padding(vertical = 1.dp),
        )
        Text(
            text = sub,
            fontSize = 10.sp,
            color = IosLabelSecondary,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Header(
    coverProgress: State<Float>?,
    coverBitmap: Bitmap?,
    repo: JmRepository,
    album: AlbumDetail,
    isFavorite: Boolean,
    isSingleChapter: Boolean = false,
    onReadFirst: () -> Unit,
    onDownloadFirst: () -> Unit = {},
    onOpenAuthor: (String) -> Unit,
    onFavorite: () -> Unit,
    onLike: () -> Unit,
    onBlockAuthor: (String) -> Unit,
    resumeChapter: LastRead? = null,
    resumeChapterNumber: Int? = null,
    onContinue: (() -> Unit)? = null,
) {
    val coverShape = RoundedCornerShape(12.dp)
    val coverUrl = repo.coverUrl(album.id.toString())
    var showCoverViewer by remember(album.id) { mutableStateOf(false) }
    var coverBounds by remember(album.id) { mutableStateOf<Rect?>(null) }
    var loadedCoverBitmap by remember(album.id) { mutableStateOf(coverBitmap) }
    // 只有記錄落在當前目錄裡（DetailScreen 已校驗）才進入續讀態
    val resuming = resumeChapter != null && onContinue != null
    val readLabel = when {
        !resuming -> "開始閱讀"
        isSingleChapter -> "繼續閱讀"
        resumeChapterNumber != null && resumeChapterNumber > 0 -> "繼續第${resumeChapterNumber}話"
        else -> "繼續閱讀"
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(
            modifier = Modifier
                .width(DetailCoverWidth)
                .aspectRatio(3f / 4f)
                .onGloballyPositioned { coords ->
                    if (coords.isAttached) coverBounds = coords.boundsInWindow()
                }
                .graphicsLayer {
                    val progress = coverProgress?.value ?: 1f
                    alpha = detailCoverReveal(progress)
                }
                .shadow(4.dp, coverShape, clip = false)
                .clip(coverShape)
                .background(IosFillGray)
                .border(0.5.dp, IosHairline, coverShape)
                .clickable { showCoverViewer = true },
        ) {
            if (coverBitmap != null) {
                Image(coverBitmap.asImageBitmap(), album.name, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
            } else {
                AsyncImage(
                    model = coverUrl,
                    contentDescription = album.name,
                    modifier = Modifier.matchParentSize(),
                    contentScale = ContentScale.Crop,
                    onSuccess = { result ->
                        (result.result.drawable as? BitmapDrawable)?.bitmap?.let { loadedCoverBitmap = it }
                    },
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = album.name,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = IosLabelPrimary,
                lineHeight = 22.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (album.author.isNotEmpty()) {
                val firstAuthor = album.author.joinToString(" ").trim()
                Text(
                    text = firstAuthor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = IosBlue,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable { onOpenAuthor(firstAuthor) },
                )
                // 低频操作，放在作者名下方，不和主操作按钮抢注意力
                Text(
                    text = "屏蔽作者",
                    fontSize = 11.sp,
                    color = IosLabelSecondary,
                    modifier = Modifier
                        .clickable { if (firstAuthor.isNotBlank()) onBlockAuthor(firstAuthor) }
                        .padding(vertical = 1.dp),
                )
            }
            if (album.addTime.isNotBlank()) {
                Text(
                    text = "上架於 ${formatEpochSeconds(album.addTime)} · JM${album.id}",
                    fontSize = 11.sp,
                    color = IosLabelSecondary,
                )
            }

        }
    }

    // iOS App Store 主操作栏：整行排布，不再挤在封面右侧的窄栏里；
    // 单话本多一个「下载」，放不下时由 FlowRow 自动换行。
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(IosBlue)
                        .clickable(onClick = onContinue ?: onReadFirst)
                        .height(34.dp)
                        .padding(horizontal = if (resuming) 16.dp else 20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = readLabel,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // 單話本：直接给一个「下載」入口，省得进目录
                if (isSingleChapter) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(IosBlueSoft)
                            .clickable(onClick = onDownloadFirst)
                            .height(34.dp)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.Download,
                                contentDescription = "下載",
                                modifier = Modifier.size(15.dp),
                                tint = IosBlue,
                            )
                            Text(
                                text = " 下載",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = IosBlue,
                            )
                        }
                    }
                }

                // 收藏按钮
                val favBg by animateColorAsState(
                    if (isFavorite) IosBlueSoft else IosFillGray,
                    tween(160, easing = MotionEaseOut),
                    label = "favBg",
                )
                val favIconTint by animateColorAsState(
                    if (isFavorite) IosBlue else IosLabelSecondary,
                    tween(160, easing = MotionEaseOut),
                    label = "favIconTint",
                )
                val favTextColor by animateColorAsState(
                    if (isFavorite) IosBlue else IosLabelPrimary,
                    tween(160, easing = MotionEaseOut),
                    label = "favTextColor",
                )
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(favBg)
                        .clickable(onClick = onFavorite)
                        .height(34.dp)
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.Star,
                            contentDescription = "收藏",
                            modifier = Modifier.size(16.dp),
                            tint = favIconTint,
                        )
                        Text(
                            text = if (isFavorite) " 已藏" else " 收藏",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = favTextColor,
                        )
                    }
                }

                // 点赞按钮
                val likeBg by animateColorAsState(
                    when {
                        !album.liked -> IosFillGray
                        JmPalette.dark -> IosPink.copy(alpha = 0.18f)
                        else -> Color(0xFFFFE5EA)
                    },
                    tween(160, easing = MotionEaseOut),
                    label = "likeBg",
                )
                val likeTint by animateColorAsState(
                    if (album.liked) IosPink else IosLabelSecondary,
                    tween(160, easing = MotionEaseOut),
                    label = "likeTint",
                )
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(likeBg)
                        .clickable(onClick = onLike),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.ThumbUp,
                        contentDescription = "點讚",
                        modifier = Modifier.size(15.dp),
                        tint = likeTint,
                    )
                }
    }

    if (showCoverViewer) {
        CoverViewerDialog(
            coverUrl = coverUrl,
            albumId = album.id,
            originBounds = coverBounds,
            placeholderBitmap = loadedCoverBitmap ?: coverBitmap,
            onDismiss = { showCoverViewer = false },
        )
    }
}

/** 「详情」页顶部整张卡片：封面/操作栏 + 数据条 + 内页预览。 */
@Composable
internal fun DetailHeaderCard(
    coverProgress: State<Float>?,
    coverBitmap: Bitmap?,
    repo: JmRepository,
    album: AlbumDetail,
    isFavorite: Boolean,
    isSingleChapter: Boolean,
    preview: DetailPreviewState<Bitmap>?,
    forumTotal: Int,
    resumeChapter: LastRead?,
    resumeChapterNumber: Int?,
    onReadFirst: () -> Unit,
    onDownloadFirst: () -> Unit,
    onOpenAuthor: (String) -> Unit,
    onFavorite: () -> Unit,
    onLike: () -> Unit,
    onBlockAuthor: (String) -> Unit,
    onContinue: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(IosCardWhite)
            .border(0.5.dp, IosHairline, RoundedCornerShape(16.dp))
            .padding(DetailCardInset),
    ) {
        Header(
            coverProgress = coverProgress,
            coverBitmap = coverBitmap,
            repo = repo,
            album = album,
            isFavorite = isFavorite,
            isSingleChapter = isSingleChapter,
            onReadFirst = onReadFirst,
            onDownloadFirst = onDownloadFirst,
            onOpenAuthor = onOpenAuthor,
            onFavorite = onFavorite,
            onLike = onLike,
            onBlockAuthor = onBlockAuthor,
            resumeChapter = resumeChapter,
            resumeChapterNumber = resumeChapterNumber,
            onContinue = onContinue,
        )

        DetailStatsRow(
            pages = album.totalPhotos.toString(),
            views = formatCount(album.viewCount),
            likes = formatCount(album.likes),
            comments = formatCount(forumTotal),
            modifier = Modifier.padding(top = 14.dp),
        )

        preview?.let {
            PreviewStrip(repo = repo, albumId = album.id, state = it)
        }
    }
}

/** 「详情」页的作者 / 标签 / 简介卡片。 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun DetailInfoCard(
    album: AlbumDetail,
    onOpenAuthor: (String) -> Unit,
    onSearchTag: (String) -> Unit,
    onBlockTag: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(IosCardWhite)
            .border(0.5.dp, IosHairline, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (album.author.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "作者",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = IosLabelSecondary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // 接口会把作者名按空格拆成多项（如 ["STUDIO","J"]），这里合并回一个
                    val authorName = album.author.joinToString(" ").trim()
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(IosBlueSoft)
                            .clickable { onOpenAuthor(authorName) }
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = authorName,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = IosBlue,
                        )
                    }
                }
            }
        }
        if (album.tags.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "標籤",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = IosLabelSecondary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    album.tags.forEach { tag ->
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(IosGroupedBg)
                                .combinedClickable(
                                    onClick = { onSearchTag(tag) },
                                    onLongClick = { onBlockTag(tag) },
                                )
                                .padding(horizontal = 12.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = "#$tag",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = IosLabelPrimary,
                            )
                        }
                    }
                }
            }
        }
        if (album.description.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "簡介",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = IosLabelSecondary,
                )
                Text(
                    text = album.description,
                    fontSize = 13.sp,
                    color = IosLabelPrimary,
                    lineHeight = 19.sp,
                )
            }
        }
    }
}

/** 「同作者作品」横滑卡片区。 */
@Composable
internal fun SameAuthorSection(
    repo: JmRepository,
    works: List<AlbumBrief>,
    onOpen: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uniqueWorks = remember(works) { distinctAlbumsById(works) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(IosCardWhite)
            .border(0.5.dp, IosHairline, RoundedCornerShape(14.dp))
            .padding(vertical = 14.dp),
    ) {
        Text(
            text = "同作者作品",
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = IosLabelPrimary,
            modifier = Modifier.padding(horizontal = 14.dp),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(top = 10.dp),
        ) {
            items(items = uniqueWorks, key = { it.id }) { work ->
                Box(Modifier.width(96.dp)) {
                    AlbumCard(
                        repo = repo,
                        album = work,
                        onClick = {
                            work.id.toLongOrNull()?.let(onOpen)
                        },
                        compact = true,
                    )
                }
            }
        }
    }
}

/** 封面全屏高清预览器：双指/双击缩放 + 一键或长按保存到相册。 */
@Composable
private fun CoverViewerDialog(
    coverUrl: String,
    albumId: Long,
    originBounds: Rect?,
    placeholderBitmap: Bitmap?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val toast = rememberToaster()
    val scope = rememberCoroutineScope()
    var bitmap by remember(coverUrl) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(coverUrl) { mutableStateOf(false) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val progress = remember { Animatable(0f) }
    var closing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        progress.animateTo(1f, tween(VIEWER_OPEN_MS, easing = ViewerOpenEasing))
    }

    fun requestDismiss() {
        if (closing) return
        closing = true
        scope.launch {
            try {
                progress.animateTo(0f, tween(VIEWER_CLOSE_MS, easing = ViewerCloseEasing))
            } finally {
                onDismiss()
            }
        }
    }

    LaunchedEffect(coverUrl) {
        failed = false
        val req = ImageRequest.Builder(context)
            .data(coverUrl)
            .allowHardware(false)
            .build()
        val res = context.imageLoader.execute(req)
        val bmp = (res as? SuccessResult)?.drawable?.toBitmap()
        if (bmp != null) bitmap = bmp else failed = true
    }

    fun saveCover(bmp: Bitmap) {
        scope.launch {
            val res = savePageToGallery(context, bmp, albumId, 0)
            toast(
                res.fold(
                    onSuccess = { "已保存封面到相冊 Pictures/JMReader" },
                    onFailure = { "保存失敗：${it.message ?: "未知錯誤"}" },
                ),
            )
        }
    }

    Dialog(
        onDismissRequest = ::requestDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        ConfigureEdgeToEdgeDialogWindow()
        val p = progress.value
        val activeBitmap = bitmap ?: placeholderBitmap
        Box(
            Modifier
                .fillMaxSize()
                .onSizeChanged { containerSize = it }
                .background(Color.Black.copy(alpha = p)),
        ) {
            if (p < 0.999f) {
                FlyingViewerImage(
                    bitmap = activeBitmap,
                    origin = originBounds,
                    container = containerSize,
                    progress = p,
                    cornerRadiusDp = 12f,
                )
            } else if (activeBitmap != null) {
                ZoomablePage(
                    bitmap = activeBitmap,
                    description = "作品封面",
                    onTap = { requestDismiss() },
                    onZoomChanged = {},
                    onLongPress = ::saveCover,
                )
            } else if (failed) {
                Text(
                    text = "封面載入失敗",
                    color = Color.White.copy(alpha = 0.7f),
                    fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .graphicsLayer {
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
                    text = "JM$albumId 封面",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                AnimatedVisibility(
                    visible = activeBitmap != null,
                    enter = fadeIn(tween(160, easing = MotionEaseOut)),
                    exit = ExitTransition.None,
                ) {
                    val bmp = activeBitmap ?: return@AnimatedVisibility
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0x330A84FF))
                            .clickable { saveCover(bmp) }
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                    ) {
                        Text(
                            text = "保存",
                            color = Color(0xFF0A84FF),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                IconButton(onClick = ::requestDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "關閉", tint = Color.White)
                }
            }
        }
    }
}
