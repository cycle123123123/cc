package com.jmreader.ui.library

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.local.BackupData
import com.jmreader.data.local.BackupManager
import com.jmreader.data.local.BackupRestoreOutcome
import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.common.rememberToaster
import com.jmreader.ui.theme.IosBlue
import com.jmreader.ui.theme.IosCardWhite
import com.jmreader.ui.theme.IosHairline
import com.jmreader.ui.theme.IosLabelPrimary
import com.jmreader.ui.theme.IosLabelSecondary
import com.jmreader.ui.theme.IosPink
import com.jmreader.ui.theme.IosSeparator
import com.jmreader.ui.theme.ThemeMode

import java.io.OutputStream

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 可測試的備份匯出入口：在後台執行與導入一致的欄位約束與 5 MiB 編碼後位元組上限檢查，
 * 僅在校驗與編碼皆通過後才開啟輸出流寫入，避免寫出無法導入的備份檔。
 */
internal suspend fun exportBackup(
    collect: () -> BackupData,
    openOutputStream: () -> OutputStream?,
    maxBytes: Int = BackupManager.MAX_BACKUP_BYTES,
    computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): Result<Unit> = runCatchingCancellable {
    val snapshot = collect()
    val bytes = withContext(computeDispatcher) {
        BackupManager.encodeForExport(snapshot, maxBytes = maxBytes)
    }
    withContext(ioDispatcher) {
        openOutputStream()?.use { out ->
            out.write(bytes)
            out.flush()
        } ?: error("無法寫入備份檔")
    }
}
/**
 * 「工具與設定」分組：未登入 / 已登入共用，四項入口保持一致。
 * [versionName] 只作為「檢查更新」行的右側附註，不影響點擊行為。
 */
@Composable
internal fun SettingsGroup(
    onDownloads: () -> Unit,
    onBlocks: () -> Unit,
    onStats: () -> Unit,
    onDiagnostics: () -> Unit,
    onClearCache: () -> Unit,
    onCheckUpdate: () -> Unit,
    versionName: String? = null,
) {
    val context = LocalContext.current
    val container = LocalAppContainer.current
    val prefs = container.appPrefs
    val toast = rememberToaster()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var showThemeDialog by remember { mutableStateOf(false) }
    var showBackupDialog by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<BackupData?>(null) }

    // 备份额外状态：SAF 选择路径后后台按字节限量读取与编解码，避免阻塞主线程或 OOM
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = exportBackup(
                collect = { container.collectBackupData() },
                openOutputStream = { context.contentResolver.openOutputStream(uri) },
            )
            toast(result.fold({ "已匯出備份" }, { "匯出失敗：${it.message ?: "未知錯誤"}" }))
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatchingCancellable {
                val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        BackupManager.readBoundedBytes(input)
                    } ?: error("無法讀取備份檔")
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    BackupManager.decodeForRestore(bytes)
                }
            }.onSuccess { pendingRestore = it }
                .onFailure { toast("恢復失敗：${it.message ?: "格式不正確"}") }
        }
    }
    Column {
        Text(
            text = "工具與設定",
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = IosLabelSecondary,
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
        )
        val shape = RoundedCornerShape(12.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(IosCardWhite)
                .border(0.5.dp, IosHairline, shape),
        ) {
            SettingRow(Icons.Filled.Download, "下載管理", IosBlue, onDownloads)
            SettingsDivider()
            SettingRow(Icons.Filled.Block, "屏蔽管理", IosBlue, onBlocks)
            SettingsDivider()
            SettingRow(Icons.Filled.Insights, "閱讀統計", IosBlue, onStats)
            SettingsDivider()
            SettingRow(Icons.Filled.BugReport, "診斷日誌", IosLabelSecondary, onDiagnostics)
            SettingsDivider()
            SettingRow(
                icon = Icons.Filled.DarkMode,
                label = "深色模式",
                tint = IosBlue,
                onClick = { showThemeDialog = true },
                trailing = themeModeLabel(prefs.themeMode),
            )
            SettingsDivider()
            SettingRow(
                icon = Icons.Filled.Lock,
                label = "隱私防窺",
                tint = IosBlue,
                onClick = {
                    val next = !prefs.privacySecure
                    prefs.privacySecure = next
                    toast(if (next) "已開啟：後台縮略圖與截屏將被隱藏" else "已關閉隱私防窺")
                },
                trailing = if (prefs.privacySecure) "開啟" else "關閉",
            )
            SettingsDivider()
            SettingRow(
                icon = Icons.Filled.Backup,
                label = "備份與恢復",
                tint = IosBlue,
                onClick = { showBackupDialog = true },
            )
            SettingsDivider()
            SettingRow(Icons.Filled.DeleteSweep, "清除快取", IosPink, onClearCache)
            SettingsDivider()
            SettingRow(
                icon = Icons.Filled.Refresh,
                label = "檢查更新",
                tint = IosBlue,
                onClick = onCheckUpdate,
                trailing = versionName?.let { "v$it" },
            )
        }

        if (showThemeDialog) {
            ThemeModeSheet(
                current = prefs.themeMode,
                onSelect = { mode ->
                    prefs.themeMode = mode
                    showThemeDialog = false
                },
                onDismiss = { showThemeDialog = false },
            )
        }

        if (showBackupDialog) {
            BackupActionSheet(
                onExport = {
                    showBackupDialog = false
                    exportLauncher.launch(backupFileName())
                },
                onImport = {
                    showBackupDialog = false
                    importLauncher.launch(arrayOf("application/json"))
                },
                onDismiss = { showBackupDialog = false },
            )
        }
        pendingRestore?.let { backup ->
            AlertDialog(
                onDismissRequest = { pendingRestore = null },
                title = { Text("恢復備份？") },
                text = { Text("這份備份會覆蓋目前的閱讀歷史、屏蔽規則、閱讀統計、搜尋記錄、閱讀進度與書籤。") },
                confirmButton = {
                    TextButton(onClick = {
                        pendingRestore = null
                        val message = when (val outcome = container.restoreBackup(backup)) {
                            is BackupRestoreOutcome.Queued -> outcome.message()
                            is BackupRestoreOutcome.Applied -> outcome.message()
                            is BackupRestoreOutcome.Failed -> outcome.message()
                        }
                        toast(message)
                    }) { Text("覆蓋並恢復") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingRestore = null }) { Text("取消") }
                },
            )
        }
    }
}

private fun themeModeLabel(mode: Int): String = when (mode) {
    ThemeMode.LIGHT -> "淺色"
    ThemeMode.DARK -> "深色"
    else -> "跟隨系統"
}

/** 備份檔默認名：jmreader_backup_yyyyMMdd.json */
private fun backupFileName(): String {
    val stamp = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
        .format(java.util.Date())
    return "jmreader_backup_$stamp.json"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemeModeSheet(
    current: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetShape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = IosCardWhite,
        shape = sheetShape,
        dragHandle = { BottomSheetDefaults.DragHandle(color = IosSeparator) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
        ) {
            Text(
                text = "深色模式",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = IosLabelPrimary,
                modifier = Modifier.padding(start = 4.dp, bottom = 12.dp),
            )
            val cardShape = RoundedCornerShape(14.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(IosCardWhite)
                    .border(0.5.dp, IosHairline, cardShape),
            ) {
                ThemeModeOption("跟隨系統", ThemeMode.SYSTEM, current, onSelect)
                HorizontalDivider(thickness = 0.5.dp, color = IosSeparator, modifier = Modifier.padding(start = 14.dp))
                ThemeModeOption("淺色", ThemeMode.LIGHT, current, onSelect)
                HorizontalDivider(thickness = 0.5.dp, color = IosSeparator, modifier = Modifier.padding(start = 14.dp))
                ThemeModeOption("深色", ThemeMode.DARK, current, onSelect)
            }
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.End).padding(top = 8.dp),
            ) {
                Text("取消", color = IosBlue, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackupActionSheet(
    onExport: () -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetShape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = IosCardWhite,
        shape = sheetShape,
        dragHandle = { BottomSheetDefaults.DragHandle(color = IosSeparator) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
        ) {
            Text(
                text = "備份與恢復",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = IosLabelPrimary,
                modifier = Modifier.padding(start = 4.dp),
            )
            Text(
                text = "僅包含本機閱讀歷史、屏蔽規則、閱讀統計、搜索歷史、閱讀進度與書籤；不含帳號或 Cookie。",
                fontSize = 12.sp,
                color = IosLabelSecondary,
                lineHeight = 17.sp,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 12.dp),
            )
            val cardShape = RoundedCornerShape(14.dp)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(IosCardWhite)
                    .border(0.5.dp, IosHairline, cardShape),
            ) {
                SettingRow(Icons.Filled.Backup, "匯出本機備份", IosBlue, onExport)
                HorizontalDivider(thickness = 0.5.dp, color = IosSeparator, modifier = Modifier.padding(start = 46.dp))
                SettingRow(Icons.Filled.Refresh, "從備份檔恢復", IosBlue, onImport)
            }
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.align(Alignment.End).padding(top = 8.dp),
            ) {
                Text("取消", color = IosBlue, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun ThemeModeOption(label: String, mode: Int, current: Int, onSelect: (Int) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect(mode) }
            .padding(vertical = 13.dp, horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 15.sp,
            color = IosLabelPrimary,
            modifier = Modifier.weight(1f),
        )
        if (current == mode) {
            Text("✓", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = IosBlue)
        }
    }
}

@Composable
private fun SettingRow(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    trailing: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Text(
            text = label,
            fontSize = 15.sp,
            color = IosLabelPrimary,
            modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
        if (trailing != null) {
            Text(
                text = trailing,
                fontSize = 13.sp,
                color = IosLabelSecondary,
                modifier = Modifier.padding(end = 6.dp),
            )
        }
        Text("›", fontSize = 18.sp, color = IosLabelSecondary)
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        thickness = 0.5.dp,
        color = IosSeparator,
        modifier = Modifier.padding(start = 46.dp),
    )
}
