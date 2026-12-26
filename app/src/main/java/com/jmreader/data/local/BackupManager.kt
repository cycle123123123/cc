package com.jmreader.data.local

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
/**
 * 本機備份內容。
 *
 * 只包含「用戶自己產生、丟了會心疼」的數據：閱讀歷史、屏蔽規則、閱讀統計、
 * 搜索歷史、閱讀進度與書籤。
 *
 * **不含**帳號密碼、Cookie、JWT 等敏感憑據（`AuthStore` / `SecureStore` 一律不碰）。
 */
@Serializable
data class BackupData(
    val version: Int = 1,
    val exportedAt: Long = 0L,
    val history: List<LastRead> = emptyList(),
    val blocks: BlockRules = BlockRules(),
    val stats: ReadingStatsSnapshot = ReadingStatsSnapshot(),
    val searchHistory: List<String> = emptyList(),
    val progress: Map<String, Int> = emptyMap(),
    val bookmarks: Map<String, Int> = emptyMap(),
)

/**
 * 備份恢復結果：準確區分已在記憶體套用、背景寫入已排隊（不等於已確認落盤）與失敗。
 */
sealed interface BackupRestoreOutcome {
    data class Queued(
        val appliedCount: Int,
        val manualBlockRulesCount: Int,
    ) : BackupRestoreOutcome {
        fun message(): String =
            "已套用 $appliedCount 條記錄，背景寫入已排隊（尚未確認落盤）"
    }

    data class Applied(
        val appliedCount: Int,
        val manualBlockRulesCount: Int,
    ) : BackupRestoreOutcome {
        fun message(): String =
            "已套用 $appliedCount 條記錄"
    }

    data class Failed(
        val reason: String,
        val partiallyApplied: Boolean = false,
    ) : BackupRestoreOutcome {
        fun message(): String = if (partiallyApplied) {
            "恢復中斷：$reason（部分狀態可能已套用）"
        } else {
            "恢復失敗：$reason"
        }
    }
}

internal interface BackupRestoreTargets {
    fun restoreHistory(items: List<LastRead>)
    fun restoreBlocks(rules: BlockRules)
    fun restoreStats(snapshot: ReadingStatsSnapshot)
    fun restoreSearchHistory(items: List<String>)
    fun restoreProgress(progress: Map<String, Int>, bookmarks: Map<String, Int>)
}

/**
 * 備份/恢復的工具：純 JSON 讀寫與校驗，不碰文件系統（由 UI 層的 SAF 負責選路徑）。
 * 拆成靜態方法，方便 JVM 單測直接做序列化往返與邊界校驗。
 */
object BackupManager {

    const val MAX_BACKUP_BYTES: Int = 5 * 1024 * 1024
    private const val MAX_HISTORY_ITEMS = 10_000
    private const val MAX_BLOCK_ENTRIES = 10_000
    private const val MAX_STATS_DAYS = 10_000
    private const val MAX_STATS_ALBUMS = 100_000
    private const val MAX_SEARCH_ITEMS = 1_000
    private const val MAX_MAP_ENTRIES = 50_000
    private const val READ_BUFFER_BYTES = 8 * 1024

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    fun encode(data: BackupData): String = json.encodeToString(BackupData.serializer(), data)

    /**
     * 匯出前執行與恢復一致的欄位校驗、正規化與編碼後位元組上限檢查，避免寫出無法導入的備份。
     */
    fun encodeForExport(data: BackupData, maxBytes: Int = MAX_BACKUP_BYTES): ByteArray {
        require(maxBytes > 0) { "備份檔大小上限無效" }
        val normalized = validateAndNormalize(data)
        val encoded = encode(normalized)
        if (utf8ExceedsLimit(encoded, maxBytes)) {
            throw IllegalArgumentException("備份檔過大（超過 ${formatLimit(maxBytes)} 上限）")
        }
        val bytes = encoded.toByteArray(Charsets.UTF_8)
        if (bytes.size > maxBytes) {
            throw IllegalArgumentException("備份檔過大（超過 ${formatLimit(maxBytes)} 上限）")
        }
        return bytes
    }

    fun decode(text: String): BackupData = json.decodeFromString(BackupData.serializer(), text)

    /**
     * 按實際位元組數上限讀取輸入流；超過 [maxBytes] 立即中斷拋出 [IllegalArgumentException]，
     * 避免大檔或惡意串流造成 OOM。
     */
    fun readBoundedBytes(input: InputStream, maxBytes: Int = MAX_BACKUP_BYTES): ByteArray {
        require(maxBytes > 0) { "備份檔大小上限無效" }
        val buffer = ByteArray(READ_BUFFER_BYTES)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException("備份檔過大（超過 ${formatLimit(maxBytes)} 上限）")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    fun decodeForRestore(bytes: ByteArray, maxBytes: Int = MAX_BACKUP_BYTES): BackupData {
        if (bytes.size > maxBytes) {
            throw IllegalArgumentException("備份檔過大（超過 ${formatLimit(maxBytes)} 上限）")
        }
        val text = decodeUtf8Strict(bytes)
        return decodeForRestore(text, maxBytes)
    }

    fun decodeForRestore(text: String, maxBytes: Int = MAX_BACKUP_BYTES): BackupData {
        if (utf8ExceedsLimit(text, maxBytes)) {
            throw IllegalArgumentException("備份檔過大（超過 ${formatLimit(maxBytes)} 上限）")
        }
        val normalizedText = text.removePrefix("\uFEFF")
        val fields = json.parseToJsonElement(normalizedText) as? JsonObject
        require(fields != null && fields.keys.containsAll(v1RequiredFields)) { "備份檔缺少必要欄位" }
        validateTopLevelTypes(fields)
        val decoded = json.decodeFromJsonElement<BackupData>(fields)
        return validateAndNormalize(decoded)
    }

    /**
     * 完整校驗格式與欄位，並剝除任何帳號關聯的伺服器派生收藏快照（兼容舊版有效備份與手動屏蔽規則）。
     */
    fun validateAndNormalize(data: BackupData): BackupData {
        requireSupportedVersion(data.version)
        require(data.exportedAt >= 0L) { "備份時間無效" }
        require(data.history.size <= MAX_HISTORY_ITEMS) { "閱讀歷史條數超過上限" }
        data.history.forEach { item ->
            require(item.albumId > 0L && item.cid > 0L) { "閱讀歷史包含無效作品或章節 ID" }
            require(item.page >= 0) { "閱讀歷史包含負頁碼" }
            require(item.updatedAt >= 0L) { "閱讀歷史包含負時間戳" }
        }
        require(data.blocks.keywords.size <= MAX_BLOCK_ENTRIES) { "關鍵詞屏蔽規則超過上限" }
        require(data.blocks.authors.size <= MAX_BLOCK_ENTRIES) { "作者屏蔽規則超過上限" }
        require(data.blocks.albums.size <= MAX_BLOCK_ENTRIES) { "作品屏蔽規則超過上限" }

        require(data.stats.totalSeconds >= 0L) { "閱讀統計時長無效" }
        require(data.stats.totalPages >= 0) { "閱讀統計頁數無效" }
        require(data.stats.days.size <= MAX_STATS_DAYS) { "閱讀統計天數超過上限" }
        require(data.stats.albumIds.size <= MAX_STATS_ALBUMS) { "閱讀統計作品數超過上限" }
        data.stats.days.forEach { day ->
            require(day.seconds >= 0L && day.pages >= 0) { "閱讀統計每日數據無效" }
        }

        require(data.searchHistory.size <= MAX_SEARCH_ITEMS) { "搜尋記錄超過上限" }
        require(data.progress.size <= MAX_MAP_ENTRIES) { "閱讀進度條數超過上限" }
        data.progress.forEach { (cid, page) ->
            require(cid.toLongOrNull()?.let { it > 0L } == true) { "閱讀進度包含無效章節 ID" }
            require(page >= 0) { "閱讀進度包含負頁碼" }
        }
        require(data.bookmarks.size <= MAX_MAP_ENTRIES) { "書籤條數超過上限" }
        data.bookmarks.forEach { (cid, page) ->
            require(cid.toLongOrNull()?.let { it > 0L } == true) { "書籤包含無效章節 ID" }
            require(page >= 0) { "書籤包含負頁碼" }
        }

        // 兼容舊版備份但絕不導入帳號關聯的收藏快照
        return data.copy(
            blocks = data.blocks.copy(
                favoritedAlbums = emptyList(),
                favoritedAuthors = emptyList(),
                syncedAt = 0L,
            ),
        )
    }

    // v1 exports include every top-level field, even records with no local data.
    private val v1RequiredFields = setOf(
        "version", "exportedAt", "history", "blocks", "stats", "searchHistory", "progress", "bookmarks",
    )

    private fun validateTopLevelTypes(fields: JsonObject) {
        val versionEl = fields["version"] as? JsonPrimitive
        require(versionEl != null && !versionEl.isString && versionEl.intOrNull != null) { "備份版本格式無效" }
        val exportedEl = fields["exportedAt"] as? JsonPrimitive
        require(exportedEl != null && !exportedEl.isString && exportedEl.longOrNull != null) { "備份時間格式無效" }
        require(fields["history"] is JsonArray) { "閱讀歷史格式無效" }
        val blocksObj = fields["blocks"] as? JsonObject
        require(blocksObj != null) { "屏蔽規則格式無效" }
        validateOptionalBoolean(blocksObj, "hideFavoritedAlbums", "屏蔽開關格式無效")
        validateOptionalBoolean(blocksObj, "hideFavoritedAuthors", "屏蔽開關格式無效")
        require(fields["stats"] is JsonObject) { "閱讀統計格式無效" }
        require(fields["searchHistory"] is JsonArray) { "搜尋記錄格式無效" }
        val progressObj = fields["progress"] as? JsonObject
        require(progressObj != null) { "閱讀進度格式無效" }
        validateIntMap(progressObj, "閱讀進度數值格式無效")
        val bookmarksObj = fields["bookmarks"] as? JsonObject
        require(bookmarksObj != null) { "書籤格式無效" }
        validateIntMap(bookmarksObj, "書籤數值格式無效")
    }

    private fun validateOptionalBoolean(obj: JsonObject, key: String, message: String) {
        val value = obj[key] ?: return
        val prim = value as? JsonPrimitive
        require(prim != null && !prim.isString && prim.booleanOrNull != null) { message }
    }

    private fun validateIntMap(obj: JsonObject, message: String) {
        obj.values.forEach { value ->
            val prim = value as? JsonPrimitive
            require(prim != null && !prim.isString && prim.intOrNull != null) { message }
        }
    }

    private fun requireSupportedVersion(version: Int) {
        require(version == 1) { "不支援備份版本 v$version" }
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String {
        val hasBom = bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        val offset = if (hasBom) 3 else 0
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("備份檔編碼無效（需為 UTF-8）")
        }
    }

    private fun utf8ExceedsLimit(text: String, maxBytes: Int): Boolean {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            bytes += when {
                ch.code <= 0x7F -> 1
                ch.code <= 0x7FF -> 2
                Character.isHighSurrogate(ch) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> {
                    i++
                    4
                }
                else -> 3
            }
            if (bytes > maxBytes) return true
            i++
        }
        return false
    }

    private fun formatLimit(maxBytes: Int): String =
        if (maxBytes >= 1024 * 1024 && maxBytes % (1024 * 1024) == 0) {
            "${maxBytes / (1024 * 1024)} MB"
        } else {
            "$maxBytes bytes"
        }

    /** 收集當前狀態（UI 層負責把 container 裡的 store 傳進來）。 */
    fun collect(
        history: ReadingHistory,
        filter: ContentFilter,
        stats: ReadingStats,
        search: SearchHistory,
        reader: ReaderPrefs,
    ): BackupData = BackupData(
        exportedAt = System.currentTimeMillis(),
        history = history.snapshot(),
        blocks = filter.manualRules(),
        stats = stats.state.value,
        searchHistory = search.keywords.value,
        progress = reader.exportProgress(),
        bookmarks = reader.exportBookmarks(),
    )

    /**
     * 先完整校驗格式與欄位，再把備份套用到各個 store。
     * 校驗失敗時保證不改動任何狀態；套用完成後以 [BackupRestoreOutcome.Queued] 標明磁碟寫入僅已非同步排隊。
     */
    fun applyWithStatus(
        data: BackupData,
        history: ReadingHistory,
        filter: ContentFilter,
        stats: ReadingStats,
        search: SearchHistory,
        reader: ReaderPrefs,
    ): BackupRestoreOutcome = applyWithStatus(
        data = data,
        targets = object : BackupRestoreTargets {
            override fun restoreHistory(items: List<LastRead>) = history.restore(items)
            override fun restoreBlocks(rules: BlockRules) = filter.restore(rules)
            override fun restoreStats(snapshot: ReadingStatsSnapshot) = stats.restore(snapshot)
            override fun restoreSearchHistory(items: List<String>) = search.restore(items)
            override fun restoreProgress(progress: Map<String, Int>, bookmarks: Map<String, Int>) =
                reader.restoreProgress(progress, bookmarks)
        },
        queuedDiskWrite = true,
    )

    internal fun applyWithStatus(
        data: BackupData,
        targets: BackupRestoreTargets,
        queuedDiskWrite: Boolean = true,
    ): BackupRestoreOutcome {
        val normalized = try {
            validateAndNormalize(data)
        } catch (t: Throwable) {
            return BackupRestoreOutcome.Failed(
                reason = t.message ?: "備份格式無效",
                partiallyApplied = false,
            )
        }

        var mutatedAny = false
        return try {
            targets.restoreHistory(normalized.history)
            mutatedAny = true
            targets.restoreBlocks(normalized.blocks)
            targets.restoreStats(normalized.stats)
            targets.restoreSearchHistory(normalized.searchHistory)
            targets.restoreProgress(normalized.progress, normalized.bookmarks)

            val appliedCount = normalized.history.size + normalized.progress.size + normalized.bookmarks.size
            val manualBlockCount = normalized.blocks.keywords.size +
                normalized.blocks.authors.size +
                normalized.blocks.albums.size
            if (queuedDiskWrite) {
                BackupRestoreOutcome.Queued(appliedCount, manualBlockCount)
            } else {
                BackupRestoreOutcome.Applied(appliedCount, manualBlockCount)
            }
        } catch (t: Throwable) {
            BackupRestoreOutcome.Failed(
                reason = t.message ?: "未知錯誤",
                partiallyApplied = mutatedAny,
            )
        }
    }

    /**
     * 把備份寫回各個 store，並同步它們的 StateFlow。
     * 返回成功套用的條目數（歷史 + 進度 + 書籤），僅用於提示。
     */
    fun apply(
        data: BackupData,
        history: ReadingHistory,
        filter: ContentFilter,
        stats: ReadingStats,
        search: SearchHistory,
        reader: ReaderPrefs,
    ): Int {
        val normalized = validateAndNormalize(data)
        history.restore(normalized.history)
        filter.restore(normalized.blocks)
        stats.restore(normalized.stats)
        search.restore(normalized.searchHistory)
        reader.restoreProgress(normalized.progress, normalized.bookmarks)
        return normalized.history.size + normalized.progress.size + normalized.bookmarks.size
    }
}
