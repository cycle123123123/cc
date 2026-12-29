package com.jmreader.ui.library

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.FavoritePage
import com.jmreader.data.model.FolderItem
import com.jmreader.data.model.HistoryPage
import com.jmreader.data.model.JmException
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.common.PagedList
import com.jmreader.ui.common.RefreshPolicy

/** 标识当前激活的收藏分页实例，避免旧收藏夹或旧账号请求晚到后回写状态。 */
internal class FavoritesSubmission(
    val generation: Long,
    val uid: String,
    val accountSession: Any,
    val folderId: String,
    val pager: PagedList<AlbumBrief>,
)

/** 标识当前激活的云端历史分页实例，避免旧账号或旧请求触发错误登出。 */
internal class HistorySubmission(
    val generation: Long,
    val uid: String,
    val accountSession: Any,
    val pager: PagedList<AlbumBrief>,
)
/**
 * 「我的」页保活状态，挂在 [com.jmreader.ui.navigation.AppRoot] 上。
 *
 * 切走再切回时保留：当前内部 tab、搜索词、网格滚动位置、收藏夹选择，
 * 以及收藏/云端历史两条分页流水线（不再每次重新请求）。
 */
class LibraryState {
    val tab = mutableIntStateOf(0)
    val query = mutableStateOf("")
    /**
     * 三个子 tab 共用同一个滚动状态：切换时不发任何 scroll 指令，
     * 位置保持当前像素偏移（列表变短时由 LazyGrid 自动夹紧）。
     */
    val gridState = LazyGridState()
    val searchOpen = mutableStateOf(false)

    val folders = mutableStateOf<List<FolderItem>>(emptyList())
    val folderId = mutableStateOf("")
    val loadedFolder = mutableStateOf<String?>(null)

    var favoritesPaged by mutableStateOf<PagedList<AlbumBrief>?>(null)
    var historyPaged by mutableStateOf<PagedList<AlbumBrief>?>(null)

    val showFolders = mutableStateOf(false)
    val newFolderName = mutableStateOf("")
    val renameTarget = mutableStateOf<FolderItem?>(null)
    val renameText = mutableStateOf("")
    val moveTarget = mutableStateOf<AlbumBrief?>(null)
    val showClearHistory = mutableStateOf(false)

    /** 上一次成功刷新收藏 / 历史的时间；0 表示从未加载。 */
    var seenFavoriteChange: Long = 0
    var favoritesAt: Long = 0L
    var historyAt: Long = 0L

    /** 当前数据所属账号；换账号时清空上一个人的收藏/历史缓存。 */
    var uid: String = ""

    /** 最近一次已登录账号 UID，用于区分首次进入/同 UID 重登与真实换账号。 */
    private var lastAccountUid: String = ""

    internal var accountSession: Any? = null
        private set

    internal var favoritesSubmission by mutableStateOf<FavoritesSubmission?>(null)
        private set

    internal var historySubmission by mutableStateOf<HistorySubmission?>(null)
        private set

    private var nextFavoritesGeneration = 0L
    private var nextHistoryGeneration = 0L

    internal fun syncAccount(uid: String, accountSession: Any?) {
        if (this.accountSession === accountSession && this.uid == uid) return
        val uidChanged = lastAccountUid.isNotEmpty() && uid.isNotEmpty() && lastAccountUid != uid
        favoritesPaged?.reset()
        historyPaged?.reset()
        favoritesSubmission = null
        historySubmission = null
        favoritesPaged = null
        historyPaged = null
        favoritesAt = 0L
        historyAt = 0L
        folders.value = emptyList()
        loadedFolder.value = null
        // 账号/会话切换时关闭旧会话的收藏夹写操作弹窗和目标，避免对新会话误操作
        showFolders.value = false
        newFolderName.value = ""
        renameTarget.value = null
        renameText.value = ""
        moveTarget.value = null
        if (uidChanged) {
            folderId.value = ""
            query.value = ""
            searchOpen.value = false
        }
        if (uid.isNotEmpty()) lastAccountUid = uid
        this.uid = uid
        this.accountSession = accountSession
    }

    internal fun isAccountActive(
        expectedSession: Any?,
        currentAccount: () -> Any?,
    ): Boolean = expectedSession != null &&
        accountSession === expectedSession &&
        currentAccount() === expectedSession

    internal fun isCurrentFavorites(
        submission: FavoritesSubmission,
        currentAccount: () -> Any?,
    ): Boolean = favoritesSubmission === submission &&
        favoritesPaged === submission.pager &&
        folderId.value == submission.folderId &&
        isAccountActive(submission.accountSession, currentAccount)

    internal fun isCurrentHistory(
        submission: HistorySubmission,
        currentAccount: () -> Any?,
    ): Boolean = historySubmission === submission &&
        historyPaged === submission.pager &&
        isAccountActive(submission.accountSession, currentAccount)

    internal fun activeFavoritesPager(
        accountSession: Any?,
        folderId: String,
    ): PagedList<AlbumBrief>? = favoritesSubmission
        ?.takeIf {
            accountSession != null &&
                this.accountSession === accountSession &&
                it.accountSession === accountSession &&
                it.folderId == folderId &&
                favoritesPaged === it.pager
        }
        ?.pager

    internal fun activeHistoryPager(
        accountSession: Any?,
    ): PagedList<AlbumBrief>? = historySubmission
        ?.takeIf {
            accountSession != null &&
                this.accountSession === accountSession &&
                it.accountSession === accountSession &&
                historyPaged === it.pager
        }
        ?.pager

    private fun ensureFavoritesSubmission(
        uid: String,
        accountSession: Any,
        currentAccount: () -> Any?,
        folderId: String,
        onAuthError: () -> Unit,
        fetch: suspend (page: Int, folderId: String) -> FavoritePage,
    ): FavoritesSubmission {
        syncAccount(uid, accountSession)
        val existing = favoritesSubmission
        if (existing != null &&
            existing.accountSession === accountSession &&
            existing.folderId == folderId &&
            favoritesPaged === existing.pager
        ) {
            return existing
        }
        lateinit var submission: FavoritesSubmission
        val pager = PagedList<AlbumBrief>(
            keyOf = { it.id },
            onError = { error ->
                if (error is JmException.Auth && isCurrentFavorites(submission, currentAccount)) {
                    onAuthError()
                }
            },
        ) { page ->
            val result = fetch(page, folderId)
            PageResult(result.list, result.total.toIntOrNull() ?: result.list.size) {
                if (isCurrentFavorites(submission, currentAccount)) {
                    folders.value = result.folderList
                }
            }
        }
        submission = FavoritesSubmission(++nextFavoritesGeneration, uid, accountSession, folderId, pager)
        favoritesSubmission = submission
        favoritesPaged = pager
        return submission
    }

    private fun ensureHistorySubmission(
        uid: String,
        accountSession: Any,
        currentAccount: () -> Any?,
        onAuthError: () -> Unit,
        fetch: suspend (page: Int) -> HistoryPage,
    ): HistorySubmission {
        syncAccount(uid, accountSession)
        val existing = historySubmission
        if (existing != null &&
            existing.accountSession === accountSession &&
            historyPaged === existing.pager
        ) {
            return existing
        }
        lateinit var submission: HistorySubmission
        val pager = PagedList<AlbumBrief>(
            keyOf = { it.id },
            onError = { error ->
                if (error is JmException.Auth && isCurrentHistory(submission, currentAccount)) {
                    onAuthError()
                }
            },
        ) { page ->
            val result = fetch(page)
            PageResult(result.list, result.total)
        }
        submission = HistorySubmission(++nextHistoryGeneration, uid, accountSession, pager)
        historySubmission = submission
        historyPaged = pager
        return submission
    }

    internal suspend fun loadFavoritesIfNeeded(
        uid: String,
        accountSession: Any?,
        currentAccount: () -> Any?,
        now: () -> Long = System::currentTimeMillis,
        onAuthError: () -> Unit,
        fetch: suspend (page: Int, folderId: String) -> FavoritePage,
    ): Boolean {
        if (accountSession == null || currentAccount() !== accountSession) return false
        syncAccount(uid, accountSession)
        val targetFolder = folderId.value
        val submission = ensureFavoritesSubmission(
            uid = uid,
            accountSession = accountSession,
            currentAccount = currentAccount,
            folderId = targetFolder,
            onAuthError = onAuthError,
            fetch = fetch,
        )
        val stale = RefreshPolicy.isStale(favoritesAt, now(), RefreshPolicy.LibraryTtlMs)
        val folderChanged = loadedFolder.value != targetFolder
        if (!folderChanged && submission.pager.loaded && !stale) return false
        loadedFolder.value = targetFolder
        if (submission.pager.refresh() && isCurrentFavorites(submission, currentAccount)) {
            favoritesAt = now()
            return true
        }
        return false
    }

    internal suspend fun loadHistoryIfNeeded(
        uid: String,
        accountSession: Any?,
        currentAccount: () -> Any?,
        now: () -> Long = System::currentTimeMillis,
        onAuthError: () -> Unit,
        fetch: suspend (page: Int) -> HistoryPage,
    ): Boolean {
        if (accountSession == null || currentAccount() !== accountSession) return false
        val submission = ensureHistorySubmission(
            uid = uid,
            accountSession = accountSession,
            currentAccount = currentAccount,
            onAuthError = onAuthError,
            fetch = fetch,
        )
        val stale = RefreshPolicy.isStale(historyAt, now(), RefreshPolicy.LibraryTtlMs)
        if (submission.pager.loaded && !stale) return false
        if (submission.pager.refresh() && isCurrentHistory(submission, currentAccount)) {
            historyAt = now()
            return true
        }
        return false
    }

    internal suspend fun refreshActiveFavorites(
        expectedSession: Any?,
        currentAccount: () -> Any?,
        now: () -> Long = System::currentTimeMillis,
    ): Boolean {
        val submission = favoritesSubmission ?: return false
        if (!isCurrentFavorites(submission, currentAccount)) return false
        if (submission.accountSession !== expectedSession) return false
        if (submission.pager.refresh() && isCurrentFavorites(submission, currentAccount)) {
            favoritesAt = now()
            return true
        }
        return false
    }

    internal suspend fun onFavoriteFolderDeleted(
        deletedFid: String,
        expectedSession: Any?,
        currentAccount: () -> Any?,
        now: () -> Long = System::currentTimeMillis,
    ): Boolean {
        if (!isAccountActive(expectedSession, currentAccount)) return false
        if (folderId.value == deletedFid && deletedFid.isNotEmpty()) {
            if (favoritesSubmission?.folderId == deletedFid) {
                favoritesPaged?.reset()
                favoritesSubmission = null
                favoritesPaged = null
            }
            // 删除当前收藏夹后只切回「全部」，由 folderId 变化后的 effect 刷新新列表
            folderId.value = ""
            return false
        }
        return refreshActiveFavorites(expectedSession, currentAccount, now)
    }
}
