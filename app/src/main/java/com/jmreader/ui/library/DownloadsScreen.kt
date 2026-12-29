package com.jmreader.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.data.download.DownloadRepository
import com.jmreader.data.download.DownloadTask
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.components.IosNavigationBar
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosFillGray
import com.jmreader.ui.theme.IosGroupedBg
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.IosLabelSecondary

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
@Composable
fun DownloadsScreen(onBack: () -> Unit, onRead: (DownloadTask) -> Unit = {}) {
    val container = LocalAppContainer.current
    val downloads = container.downloads
    val state by downloads.state.collectAsState()
    val tasks = state.tasks
    val scope = rememberCoroutineScope()
    val toast = rememberToaster()

    // 首次進入才觸發後台一次性掃描；未就緒前顯示讀取中，不閃假空列表
    LaunchedEffect(downloads) { downloads.ensureInitialized() }

    val pendingDelete = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<DownloadTask?>(null) }
    pendingDelete.value?.let { target ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDelete.value = null },
            title = { Text("刪除本機下載？") },
            text = { Text(target.title) },
            dismissButton = { TextButton(onClick = { pendingDelete.value = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete.value = null
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        ensureActive()
                        downloads.delete(target.cid).onFailure {
                            pendingDelete.value = target
                            toast(it.message ?: DownloadRepository.DELETE_ERROR, long = true)
                        }
                    }
                }) { Text("刪除") }
            },
        )
    }
    Scaffold(
        containerColor = IosGroupedBg,
        topBar = { IosNavigationBar(title = "下載管理", onBack = onBack) },
    ) { padding ->
        when {
            !state.initialized && tasks.isEmpty() -> {
                Column(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator(color = IosBlue)
                    Text(
                        text = "讀取下載列表…",
                        color = IosLabelSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
            tasks.isEmpty() && state.cleanup.isEmpty() -> {
                Column(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("沒有下載任務", color = IosLabelSecondary)
                }
            }
            else -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(items = state.cleanup.sorted(), key = { "remaining-$it" }) { cid ->
                        TextButton(onClick = {
                            pendingDelete.value = DownloadTask(cid, cid, "殘留檔案 $cid", 0)
                        }) { Text("下載 $cid 有殘留檔案，點擊清理") }
                    }
                    items(items = tasks, key = { it.cid }) { task ->
                        DownloadRow(
                            task = task,
                            onPause = {
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    ensureActive()
                                    downloads.pause(task.cid).onFailure {
                                        toast(it.message ?: DownloadRepository.META_WRITE_ERROR, long = true)
                                    }
                                }
                            },
                            onResume = {
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    ensureActive()
                                    downloads.resume(task.cid).onFailure {
                                        toast(it.message ?: DownloadRepository.META_WRITE_ERROR, long = true)
                                    }
                                }
                            },
                            onDelete = { pendingDelete.value = task },
                            onRead = {
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    ensureActive()
                                    downloads.verifyCompleted(task.cid)
                                        .onSuccess { verified ->
                                            when {
                                                verified == null -> Unit
                                                verified.isDone -> onRead(verified)
                                                else -> toast(
                                                    verified.error ?: DownloadRepository.INCOMPLETE_ERROR,
                                                    long = true,
                                                )
                                            }
                                        }
                                        .onFailure {
                                            toast(it.message ?: DownloadRepository.META_WRITE_ERROR, long = true)
                                        }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadRow(
    task: DownloadTask,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onDelete: () -> Unit,
    onRead: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(IosCardWhite)
            .border(0.5.dp, IosHairline, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Text(
            text = com.jmreader.ui.detail.chapterLabel(task.albumTitle, task.title.ifBlank { "章節 ${task.cid}" }),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = IosLabelPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${task.completed} / ${task.totalPages}  ·  ${statusLabel(task)}",
                fontSize = 12.sp,
                color = if (task.isFailed) MaterialTheme.colorScheme.error else IosLabelSecondary,
            )
            Row {
                when {
                    task.isDone -> {
                        TextButton(onClick = onRead) { Text("閱讀", color = IosBlue) }
                        TextButton(onClick = onDelete) {
                            Text("刪除", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    task.isRunning || task.status == DownloadTask.STATUS_PENDING -> {
                        TextButton(onClick = onPause) { Text("暫停", color = IosBlue) }
                        TextButton(onClick = onDelete) { Text("刪除", color = MaterialTheme.colorScheme.error) }
                    }
                    else -> {
                        TextButton(onClick = onResume) { Text("繼續", color = IosBlue) }
                        TextButton(onClick = onDelete) { Text("刪除", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
        task.error?.let { error ->
            Text(
                text = error,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        if (!task.isDone) {
            LinearProgressIndicator(
                progress = { task.progress },
                color = if (task.isFailed) MaterialTheme.colorScheme.error else IosBlue,
                trackColor = IosFillGray,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(4.dp)),
            )
        }
    }
}

private fun statusLabel(task: DownloadTask): String = when (task.status) {
    DownloadTask.STATUS_DONE -> "已完成"
    DownloadTask.STATUS_RUNNING -> "下載中"
    DownloadTask.STATUS_PAUSED -> "已暫停"
    DownloadTask.STATUS_FAILED -> "失敗"
    else -> "等待中"
}
