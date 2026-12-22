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
import com.jmreader.ui.common.PageResult
import com.jmreader.ui.common.PagedList
import com.jmreader.ui.common.RefreshPolicy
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

    /** 上一次真正发起列表请求的 type|period|reloadKey。 */
    var lastRequestKey: String = ""

    var loadedAt: Long = 0L
}

/** 推薦 tab：随机推荐列表。 */
class RecommendState {
    val albums = mutableStateOf<List<AlbumBrief>>(emptyList())
    val loading = mutableStateOf(true)
    val error = mutableStateOf<String?>(null)
    var loadedAt: Long = 0L
}
