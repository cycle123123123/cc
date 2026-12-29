package com.jmreader.ui.detail

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import com.jmreader.app.AppContainer
import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.download.BatchEnqueueResult
import com.jmreader.data.download.DownloadRequest
import com.jmreader.data.download.EnqueueResult
import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.AlbumDetail
import com.jmreader.data.model.ChapterEntry
import com.jmreader.data.model.CommentItem
import com.jmreader.data.model.ForumPage
import com.jmreader.data.model.SimpleResult
import com.jmreader.data.model.userMessage
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.common.PagedList

import kotlinx.coroutines.CancellationException
/**
 * 详情页的状态与动作集合（普通类，不是 ViewModel）。
 *
 * 由 [DetailScreen] 用 `remember(albumId)` 创建，随作品切换而重建；
 * 所有网络/仓库调用都收在这里，内部不弹 Toast，是否提示由屏幕层决定。
 */
class DetailState(
    val albumId: Long,
    private val container: AppContainer,
) {

    private val repo get() = container.repository

    var detail by mutableStateOf<AlbumDetail?>(null)
        private set
    var chapters by mutableStateOf<List<ChapterEntry>>(emptyList())
        private set
    internal val comments = commentPager { page -> repo.forum(albumId, page) }
    var isFavorite by mutableStateOf(false)
        private set
    var loading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var commentText by mutableStateOf("")
    var replyTo by mutableStateOf<CommentItem?>(null)
    var posting by mutableStateOf(false)
        private set
    /** 同作者其它作品；加载失败或空结果时保持为空列表（整块不渲染）。 */
    var authorWorks by mutableStateOf<List<AlbumBrief>>(emptyList())
        private set

    private var loadGeneration = 0L

    /** 提交评论的结果：区分「直接忽略」「未登录」「成功」「失败」。 */
    sealed interface PostResult {
        data object Skipped : PostResult
        data object NotLoggedIn : PostResult
        data object Success : PostResult
        data class Failure(val message: String) : PostResult
    }

    /** 加载作品详情与目录；失败写入 [error]（页面自行展示，不弹 Toast）。 */
    suspend fun load(): Result<AlbumDetail> {
        val sessionAtStart = repo.auth.accountSession
        val token = ++loadGeneration
        loading = true
        error = null
        val result = runCatchingCancellable { repo.album(albumId) }
        if (token != loadGeneration || repo.auth.accountSession !== sessionAtStart) {
            return result
        }
        result
            .onSuccess { album ->
                detail = album
                isFavorite = album.isFavorite
                chapters = repo.seriesChapters(album)
                    .ifEmpty { listOf(ChapterEntry(album.id, album.name.ifBlank { "開始閱讀" })) }
            }
            .onFailure { error = it.userMessage() }
        loading = false
        return result
    }

    private var commentsNeedRefresh = true

    suspend fun refreshComments() {
        commentsNeedRefresh = true
        if (comments.refresh()) commentsNeedRefresh = false
    }

    suspend fun loadMoreComments() {
        if (commentsNeedRefresh) refreshComments() else comments.loadMore()
    }

    /** 同作者其它作品：取前 8 个，排除自己；失败或空结果整块不渲染。 */
    suspend fun loadAuthorWorks() {
        val current = detail ?: return
        val authorName = current.author.joinToString(" ").trim()
        if (authorName.isNotBlank()) {
            runCatchingCancellable { repo.search(authorName, 1) }
                .onSuccess { page ->
                    authorWorks = page.content
                        .filter { it.id.isNotBlank() && it.id != current.id.toString() }
                        .take(8)
                }
        }
    }

    /** 切换收藏；成功后返回新的收藏状态，供屏幕层选择提示文案。 */
    suspend fun toggleFavorite(): Result<Boolean> {
        val sessionAtStart = repo.auth.accountSession
        val result = runCatchingCancellable { repo.toggleFavorite(albumId) }
        if (result.isSuccess && (sessionAtStart == null || repo.auth.accountSession !== sessionAtStart)) {
            throw CancellationException("帳號已切換")
        }
        result.onSuccess { toggled ->
            isFavorite = when (toggled.type) {
                "add" -> true
                "remove" -> false
                else -> return Result.failure(com.jmreader.data.model.JmException.Parse())
            }
            container.contentFilter.recordFavorite(
                albumId.toString(),
                detail?.author.orEmpty(),
                isFavorite,
                expectedUid = sessionAtStart?.uid,
            )
            if (sessionAtStart != null) {
                container.favoriteCovers.recordFavorite(
                    sessionAtStart.uid,
                    com.jmreader.data.model.AlbumBrief(
                        id = albumId.toString(), name = detail?.name.orEmpty(),
                        author = detail?.author?.joinToString("、").orEmpty(),
                        localAuthors = detail?.author.orEmpty(),
                    ),
                    isFavorite,
                )
            }
        }
        return result.map { isFavorite }
    }

    /** 点赞；失败由屏幕层提示。 */
    suspend fun toggleLike(): Result<Unit> {
        val album = detail ?: return Result.success(Unit)
        val sessionAtStart = repo.auth.accountSession
        return runCatchingCancellable { repo.toggleLike(albumId) }
            .map {
                if (sessionAtStart == null || repo.auth.accountSession !== sessionAtStart) {
                    throw CancellationException("帳號已切換")
                }
                val current = detail ?: album
                detail = current.copy(
                    liked = !current.liked,
                    likes = (current.likes + if (current.liked) -1 else 1).coerceAtLeast(0),
                )
            }
    }

    /** 发表评论；成功后清空输入、退出回复态并刷新评论列表。 */
    suspend fun submitComment(): PostResult {
        val text = commentText.trim()
        if (text.isEmpty() || posting) return PostResult.Skipped
        if (container.repository.auth.member.value == null) return PostResult.NotLoggedIn
        posting = true
        val result = runCatchingCancellable { repo.postComment(albumId, text, replyTo?.cid) }
        posting = false
        return result.fold(
            onSuccess = {
                commentText = ""
                replyTo = null
                refreshComments()
                PostResult.Success
            },
            onFailure = { PostResult.Failure(it.userMessage()) },
        )
    }

    /** 删除评论；成功结果交由屏幕层提示，之后自行调用 [refreshComments]。 */
    suspend fun deleteComment(id: String): Result<SimpleResult> =
        runCatchingCancellable { repo.deleteComment(id) }

    /** 给评论点赞；失败由屏幕层提示。 */
    suspend fun voteComment(id: String): Result<Boolean> =
        runCatchingCancellable { repo.voteComment(id) }

    suspend fun enqueueDownload(chapter: ChapterEntry): EnqueueResult =
        container.downloads.enqueue(DownloadRequest(
            chapter.id, albumId, chapter.title,
            chapters.indexOfFirst { it.id == chapter.id }.takeIf { it >= 0 }, detail?.name.orEmpty(),
        ))

    /** 一键把整本所有章节加入下载队列，区分新加入、跳过与写盘失败数量。 */
    suspend fun enqueueAllDownloads(): BatchEnqueueResult {
        if (chapters.isEmpty()) return BatchEnqueueResult(added = 0, skipped = 0, failed = 0)
        return container.downloads.enqueueAll(
            chapters.mapIndexed { i, chapter -> DownloadRequest(chapter.id, albumId, chapter.title, i, detail?.name.orEmpty()) },
        )
    }

    /** 单话本的下载入口：有目录用第一话，否则退回作品本身。 */
    suspend fun enqueueDownloadFirst(): EnqueueResult {
        val album = detail ?: return EnqueueResult.AlreadyExists
        val first = chapters.firstOrNull()
        return if (first != null) {
            enqueueDownload(first)
        } else {
            container.downloads.enqueue(album.id, album.id, album.name)
        }
    }

    fun addTagKeyword(tag: String) {
        container.contentFilter.addKeyword(tag)
    }

    fun blockAuthor(name: String) {
        container.contentFilter.addAuthor(name)
    }
}

internal fun commentPager(fetch: suspend (Int) -> ForumPage): PagedList<CommentItem> =
    PagedList(keyOf = CommentItem::cid) { page ->
        val result = fetch(page)
        val comments = result.list.filter { it.cid.isNotBlank() }.distinctBy(CommentItem::cid)
        PageResult(comments, result.total)
    }
