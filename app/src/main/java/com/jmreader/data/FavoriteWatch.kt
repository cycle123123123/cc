package com.jmreader.data

import android.content.Context

import com.jmreader.data.model.AlbumBrief

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
/** 一本被追更的韓漫。`resolved` 表示已經拉過詳情、確認過是否連載。 */
@Serializable
data class WatchItem(
    val id: String,
    val name: String,
    val updateAt: Long = 0L,
    val serial: Boolean = false,
    val chapterCount: Int = 0,
    val latestCid: Long = 0L,
    val latestTitle: String = "",
    val resolved: Boolean = false,
)

/** 一次檢查发现的更新。 */
@Serializable
data class WatchUpdate(
    val albumId: Long,
    val name: String,
    val newChapters: Int,
    val latestTitle: String,
)

data class WatchSnapshot(
    val items: List<WatchItem> = emptyList(),
    val updates: List<WatchUpdate> = emptyList(),
    val lastCheckAt: Long = 0L,
    val checking: Boolean = false,
    val error: String? = null,
) {
    val pendingCount: Int get() = updates.size
}

/**
 * 只追「韓漫 + 連載」的更新檢查。
 *
 * 為什麼不是全量：
 * - 收藏裡大量是同人/短篇，不會有新章節，查了純浪費流量；
 * - 韓漫連載才是「會一直出下一話」的類型。
 *
 * 分類直接來自收藏接口的 `category`（無需額外請求）；是否連載必須看詳情裡的
 * `tags` 是否含「連載」，所以首次會為每本韓漫補一次詳情，之後只比對
 * `update_at` / 章節數 / 最新章節 id，不再重複拉詳情。
 */
class FavoriteWatch internal constructor(
    private val readStored: (String) -> String?,
    private val writeStored: (String, String) -> Unit,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private class AccountWatch(initial: WatchSnapshot) {
        val state = MutableStateFlow(initial)
        val snapshot = state.asStateFlow()
        var scanOwner: Any? = null
    }

    private val accounts = mutableMapOf<String, AccountWatch>()

    private fun watch(uid: String): AccountWatch = synchronized(accounts) {
        accounts.getOrPut(uid) { AccountWatch(load(uid)) }
    }

    fun snapshot(uid: String): StateFlow<WatchSnapshot> = watch(uid).snapshot

    /**
     * 掃描收藏並比對更新。
     *
     * @param detailBudget 本次最多補多少本詳情（首次建立清單時限制請求量）。
     */
    suspend fun check(
        repo: JmRepository,
        force: Boolean = false,
        detailBudget: Int = DEFAULT_DETAIL_BUDGET,
    ): WatchSnapshot {
        val session = repo.auth.accountSession ?: return WatchSnapshot()
        return checkAccount(
            uid = session.uid,
            owner = session,
            isCurrentAccount = { repo.auth.accountSession === session },
            force = force,
            detailBudget = detailBudget,
            favorites = { verifyAccount -> fetchFavorites(repo, verifyAccount) },
            resolve = { brief ->
                val aid = brief.id.toLongOrNull() ?: error("作品編號無效")
                val detail = repo.freshAlbum(aid)
                val chapters = repo.seriesChapters(detail)
                val latest = chapters.lastOrNull()
                WatchItem(
                    id = brief.id,
                    name = brief.name,
                    updateAt = brief.updateAt,
                    serial = isSerial(detail.tags, chapters.size),
                    chapterCount = chapters.size,
                    latestCid = latest?.id ?: 0L,
                    latestTitle = latest?.title.orEmpty(),
                    resolved = true,
                )
            },
        )
    }

    internal suspend fun checkAccount(
        uid: String,
        owner: Any,
        isCurrentAccount: () -> Boolean,
        force: Boolean,
        detailBudget: Int,
        favorites: suspend (() -> Unit) -> List<AlbumBrief>,
        resolve: suspend (AlbumBrief) -> WatchItem,
    ): WatchSnapshot {
        val watch = watch(uid)
        val job = currentCoroutineContext()
        val verifyAccount = {
            job.ensureActive()
            if (!isCurrentAccount()) throw CancellationException("Account changed")
        }
        val start = synchronized(watch) {
            verifyAccount()
            val current = watch.state.value
            if (watch.scanOwner === owner || (!force && System.currentTimeMillis() - current.lastCheckAt < CHECK_INTERVAL_MS)) {
                return current
            }
            watch.scanOwner = owner
            watch.state.value = current.copy(checking = true, error = null)
            current
        }

        return try {
            val hanman = favorites(verifyAccount)
                .filter { it.category?.title == HANMAN }
                .sortedByDescending { it.updateAt }

            val previous = start.items.associateBy { it.id }
            val next = ArrayList<WatchItem>(hanman.size)
            val updates = ArrayList<WatchUpdate>()
            // 顺序分配预算，每批两个请求。按原顺序合并，避免慢请求改变提醒顺序。
            val pending = hanman.filter { brief ->
                val old = previous[brief.id]
                brief.id.toLongOrNull() != null && (old == null || !old.resolved || old.updateAt != brief.updateAt)
            }.take(detailBudget.coerceAtLeast(0))
            val resolved = mutableMapOf<String, WatchItem?>()
            for (pair in pending.chunked(2)) {
                val results = coroutineScope {
                    pair.map { brief ->
                        async {
                            verifyAccount()
                            val item = com.jmreader.core.runCatchingCancellable { resolve(brief) }.getOrNull()
                            verifyAccount()
                            brief.id to item
                        }
                    }.awaitAll()
                }
                resolved.putAll(results)
            }

            for (brief in hanman) {
                val aid = brief.id.toLongOrNull() ?: continue
                val old = previous[brief.id]
                val item = resolved[brief.id]
                if (item != null) {
                    if (item.serial && old != null && old.resolved) {
                        val delta = item.chapterCount - old.chapterCount
                        if (delta > 0 || item.latestCid != old.latestCid) {
                            updates += WatchUpdate(
                                albumId = aid,
                                name = brief.name,
                                newChapters = delta.coerceAtLeast(0),
                                latestTitle = item.latestTitle,
                            )
                        }
                    }
                    next += item
                    continue
                }

                next += old?.copy(name = brief.name)
                    ?: WatchItem(id = brief.id, name = brief.name, updateAt = brief.updateAt)
            }

            synchronized(watch) {
                verifyAccount()
                val result = WatchSnapshot(
                    items = next,
                    updates = (
                        updates + watch.state.value.updates.filter { old -> updates.none { it.albumId == old.albumId } }
                        ).sortedByDescending { it.albumId },
                    lastCheckAt = System.currentTimeMillis(),
                )
                persist(uid, result)
                watch.state.value = result
                result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            synchronized(watch) {
                verifyAccount()
                watch.state.value.copy(checking = false, error = e.message ?: "檢查失敗")
                    .also { watch.state.value = it }
            }
        } finally {
            synchronized(watch) {
                if (watch.scanOwner === owner) {
                    watch.scanOwner = null
                    watch.state.value = watch.state.value.copy(checking = false)
                }
            }
        }
    }

    /** 用户看過提醒後清掉，避免一直掛著。 */
    fun clearUpdates(uid: String) = removeUpdates(uid) { true }

    /** 打开某一本后只清掉它自己的提醒。 */
    fun acknowledge(uid: String, albumId: Long) = removeUpdates(uid) { it.albumId == albumId }

    private fun removeUpdates(uid: String, matches: (WatchUpdate) -> Boolean) {
        val watch = watch(uid)
        synchronized(watch) {
            val current = watch.state.value
            val remaining = current.updates.filterNot(matches)
            if (remaining.size == current.updates.size) return
            val next = current.copy(updates = remaining)
            persist(uid, next)
            watch.state.value = next
        }
    }

    private suspend fun fetchFavorites(repo: JmRepository, verifyAccount: () -> Unit) =
        readWatchPages(MAX_PAGES) { page ->
            verifyAccount()
            repo.favorites(page, "").also { verifyAccount() }
        }

    private fun persist(uid: String, value: WatchSnapshot) {
        val stored = Stored(
            items = value.items,
            updates = value.updates,
            lastCheckAt = value.lastCheckAt,
        )
        runCatching {
            writeStored(uid, json.encodeToString(Stored.serializer(), stored))
        }
    }

    private fun load(uid: String): WatchSnapshot {
        val raw = readStored(uid) ?: return WatchSnapshot()
        val stored = runCatching { json.decodeFromString(Stored.serializer(), raw) }.getOrNull()
            ?: return WatchSnapshot()
        return WatchSnapshot(
            items = stored.items,
            updates = stored.updates,
            lastCheckAt = stored.lastCheckAt,
        )
    }

    @Serializable
    private data class Stored(
        val items: List<WatchItem> = emptyList(),
        val updates: List<WatchUpdate> = emptyList(),
        val lastCheckAt: Long = 0L,
    )

    companion object {
        /** 韓漫在接口裡的分類名。 */
        const val HANMAN = "韓漫"

        // An old unowned snapshot cannot safely be attributed to an account.
        private const val KEY_PREFIX = "watch_v2:"
        private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val DEFAULT_DETAIL_BUDGET = 30
        private const val MAX_PAGES = 12

        /** 有「連載」標籤，或章節數多於 1 話（有些條目沒打標籤）。 */
        internal fun isSerial(tags: List<String>, chapterCount: Int): Boolean =
            chapterCount > 1 || tags.any { it == "連載" }

        @Volatile
        private var instance: FavoriteWatch? = null

        fun of(context: Context): FavoriteWatch =
            instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }

        private fun create(context: Context): FavoriteWatch {
            val prefs = context.getSharedPreferences("jmreader_watch", Context.MODE_PRIVATE)
            return FavoriteWatch(
                readStored = { uid -> prefs.getString(KEY_PREFIX + uid, null) },
                writeStored = { uid, value -> prefs.edit().putString(KEY_PREFIX + uid, value).apply() },
            )
        }
    }
}

internal suspend fun readWatchPages(limit: Int, fetch: suspend (Int) -> com.jmreader.data.model.FavoritePage): List<AlbumBrief> {
    val seen = linkedMapOf<String, AlbumBrief>()
    var total: Int? = null
    for (page in 1..limit) {
        val response = fetch(page)
        val reported = response.total.toIntOrNull()?.takeIf { it >= 0 }
        if (reported != null) total = maxOf(total ?: 0, reported)
        val before = seen.size
        for (book in response.list) if (book.id.isNotBlank()) seen[book.id] = book
        if (response.list.isEmpty() && (total == null || seen.size >= total)) break
        if (before == seen.size) throw com.jmreader.data.model.JmException.Parse()
        if (total != null && total > 0 && seen.size >= total) break
    }
    return seen.values.toList()
}
