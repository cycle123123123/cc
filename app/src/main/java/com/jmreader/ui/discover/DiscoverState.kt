package com.jmreader.ui.discover

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.CategoryBlock
import com.jmreader.data.model.CategoryNode
import com.jmreader.data.model.WeekOptions
import com.jmreader.data.model.userMessage
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.common.PagedList
import com.jmreader.ui.common.RefreshPolicy

import kotlinx.coroutines.CancellationException
/**
 * 發現頁的保活狀態，掛在 [com.jmreader.ui.navigation.AppRoot] 上。
 *
 * 只保存「界面/数据」本身，不持有 repo；PagedList 在首次进入时懒创建，
 * 之后切换底部 tab 复用同一份列表、筛选条件和滚动位置。
 */
class DiscoverState {
    val tabIndex = mutableIntStateOf(0)

    val category = CategoryState()
    val tag = TagState()
    val week = WeekState()
    val recommend = RecommendState()
    internal val ranking = RankingState()
}

/** 发起分类请求时固定的筛选条件，确保后续 loadMore 使用同一组参数。 */
internal data class CategoryParameters(
    val slug: String,
    val subSlug: String,
    val order: String,
) {
    val categoryValue: String
        get() = if (subSlug.isNotBlank()) "${slug}_$subSlug" else slug
}

/** 标识当前激活的分类请求，防止旧筛选或手动刷新晚到后写回最新状态。 */
internal data class CategorySubmission(
    val generation: Long,
    val parameters: CategoryParameters,
)

/** 创建绑定固定分类参数的 PagedList。 */
internal fun <T> pagedListForCategory(
    parameters: CategoryParameters,
    keyOf: (T) -> String,
    fetch: suspend (parameters: CategoryParameters, page: Int) -> PageResult<T>,
): PagedList<T> = PagedList(
    keyOf = keyOf,
    fetch = { page -> fetch(parameters, page) },
)

/** 分類 tab：筛选条件 + 分页列表 + 滚动位置。 */
class CategoryState {
    val categories = mutableStateOf<List<CategoryNode>>(emptyList())
    val slug = mutableStateOf("")
    val subSlug = mutableStateOf("")
    val order = mutableStateOf("")
    val filtersOpen = mutableStateOf(true)
    val loadError = mutableStateOf<String?>(null)
    val gridState = LazyGridState()

    /** 上一次成功拉到分类树的时间。 */
    var categoriesAt: Long = 0L

    var paged by mutableStateOf<PagedList<AlbumBrief>?>(null)

    /** 上一次处理过「切换主分类时清空子分类」的 slug。 */
    var lastSlugForSub: String = ""

    /** 上一次成功刷新第一页的时间；0 表示从未加载。 */
    var loadedAt: Long = 0L

    internal var submitted by mutableStateOf<CategorySubmission?>(null)
        private set

    private var nextGeneration = 0L

    internal fun currentParameters(): CategoryParameters =
        CategoryParameters(slug.value, subSlug.value, order.value)

    internal fun beginFilter(
        parameters: CategoryParameters,
        pager: PagedList<AlbumBrief>,
    ): CategorySubmission {
        val submission = CategorySubmission(++nextGeneration, parameters)
        submitted = submission
        loadedAt = 0L
        paged = pager
        return submission
    }

    internal fun isCurrent(submission: CategorySubmission): Boolean =
        submitted == submission

    internal suspend fun loadIfNeeded(
        now: () -> Long = System::currentTimeMillis,
        fetch: suspend (CategoryParameters, Int) -> PageResult<AlbumBrief>,
    ) {
        val params = currentParameters()
        if (params.slug.isBlank()) return
        val activePager = paged
        val activeSubmission = submitted
        val filterChanged = activePager == null || activeSubmission?.parameters != params
        val stale = RefreshPolicy.isStale(loadedAt, now(), RefreshPolicy.ListTtlMs)
        if (!filterChanged && activePager!!.loaded && !stale) return

        val (submission, targetPager) = if (filterChanged) {
            val nextPager = pagedListForCategory(params, keyOf = { it.id }, fetch = fetch)
            beginFilter(params, nextPager) to nextPager
        } else {
            activeSubmission!! to activePager!!
        }
        if (targetPager.refresh() && isCurrent(submission)) {
            loadedAt = now()
        }
    }

    internal suspend fun refreshNow(
        now: () -> Long = System::currentTimeMillis,
        fetch: suspend (CategoryParameters, Int) -> PageResult<AlbumBrief>,
    ) {
        val params = currentParameters()
        if (params.slug.isBlank()) return
        val activePager = paged
        val activeSubmission = submitted
        val (submission, targetPager) = if (activePager != null && activeSubmission?.parameters == params) {
            activeSubmission to activePager
        } else {
            val nextPager = pagedListForCategory(params, keyOf = { it.id }, fetch = fetch)
            beginFilter(params, nextPager) to nextPager
        }
        if (targetPager.refresh() && isCurrent(submission)) {
            loadedAt = now()
        }
    }
}

/** 標籤 tab：静态分组，只在过期时重拉一次。 */
class TagState {
    val blocks = mutableStateOf<List<CategoryBlock>>(emptyList())
    val loading = mutableStateOf(true)
    var loadedAt: Long = 0L
}

/** 标识一组唯一的週榜查询条件（类型 + 期数）。 */
internal data class WeekQuery(
    val type: String,
    val period: String,
)

/** 绑定的週榜成功缓存快照：查询条件、列表数据与成功时间戳始终绑定在一起。 */
internal data class WeekCacheEntry(
    val query: WeekQuery,
    val albums: List<AlbumBrief>,
    val loadedAt: Long,
)

/** 标识当前激活的週榜列表请求，防止旧条件或旧重试晚到覆盖最新状态。 */
internal data class WeekSubmission(
    val generation: Long,
    val query: WeekQuery,
)

/** 週榜 tab：期数/类型选择 + 列表。 */
class WeekState {
    val options = mutableStateOf<WeekOptions?>(null)
    val type = mutableStateOf("")
    val period = mutableStateOf("")
    val albums = mutableStateOf<List<AlbumBrief>>(emptyList())
    val loading = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    val reloadKey = mutableIntStateOf(0)

    /** 上一次成功拉到期数/类型选项的时间。 */
    var optionsAt: Long = 0L

    /** 最近一次成功拉到的列表及其对应条件与时间。 */
    internal var cache by mutableStateOf<WeekCacheEntry?>(null)
        private set

    internal var submitted by mutableStateOf<WeekSubmission?>(null)
        private set

    val loadedAt: Long
        get() = cache?.loadedAt ?: 0L

    private var optionsGeneration = 0L
    private var listGeneration = 0L
    private var lastHandledReloadKey = 0

    internal fun currentQuery(): WeekQuery = WeekQuery(type.value, period.value)

    internal fun consumeReload(key: Int): Boolean {
        if (key == lastHandledReloadKey) return false
        lastHandledReloadKey = key
        return true
    }

    internal fun isCacheFreshFor(query: WeekQuery, now: Long): Boolean {
        val entry = cache ?: return false
        return entry.query == query &&
            !RefreshPolicy.isStale(entry.loadedAt, now, RefreshPolicy.ListTtlMs)
    }

    internal suspend fun loadOptionsIfNeeded(
        force: Boolean = false,
        now: () -> Long = System::currentTimeMillis,
        fetch: suspend () -> WeekOptions,
    ): Boolean {
        val currentOptions = options.value
        val stale = RefreshPolicy.isStale(optionsAt, now(), RefreshPolicy.ListTtlMs)
        if (!force && currentOptions != null && !stale) return false

        val token = ++optionsGeneration
        val showingInitialLoading = currentOptions == null
        if (showingInitialLoading) {
            loading.value = true
            error.value = null
        }
        return try {
            val week = fetch()
            if (token != optionsGeneration) return false
            options.value = week
            optionsAt = now()
            if (type.value.isBlank()) {
                type.value = week.type.firstOrNull { it.title.isNotBlank() }?.id.orEmpty()
            }
            if (period.value.isBlank()) {
                period.value = week.categories.firstOrNull()?.id.orEmpty()
            }
            if (showingInitialLoading) {
                error.value = null
                if (period.value.isBlank()) {
                    loading.value = false
                }
            }
            true
        } catch (e: CancellationException) {
            if (token == optionsGeneration && showingInitialLoading) {
                loading.value = false
            }
            throw e
        } catch (t: Throwable) {
            if (token == optionsGeneration) {
                if (options.value == null) {
                    error.value = t.userMessage()
                }
                if (showingInitialLoading) {
                    loading.value = false
                }
            }
            false
        }
    }

    internal suspend fun loadListIfNeeded(
        force: Boolean = false,
        now: () -> Long = System::currentTimeMillis,
        fetch: suspend (WeekQuery) -> List<AlbumBrief>,
    ): Boolean {
        val query = currentQuery()
        if (query.period.isBlank()) return false
        if (!force && isCacheFreshFor(query, now())) {
            val entry = cache!!
            albums.value = entry.albums
            error.value = null
            loading.value = false
            return false
        }

        val submission = WeekSubmission(++listGeneration, query)
        submitted = submission
        // 若当前展示的数据属于别的条件，立刻清空，防止失败/取消时把 A 的列表当成 B 的内容
        if (cache?.query != query) {
            albums.value = emptyList()
        }
        loading.value = true
        error.value = null

        return try {
            val list = fetch(query)
            if (submitted != submission || currentQuery() != query) return false
            val timestamp = now()
            cache = WeekCacheEntry(query = query, albums = list, loadedAt = timestamp)
            albums.value = list
            error.value = null
            true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (submitted == submission && currentQuery() == query) {
                error.value = t.userMessage()
            }
            false
        } finally {
            if (submitted == submission) {
                loading.value = false
            }
        }
    }
}

/** 推薦 tab：随机推荐列表。 */
class RecommendState {
    val albums = mutableStateOf<List<AlbumBrief>>(emptyList())
    val loading = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    var loadedAt: Long = 0L
}
