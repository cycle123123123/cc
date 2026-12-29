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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.data.JmRepository
import com.jmreader.data.model.userMessage
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.components.IosNavigationBar
import com.jmreader.ui.components.IosSwitch
import com.jmreader.ui.components.IosTextField
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosGroupedBg
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.IosLabelSecondary
import com.jmreader.ui.theme.IosSeparator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
@Composable
fun BlocksScreen(repo: JmRepository, onBack: () -> Unit) {
    val container = LocalAppContainer.current
    val filter = container.contentFilter
    val rules by filter.rules.collectAsState()
    val coverIndex by container.favoriteCovers.index.collectAsState()
    val member by repo.auth.member.collectAsState()
    val accountSession = repo.auth.accountSession
    val toast = rememberToaster()
    var input by remember { mutableStateOf("") }
    var syncing by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0 to 0) }
    var syncError by remember { mutableStateOf<String?>(null) }
    var syncNotice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(member?.uid, accountSession) {
        syncing = false
        progress = 0 to 0
        syncError = null
        syncNotice = null
    }

    Scaffold(
        containerColor = IosGroupedBg,
        topBar = { IosNavigationBar(title = "屏蔽管理", onBack = onBack) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = "對首頁、搜尋、發現皆生效，收藏列表本身不過濾。關鍵字比對標題、作者、分類和列表提供的標籤。僅在詳情頁出現的標籤無法比對。",
                    fontSize = 12.sp,
                    color = IosLabelSecondary,
                )
            }

            item {
                val shape = RoundedCornerShape(14.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(IosCardWhite)
                        .border(0.5.dp, IosHairline, shape)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("隱藏已收藏的作品", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text(
                                text = "已收錄 ${rules.favoritedAlbums.size} 部",
                                fontSize = 11.sp,
                                color = IosLabelSecondary,
                            )
                        }
                        IosSwitch(
                            checked = rules.hideFavoritedAlbums,
                            onCheckedChange = filter::setHideFavoritedAlbums,
                        )
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = IosSeparator)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("隱藏已收藏的作者", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text(
                                text = "已收錄 ${rules.favoritedAuthors.size} 位（可能過寬，默認關閉）",
                                fontSize = 11.sp,
                                color = IosLabelSecondary,
                            )
                        }
                        IosSwitch(
                            checked = rules.hideFavoritedAuthors,
                            onCheckedChange = filter::setHideFavoritedAuthors,
                        )
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = IosSeparator)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            enabled = !syncing,
                            shape = CircleShape,
                            onClick = {
                                val sessionAtStart = accountSession
                                if (sessionAtStart == null) {
                                    val msg = "請先登入後再同步收藏"
                                    syncError = msg
                                    syncNotice = null
                                    toast(msg)
                                    return@Button
                                }
                                syncing = true
                                syncError = null
                                syncNotice = null
                                progress = 0 to 0
                                scope.launch {
                                    try {
                                        val result = filter.syncFromFavorites(repo) { loaded, total ->
                                            if (repo.auth.accountSession === sessionAtStart) {
                                                progress = loaded to total
                                            }
                                        }
                                        if (repo.auth.accountSession === sessionAtStart) {
                                            if (result.truncated) {
                                                val msg = "已同步前 ${result.maxPages} 頁（${result.count}/${result.total} 部），超出上限部分未收錄"
                                                syncNotice = msg
                                                toast(msg, long = true)
                                            } else {
                                                toast("已同步 ${result.count} 部收藏")
                                            }
                                        }
                                    } catch (_: CancellationException) {
                                        // 账号切换或页面退出导致的取消，不提示错误
                                    } catch (t: Throwable) {
                                        if (repo.auth.accountSession === sessionAtStart) {
                                            val msg = "同步收藏失敗：${t.userMessage()}"
                                            syncError = msg
                                            toast(msg, long = true)
                                        }
                                    } finally {
                                        if (repo.auth.accountSession === sessionAtStart) {
                                            syncing = false
                                        }
                                    }
                                }
                            },
                        ) {
                            Text(if (syncing) "同步中…" else "同步收藏")
                        }
                        if (syncing) {
                            CircularProgressIndicator(
                                color = IosBlue,
                                strokeWidth = 2.dp,
                                modifier = Modifier.padding(start = 12.dp).size(20.dp),
                            )
                            Text(
                                text = " ${progress.first}/${progress.second}",
                                fontSize = 12.sp,
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        } else if (rules.syncedAt > 0) {
                            Text(
                                text = "上次同步：" + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                                    .format(java.util.Date(rules.syncedAt)),
                                fontSize = 11.sp,
                                color = IosLabelSecondary,
                                modifier = Modifier.padding(start = 12.dp),
                            )
                        }
                    }
                    if (member != null && member?.uid == coverIndex.uid) {
                        val status = if (coverIndex.syncing) " · 更新中" else ""
                        Text(
                            "封面索引 ${coverIndex.signatures.size} / ${coverIndex.entries.size}$status",
                            fontSize = 12.sp,
                            color = IosLabelSecondary,
                        )
                    }
                    syncError?.let { msg ->
                        Text(
                            text = msg,
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 12.sp,
                        )
                    }
                    syncNotice?.let { msg ->
                        Text(
                            text = msg,
                            color = IosLabelSecondary,
                            fontSize = 12.sp,
                        )
                    }
                }
            }

            item {
                val shape = RoundedCornerShape(14.dp)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(IosCardWhite)
                        .border(0.5.dp, IosHairline, shape)
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IosTextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = "新增關鍵字或作者名",
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (input.isNotBlank()) {
                                    filter.addKeyword(input)
                                    input = ""
                                }
                            },
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        enabled = input.isNotBlank(),
                        shape = CircleShape,
                        onClick = {
                            filter.addKeyword(input)
                            input = ""
                        },
                        modifier = Modifier.padding(start = 8.dp),
                    ) {
                        Text("添加")
                    }
                }
            }

            if (rules.keywords.isNotEmpty()) {
                item { SectionTitle("關鍵字（${rules.keywords.size}）") }
                items(items = rules.keywords, key = { "k_$it" }) { keyword ->
                    RuleRow(text = keyword) { filter.removeKeyword(keyword) }
                }
            }

            if (rules.authors.isNotEmpty()) {
                item { SectionTitle("作者（${rules.authors.size}）") }
                items(items = rules.authors, key = { "a_$it" }) { author ->
                    RuleRow(text = author) { filter.removeAuthor(author) }
                }
            }

            if (rules.albums.isNotEmpty()) {
                item { SectionTitle("作品（${rules.albums.size}）") }
                items(items = rules.albums, key = { "b_$it" }) { id ->
                    RuleRow(text = "作品 $id") { filter.removeAlbum(id) }
                }
            }

            if (rules.isEmpty) {
                item {
                    Text(
                        text = "目前還沒有屏蔽規則",
                        color = IosLabelSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        color = IosLabelSecondary,
        modifier = Modifier.padding(top = 4.dp, start = 4.dp),
    )
}

@Composable
private fun RuleRow(text: String, onDelete: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(IosCardWhite)
            .border(0.5.dp, IosHairline, shape)
            .padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, fontSize = 14.sp, color = IosLabelPrimary, modifier = Modifier.weight(1f))
        TextButton(onClick = onDelete) {
            Text("刪除", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
        }
    }
}
