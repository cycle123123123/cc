package com.jmreader.ui.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.model.ChapterEntry

internal enum class ReaderMode { VERTICAL, HORIZONTAL }

internal data class PendingAlignment(
    val token: Long,
    val targetPage: Int,
)

/**
 * 集中管理阅读器当前话的初始页、当前页、横竖模式切换与进度可写条件。
 *
 * 约定：
 * - 外部入口（详情、继续阅读、下载等）以 [restoreProgress] = true 恢复有效保存进度；
 * - 阅读器内切话以 [restoreProgress] = false 强制从第 0 页开始；
 * - 在章节正文未加载、空页列表、或横竖模式切换未完成对齐之前，禁止写入阅读进度。
 */
internal class ReaderPageState(
    val cid: Long,
    val restoreProgress: Boolean,
    savedPage: Int,
    initialMode: ReaderMode,
) {
    val savedPage: Int = savedPage.coerceAtLeast(0)

    /** 正文尺寸尚未加载时给 Compose 滚动状态用的初始种子页码。 */
    val initialSeedPage: Int = if (restoreProgress) this.savedPage else 0

    var mode by mutableStateOf(initialMode)
        private set

    var pageCount by mutableIntStateOf(0)
        private set

    var currentPage by mutableIntStateOf(initialSeedPage)
        private set

    var positionReady by mutableStateOf(false)
        private set

    var hasInitializedChapter by mutableStateOf(false)
        private set

    var pendingAlignment by mutableStateOf<PendingAlignment?>(null)
        private set

    private var nextToken = 0L

    fun canPersistProgress(activeCid: Long): Boolean =
        activeCid == cid && hasInitializedChapter && positionReady && pageCount > 0

    /**
     * 当章节页数首次到达或刷新（例如本地元数据切到线上数据）时同步页码边界。
     *
     * 首次有页数时按 [restoreProgress] 决定起点并请求对齐；
     * 已初始化后再刷新页数时保留当前页并仅在越界或尚未对齐时重新对齐。
     */
    fun onDataLoaded(newPageCount: Int) {
        val safeCount = newPageCount.coerceAtLeast(0)
        pageCount = safeCount
        if (safeCount == 0) {
            currentPage = 0
            positionReady = false
            pendingAlignment = null
            return
        }

        if (!hasInitializedChapter) {
            val rawInitial = if (restoreProgress) savedPage else 0
            val target = ReaderGeometry.clampPage(rawInitial, safeCount)
            currentPage = target
            hasInitializedChapter = true
            positionReady = false
            pendingAlignment = PendingAlignment(++nextToken, target)
        } else {
            val clamped = ReaderGeometry.clampPage(currentPage, safeCount)
            if (clamped != currentPage || !positionReady) {
                currentPage = clamped
                positionReady = false
                pendingAlignment = PendingAlignment(++nextToken, clamped)
            }
        }
    }

    /**
     * 横竖模式切换：保留当前页并立即关闭进度可写，等待新容器滚动对齐后再恢复。
     */
    fun toggleMode(): ReaderMode {
        val nextMode = if (mode == ReaderMode.VERTICAL) ReaderMode.HORIZONTAL else ReaderMode.VERTICAL
        mode = nextMode
        positionReady = false
        if (pageCount > 0) {
            val preserved = ReaderGeometry.clampPage(currentPage, pageCount)
            currentPage = preserved
            pendingAlignment = PendingAlignment(++nextToken, preserved)
        } else {
            pendingAlignment = null
        }
        return nextMode
    }

    /** 仅当 [token] 仍对应最新待对齐请求且章节非空时，才把位置标记为就绪。 */
    fun confirmAligned(token: Long): Boolean {
        val pending = pendingAlignment ?: return false
        if (pending.token != token || pageCount <= 0) return false
        currentPage = ReaderGeometry.clampPage(pending.targetPage, pageCount)
        pendingAlignment = null
        positionReady = true
        return true
    }

    /** 滚动/翻页位置变化时更新当前页；未就绪或为空列表时返回 null，拒绝写入过渡位置。 */
    fun onScrolledTo(page: Int, activeCid: Long = cid): Int? {
        if (!canPersistProgress(activeCid)) return null
        val clamped = ReaderGeometry.clampPage(page, pageCount)
        currentPage = clamped
        return clamped
    }
}

/**
 * 统一协调阅读进度采集、离开冻结与后台补采：
 * - 顶栏返回 / 系统返回 / 主动切话调用 [captureAndFlushOnLeave]，先按实时位置补采再冻结并 flush；
 * - 生命周期 `ON_STOP` 调用 [captureAndFlushOnStop]，仅当前可交互且未离开的 reader 补采并 flush，
 *   不设置 [leaving]，保证正常前后台切换后仍可继续翻页更新；
 * - `snapshotFlow`、离开、后台复用同一 [currentIndex] 采集入口，且用 [lastPersistedPage] 避免重复入队。
 */
internal class ReaderProgressController(
    private val pageState: ReaderPageState,
    private val cid: Long,
    val currentIndex: () -> Int,
    private val saveProgress: (page: Int) -> Unit,
    private val flush: () -> Unit,
) {
    var leaving by mutableStateOf(false)
        private set

    private var lastPersistedPage: Int? = null

    fun onObservedIndex(index: Int, isActive: Boolean): Int? {
        if (leaving || !isActive) return null
        return persistIndex(index)
    }

    fun captureAndFlushOnStop(isActive: Boolean): Int? {
        if (leaving || !isActive) return null
        val saved = captureCurrent()
        flush()
        return saved
    }

    fun captureAndFlushOnLeave(): Int? {
        var saved: Int? = null
        if (!leaving) {
            leaving = true
            saved = captureCurrent()
        }
        flush()
        return saved
    }

    fun onDisposed() {
        leaving = true
        flush()
    }

    private fun captureCurrent(): Int? {
        if (!pageState.canPersistProgress(cid)) return null
        return persistIndex(currentIndex())
    }

    private fun persistIndex(index: Int): Int? {
        val page = pageState.onScrolledTo(index, cid) ?: return null
        if (page == lastPersistedPage) return null
        lastPersistedPage = page
        saveProgress(page)
        return page
    }
}

/**
 * 计算快到末尾时需要预取的下一话 id。
 *
 * - 空正文（[pageCount] <= 0）不触发；
 * - 未进入末尾 [remainingThreshold] 页窗口时不触发；
 * - 当前话 [cid] 不在目录中时不触发（避免 `indexOfFirst == -1` 误取第一话）。
 */
internal fun nextChapterToPrefetch(
    cid: Long,
    pageCount: Int,
    currentIndex: Int,
    chapters: List<ChapterEntry>,
    remainingThreshold: Int = 3,
): Long? {
    if (pageCount <= 0) return null
    if (pageCount - currentIndex > remainingThreshold) return null
    val index = chapters.indexOfFirst { it.id == cid }
    if (index < 0) return null
    return chapters.getOrNull(index + 1)?.id
}

/**
 * 执行一次下一话预取，仅在成功完成后才记入 [prefetched]；
 * 若在完成前被取消或抛出异常，取消仍按 [runCatchingCancellable] 原样传播，
 * 且不会把未完成的章节标记为已预取，从而允许再次进入窗口时重试。
 */
internal suspend fun runChapterPrefetch(
    nextCid: Long,
    prefetched: MutableSet<Long>,
    prefetch: suspend (Long) -> Unit,
) {
    if (nextCid in prefetched) return
    runCatchingCancellable { prefetch(nextCid) }
        .onSuccess { prefetched.add(nextCid) }
}
