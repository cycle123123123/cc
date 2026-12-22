package com.jmreader.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.data.download.DownloadTask
import com.jmreader.data.model.ChapterEntry
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosBlueSoft
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.IosLabelSecondary
@Composable
internal fun ChapterRow(
    chapter: ChapterEntry,
    onRead: () -> Unit,
    onDownload: () -> Unit,
    isResume: Boolean = false,
    task: DownloadTask? = null,
    downloadsReady: Boolean = true,
) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(IosCardWhite)
            .border(0.5.dp, if (isResume) IosBlue.copy(alpha = 0.35f) else IosHairline, shape)
            .clickable(onClick = onRead)
            .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 續讀行：左側藍色豎條 + 「續讀」小膠囊，和普通章節一眼區分
        if (isResume) {
            Box(
                Modifier
                    .padding(end = 10.dp)
                    .width(3.dp)
                    .height(26.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(IosBlue),
            )
        }
        Text(
            text = chapter.title,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = IosLabelPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (isResume) {
            Box(
                modifier = Modifier
                    .padding(start = 8.dp)
                    .clip(CircleShape)
                    .background(IosBlueSoft)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "續讀",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = IosBlue,
                )
            }
        }
        Box(
            modifier = Modifier
                .padding(start = 8.dp)
                .clip(CircleShape)
                .background(IosBlueSoft)
                .clickable(onClick = onRead)
                .padding(horizontal = 14.dp, vertical = 5.dp),
        ) {
            Text(
                text = "閱讀",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = IosBlue,
            )
        }
        when {
            task?.isDone == true -> Box(
                modifier = Modifier
                    .padding(start = 8.dp)
                    .clip(CircleShape)
                    .background(IosBlueSoft)
                    .clickable(onClick = onRead)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = "✓ 已下載",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = IosBlue,
                )
            }

            task != null && (task.isRunning || task.status == DownloadTask.STATUS_PENDING) -> Text(
                text = if (task.totalPages > 0) "${(task.progress * 100).toInt()}%" else "等待中",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = IosBlue,
                modifier = Modifier.padding(horizontal = 10.dp),
            )

            !downloadsReady -> IconButton(onClick = {}, enabled = false) {
                Icon(
                    Icons.Filled.Download,
                    contentDescription = "讀取下載狀態中",
                    tint = IosLabelSecondary.copy(alpha = 0.45f),
                    modifier = Modifier.size(20.dp),
                )
            }

            task?.isFailed == true -> IconButton(onClick = onDownload) {
                Icon(
                    Icons.Filled.Download,
                    contentDescription = "下載失敗，點擊重試",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp),
                )
            }

            else -> IconButton(onClick = onDownload) {
                Icon(
                    Icons.Filled.Download,
                    contentDescription = "下載",
                    tint = IosBlue,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** 详情页里的章节列表项；[preview] 为首页预览（key 前缀不同，只展示前几话）。 */
internal fun LazyListScope.chapterItems(
    chapters: List<ChapterEntry>,
    resumeCid: Long?,
    preview: Boolean = false,
    taskByCid: Map<Long, DownloadTask> = emptyMap(),
    downloadsReady: Boolean = true,
    onRead: (ChapterEntry) -> Unit,
    onDownload: (ChapterEntry) -> Unit,
) {
    items(items = chapters, key = { if (preview) "preview_ch_${it.id}" else it.id }) { chapter ->
        ChapterRow(
            chapter = chapter,
            onRead = { onRead(chapter) },
            isResume = resumeCid != null && chapter.id == resumeCid,
            onDownload = { onDownload(chapter) },
            task = taskByCid[chapter.id],
            downloadsReady = downloadsReady,
        )
    }
}

/** 「详情」页里的章节预览：标题 + 前 5 话 + 查看全部。 */
internal fun LazyListScope.chapterPreviewSection(
    chapters: List<ChapterEntry>,
    resumeCid: Long?,
    taskByCid: Map<Long, DownloadTask> = emptyMap(),
    downloadsReady: Boolean = true,
    reversed: Boolean = false,
    onRead: (ChapterEntry) -> Unit,
    onDownload: (ChapterEntry) -> Unit,
    onDownloadAll: () -> Unit,
    onToggleOrder: () -> Unit,
    onViewAll: () -> Unit,
) {
    item {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "章節列表（共 ${chapters.size} 話）",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = IosLabelPrimary,
                modifier = Modifier.weight(1f).padding(top = 4.dp),
            )
            if (chapters.isNotEmpty()) {
                TextButton(onClick = onToggleOrder) {
                    Text(if (reversed) "倒序 ↓" else "正序 ↑", color = IosLabelSecondary, fontSize = 12.sp)
                }
                TextButton(onClick = onDownloadAll) {
                    Text("下載全部", color = IosBlue, fontSize = 12.sp)
                }
            }
        }
    }
    chapterItems(
        chapters = chapters.take(5),
        resumeCid = resumeCid,
        preview = true,
        taskByCid = taskByCid,
        downloadsReady = downloadsReady,
        onRead = onRead,
        onDownload = onDownload,
    )
    if (chapters.size > 5) {
        item {
            TextButton(
                onClick = onViewAll,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("查看全部 ${chapters.size} 話 ›", color = IosBlue, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
