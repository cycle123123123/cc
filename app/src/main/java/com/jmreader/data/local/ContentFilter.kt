package com.jmreader.data.local

import android.content.Context
import com.jmreader.core.splitFavoriteAuthors
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import com.jmreader.data.JmRepository
import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.FavoritePage
import com.jmreader.data.model.JmException
import com.jmreader.data.model.Member

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
@Serializable
data class BlockRules(
    val keywords: List<String> = emptyList(),
    val authors: List<String> = emptyList(),
    val albums: List<String> = emptyList(),
    val hideFavoritedAlbums: Boolean = true,
    val hideFavoritedAuthors: Boolean = false,
    val favoritedAlbums: List<String> = emptyList(),
    val favoritedAuthors: List<String> = emptyList(),
    val syncedAt: Long = 0L,
) {
    val isEmpty: Boolean get() = keywords.isEmpty() && authors.isEmpty() && albums.isEmpty()

    /** 预编译匹配器：避免每个列表项都线性扫 1000+ 条收藏 id / 作者。 */
    val matcher: Matcher by lazy(LazyThreadSafetyMode.PUBLICATION) { Matcher(this) }
}

/**
 * [BlockRules] 的匹配加速版本：
 * - 作品 id 走 HashSet，O(1)；
 * - 标题/作者/分类/标签只在有关键词时才拼一次小写串；
 * - 作者规则和收藏作者仍是子串匹配，但提前小写化、去空。
 */
class Matcher(rules: BlockRules) {

    private val albums: Set<String> = rules.albums.toHashSet()

    private val keywords: List<String> = rules.keywords
        .mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }

    private val authors: List<String> = rules.authors
        .mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }

    private val favoriteAlbums: Set<String> =
        if (rules.hideFavoritedAlbums) rules.favoritedAlbums.toHashSet() else emptySet()

    private val favoriteAuthors: Set<String> = if (rules.hideFavoritedAuthors) {
        rules.favoritedAuthors.mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }.toSet()
    } else {
        emptySet()
    }

    fun matches(
        id: String?,
        name: String,
        author: String,
        category: String?,
        tags: List<String>,
    ): Boolean {
        if (!id.isNullOrBlank()) {
            if (albums.contains(id)) return true
            if (favoriteAlbums.contains(id)) return true
        }

        val lowerAuthor = author.lowercase()
        if (favoriteAuthors.isNotEmpty() && lowerAuthor.isNotEmpty()) {
            if (splitFavoriteAuthors(lowerAuthor).any { it in favoriteAuthors }) return true
        }
        if (authors.isNotEmpty()) {
            for (blocked in authors) {
                if (lowerAuthor.contains(blocked)) return true
            }
        }
        if (keywords.isNotEmpty()) {
            val haystack = buildString {
                append(name.lowercase())
                append('\n')
                append(lowerAuthor)
                append('\n')
                if (!category.isNullOrBlank()) {
                    append(category.lowercase())
                    append('\n')
                }
                for (tag in tags) {
                    append(tag.lowercase())
                    append('\n')
                }
            }
            for (keyword in keywords) {
                if (haystack.contains(keyword)) return true
            }
        }
        return false
    }
}

/** 一次收藏同步的结果摘要；`truncated = true` 表示已达 60 页上限，未拉完服务端全部收藏。 */
data class FavoriteSyncResult(
    val count: Int,
    val total: Int,
    val truncated: Boolean,
    val pagesLoaded: Int,
    val maxPages: Int,
)

@Serializable
private data class FavoriteSnapshot(
    val favoritedAlbums: List<String> = emptyList(),
    val favoritedAuthors: List<String> = emptyList(),
    val syncedAt: Long = 0L,
    val authorsByAlbum: Map<String, List<String>> = emptyMap(),
)

private fun BlockRules.stripDerived(): BlockRules = copy(
    keywords = keywords.distinct(),
    authors = authors.distinct(),
    albums = albums.distinct(),
    favoritedAlbums = emptyList(),
    favoritedAuthors = emptyList(),
    syncedAt = 0L,
)

private fun BlockRules.withSnapshot(snapshot: FavoriteSnapshot): BlockRules = copy(
    favoritedAlbums = snapshot.favoritedAlbums,
    favoritedAuthors = snapshot.favoritedAuthors,
    syncedAt = snapshot.syncedAt,
)

/**
 * 本地内容屏蔽：关键词（标题/作者/分类/标签）、作者、作品 id。
 * 仅作用于启用过滤的列表。云收藏不应用屏蔽规则，只匹配列表实际携带的字段。
 *
 * 本地手动规则与服务器派生收藏集合分离持久化：
 * - 手动规则及开关存储在 `rules`（跨账号共享、参与备份）；
 * - 服务器派生收藏快照按 UID 独立存储在 `fav_snapshot_v2:<uid>`，避免旧账号派生集合影响新账号或游客。
 */
class ContentFilter internal constructor(
    private val readRules: () -> String?,
    private val writeRules: (String) -> Unit,
    private val readFavoriteSnapshot: (uid: String) -> String?,
    private val writeFavoriteSnapshot: (uid: String, value: String) -> Unit,
) {

    private val json = Json { ignoreUnknownKeys = true }
    private val stateLock = Any()
    private val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var bindJob: Job? = null

    private var manualState: BlockRules = loadManual()
    private var activeUid: String = ""
    private val syncMutex = Mutex()
    private var syncingUid: String? = null
    private val syncEdits = mutableMapOf<String, List<String>?>()
    private var activeSnapshot: FavoriteSnapshot = FavoriteSnapshot()

    private val _rules = MutableStateFlow(manualState.withSnapshot(activeSnapshot))
    val rules: StateFlow<BlockRules> = _rules.asStateFlow()

    private fun loadManual(): BlockRules =
        readRules()
            ?.let { runCatching { json.decodeFromString(BlockRules.serializer(), it) }.getOrNull() }
            // 旧版单槽位里未标记归属的派生收藏不能安全归属给任何账号
            ?.stripDerived()
            ?: BlockRules()

    private fun loadSnapshot(uid: String): FavoriteSnapshot =
        readFavoriteSnapshot(uid)
            ?.let { runCatching { json.decodeFromString(FavoriteSnapshot.serializer(), it) }.getOrNull() }
            ?: FavoriteSnapshot()

    private fun saveManual(rules: BlockRules) {
        val clean = rules.stripDerived()
        synchronized(stateLock) {
            manualState = clean
            publishLocked()
        }
        writeRules(json.encodeToString(BlockRules.serializer(), clean))
    }

    private fun saveSnapshot(uid: String, snapshot: FavoriteSnapshot) {
        writeFavoriteSnapshot(uid, json.encodeToString(FavoriteSnapshot.serializer(), snapshot))
    }

    private fun publishLocked() {
        _rules.value = manualState.withSnapshot(activeSnapshot)
    }

    /** 仅返回本地手动屏蔽规则与开关（不含任何账号的服务器派生收藏）。 */
    fun manualRules(): BlockRules = synchronized(stateLock) { manualState }

    /** 切换当前活跃账号 UID；派生收藏集合随之切换，本地手动规则保持不变。 */
    internal fun setActiveUid(uid: String?) {
        val normalized = uid.orEmpty()
        synchronized(stateLock) {
            if (activeUid == normalized) return
            activeUid = normalized
            activeSnapshot = if (normalized.isNotEmpty()) loadSnapshot(normalized) else FavoriteSnapshot()
            publishLocked()
        }
    }

    /** 绑定登录态流：立即同步当前 UID，并在后续登录/登出/切换账号时自动切换派生集合。 */
    internal fun bindAccount(memberFlow: StateFlow<Member?>) {
        setActiveUid(memberFlow.value?.uid)
        val previous = synchronized(stateLock) { bindJob }
        previous?.cancel()
        val job = bindScope.launch {
            memberFlow.collect { member ->
                setActiveUid(member?.uid)
            }
        }
        synchronized(stateLock) { bindJob = job }
    }

    fun addKeyword(value: String) {
        val v = value.trim()
        if (v.isEmpty()) return
        synchronized(stateLock) {
            saveManualLocked(manualState.copy(keywords = (manualState.keywords + v).distinct()))
        }
    }

    fun removeKeyword(value: String) = synchronized(stateLock) {
        saveManualLocked(manualState.copy(keywords = manualState.keywords - value))
    }

    fun addAuthor(value: String) {
        val v = value.trim()
        if (v.isEmpty()) return
        synchronized(stateLock) {
            saveManualLocked(manualState.copy(authors = (manualState.authors + v).distinct()))
        }
    }

    fun removeAuthor(value: String) = synchronized(stateLock) {
        saveManualLocked(manualState.copy(authors = manualState.authors - value))
    }

    fun addAlbum(value: String) = synchronized(stateLock) {
        if (value.toLongOrNull()?.let { it > 0 } == true && value !in manualState.albums) {
            saveManualLocked(manualState.copy(albums = manualState.albums + value))
        }
    }

    fun removeAlbum(value: String) = synchronized(stateLock) {
        saveManualLocked(manualState.copy(albums = manualState.albums - value))
    }

    fun setHideFavoritedAlbums(value: Boolean) = synchronized(stateLock) {
        saveManualLocked(manualState.copy(hideFavoritedAlbums = value))
    }

    fun setHideFavoritedAuthors(value: Boolean) = synchronized(stateLock) {
        saveManualLocked(manualState.copy(hideFavoritedAuthors = value))
    }

    private fun saveManualLocked(rules: BlockRules) {
        val clean = rules.stripDerived()
        manualState = clean
        publishLocked()
        writeRules(json.encodeToString(BlockRules.serializer(), clean))
    }

    /**
     * 更新当前账号的服务器派生收藏集合（详情页收藏/取消收藏后增量更新）。
     * 未登录或传入的 [expectedUid] 与当前活跃 UID 不一致时直接忽略，避免跨账号污染。
     */
    fun recordFavorite(id: String, author: String, add: Boolean, expectedUid: String? = null) =
        recordFavorite(id, splitFavoriteAuthors(author), add, expectedUid)

    fun recordFavorite(id: String, authors: List<String>, add: Boolean, expectedUid: String? = null) {
        synchronized(stateLock) {
            val uid = expectedUid ?: activeUid
            if (uid.isBlank() || uid != activeUid) return
            val edit = authors.map(String::trim).filter(String::isNotEmpty).takeIf { add }
            val next = activeSnapshot.withEdits(mapOf(id to edit))
            saveSnapshot(uid, next)
            if (syncingUid == uid) syncEdits[id] = edit
            activeSnapshot = next
            publishLocked()
        }
    }

    private fun FavoriteSnapshot.withEdits(edits: Map<String, List<String>?>): FavoriteSnapshot {
        val rows = authorsByAlbum.toMutableMap()
        val ids = favoritedAlbums.toMutableSet()
        val legacyAuthors = if (ids.any { it !in rows }) {
            favoritedAuthors.toSet() - rows.values.flatten().toSet()
        } else emptySet()
        for ((id, authors) in edits) {
            if (authors == null) {
                ids.remove(id)
                rows.remove(id)
            } else {
                ids.add(id)
                rows[id] = authors
            }
        }
        val unmappedAuthors = legacyAuthors.takeIf { ids.any { it !in rows } }.orEmpty()
        return copy(
            favoritedAlbums = ids.toList(),
            favoritedAuthors = (unmappedAuthors + rows.values.flatten()).toList(),
            authorsByAlbum = rows,
        )
    }

    /**
     * 从备份恢复本地手动屏蔽规则与开关。
     * 为避免旧版无归属快照污染新账号，忽略备份里的服务器派生收藏集合，且不清空当前账号已同步的快照。
     */
    fun restore(rules: BlockRules) = saveManual(rules)

    /**
     * 翻页拉取收藏，生成「已收藏作品 / 作者」去重集合。
     * 最多 60 页（约 1200 部）；每批并发 4 页，避免串行几十次请求耗上一分钟。
     * 任意分页失败/超时都会直接抛出异常，不覆盖上一次完整快照也不更新 `syncedAt`。
     */
    suspend fun syncFromFavorites(
        repo: JmRepository,
        onProgress: (loaded: Int, total: Int) -> Unit = { _, _ -> },
    ): FavoriteSyncResult {
        val session = repo.auth.accountSession
            ?: throw JmException.Auth("請先登入")
        if (session.uid.isBlank()) throw JmException.Auth("請先登入")
        setActiveUid(session.uid)
        return syncFromFavorites(
            uid = session.uid,
            session = session,
            currentAccount = { repo.auth.accountSession },
            fetchPage = { page -> repo.favorites(page, "") },
            now = System::currentTimeMillis,
            onProgress = onProgress,
        )
    }

    internal suspend fun syncFromFavorites(
        uid: String,
        session: Any,
        currentAccount: () -> Any?,
        fetchPage: suspend (page: Int) -> FavoritePage,
        now: () -> Long = System::currentTimeMillis,
        onProgress: (loaded: Int, total: Int) -> Unit = { _, _ -> },
    ): FavoriteSyncResult = syncMutex.withLock {
        coroutineScope {
            val jobContext = currentCoroutineContext()
            val verifyAccount = {
                jobContext.ensureActive()
                if (uid.isBlank() || currentAccount() !== session) {
                    throw CancellationException("帳號已切換")
                }
            }

            val albums = linkedMapOf<String, List<String>>()
            fun collect(list: List<AlbumBrief>) {
                list.forEach { album ->
                    albums[album.id] = album.localAuthors.ifEmpty { splitFavoriteAuthors(album.author) }
                }
            }

            synchronized(stateLock) {
                verifyAccount()
                syncingUid = uid
            }
            try {
                verifyAccount()
                val first = fetchPage(1)
                verifyAccount()

                val total = first.total.toIntOrNull()?.takeIf { it >= 0 } ?: throw JmException.Parse()
                if (total > 0 && first.list.isEmpty()) {
                    throw JmException.Parse()
                }
                val pageSize = first.list.size.coerceAtLeast(1)
                var pagesLoaded = 1
                collect(first.list)
                onProgress(albums.size, total)

                while (albums.size < total && pagesLoaded < MAX_PAGES) {
                    verifyAccount()
                    val remainingPages = 1 + (total - albums.size - 1) / pageSize
                    val batchSize = minOf(BATCH, remainingPages, MAX_PAGES - pagesLoaded)
                    val batch = (pagesLoaded + 1)..(pagesLoaded + batchSize)
                    val results = batch
                        .map { p ->
                            async {
                                verifyAccount()
                                fetchPage(p)
                            }
                        }
                        .awaitAll()
                    verifyAccount()
                    for (result in results) {
                        pagesLoaded++
                        val previousSize = albums.size
                        collect(result.list)
                        if (albums.size == previousSize) throw JmException.Parse()
                        if (albums.size >= total) break
                    }
                    onProgress(albums.size, total)
                }

                if (albums.size > total || albums.keys.any { it.isBlank() }) throw JmException.Parse()
                val truncated = albums.size < total
                val snapshot = FavoriteSnapshot(
                    favoritedAlbums = albums.keys.toList(),
                    favoritedAuthors = albums.values.flatten().distinct(),
                    authorsByAlbum = albums,
                    syncedAt = now(),
                )
                synchronized(stateLock) {
                    verifyAccount()
                    val merged = snapshot.withEdits(syncEdits)
                    saveSnapshot(uid, merged)
                    if (activeUid == uid) {
                        activeSnapshot = merged
                        publishLocked()
                    }
                }
                FavoriteSyncResult(
                    count = albums.size,
                    total = total,
                    truncated = truncated,
                    pagesLoaded = pagesLoaded,
                    maxPages = MAX_PAGES,
                )
            } finally {
                synchronized(stateLock) {
                    syncingUid = null
                    syncEdits.clear()
                }
            }
        }
    }

    companion object {
        internal const val MAX_PAGES = 60
        private const val BATCH = 4
        private const val KEY_RULES = "rules"
        private const val KEY_FAV_PREFIX = "fav_snapshot_v2:"

        @Volatile
        private var instance: ContentFilter? = null

        fun of(context: Context): ContentFilter =
            instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }

        private fun create(context: Context): ContentFilter {
            val prefs = context.getSharedPreferences("jmreader_blocks", Context.MODE_PRIVATE)
            return ContentFilter(
                readRules = { prefs.getString(KEY_RULES, null) },
                writeRules = { value -> prefs.edit().putString(KEY_RULES, value).apply() },
                readFavoriteSnapshot = { uid -> prefs.getString(KEY_FAV_PREFIX + uid, null) },
                writeFavoriteSnapshot = { uid, value -> prefs.edit().putString(KEY_FAV_PREFIX + uid, value).apply() },
            )
        }

        fun matches(album: AlbumBrief, rules: BlockRules): Boolean = matches(
            id = album.id,
            name = album.name,
            author = album.localAuthors.takeIf { it.isNotEmpty() }?.joinToString("、") ?: album.author,
            category = album.category?.title,
            tags = if (rules.keywords.isEmpty()) emptyList() else album.listTags,
            rules = rules,
        )

        fun matches(
            id: String?,
            name: String,
            author: String,
            category: String?,
            tags: List<String>,
            rules: BlockRules,
        ): Boolean = rules.matcher.matches(id, name, author, category, tags)
    }
}
