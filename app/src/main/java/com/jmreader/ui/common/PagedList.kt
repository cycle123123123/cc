package com.jmreader.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

import com.jmreader.data.model.userMessage

import kotlinx.coroutines.CancellationException
/** 一页数据：列表 + 总数（部分接口没有总数，用 [Int.MAX_VALUE] 占位）。 */
data class PageResult<T>(val items: List<T>, val total: Int) {
    internal var onCommit: (() -> Unit)? = null
        private set

    /** 附带仅在当前请求代次仍有效时才执行的提交副作用。 */
    constructor(items: List<T>, total: Int, onCommit: (() -> Unit)?) : this(items, total) {
        this.onCommit = onCommit
    }
}

/**
 * 懒创建 PagedList 并回挂到状态类：首次进入某屏时创建，之后复用同一份列表。
 *
 * 等价于各屏原先手写的
 * `remember(keys) { state.paged ?: PagedList(...).also { state.paged = it } }`，
 * [keys] 的语义与原 `remember` 完全一致（换筛选条件/换作品时重建）。
 */
@Composable
fun <T> rememberPagedList(
    vararg keys: Any?,
    slot: () -> PagedList<T>?,
    store: (PagedList<T>) -> Unit,
    create: () -> PagedList<T>,
): PagedList<T> = remember(*keys) { slot() ?: create().also(store) }

/**
 * 手写的分页列表状态：首屏、加载更多、去重、错误保留旧数据。
 *
 * 规则与原各屏实现保持一致：
 * - `loading` 时忽略 [loadMore]，但 [refresh] 可以打断（切换筛选/下拉刷新）；
 * - 服务端重复返回已有 id 视为到底（`fresh` 为空 → `hasMore = false`）；
 * - 出错只记录 [error]，不清空 [items]。
 */
class PagedList<T>(
    private val keyOf: (T) -> String,
    private val onError: ((Throwable) -> Unit)? = null,
    private val fetch: suspend (page: Int) -> PageResult<T>,
) {

    companion object {
        /** 每个占位列表独立持有加载状态，不与其他页面共享分页进度。 */
        fun <T> empty(keyOf: (T) -> String): PagedList<T> =
            PagedList<T>(keyOf) { PageResult(emptyList(), 0) }.apply { hasMore = false }
    }

    var items by mutableStateOf<List<T>>(emptyList())
        private set

    var total by mutableIntStateOf(0)
        private set

    var loading by mutableStateOf(false)
        private set

    var error by mutableStateOf<String?>(null)
        private set

    var hasMore by mutableStateOf(true)
        private set

    var loaded by mutableStateOf(false)
        private set

    private var page = 1
    private var generation = 0L

    /** 清空（切换筛选条件时用），下一次 [refresh] 从第 1 页重新来。 */
    fun reset() {
        generation++
        items = emptyList()
        total = 0
        page = 1
        hasMore = true
        loaded = false
        error = null
        loading = false
    }

    suspend fun refresh(): Boolean {
        val token = ++generation
        loading = true
        error = null
        return try {
            val result = fetch(1)
            if (token != generation) return false
            items = result.items
            total = result.total
            page = 2
            hasMore = items.isNotEmpty() && items.size < total
            loaded = true
            result.onCommit?.invoke()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (token == generation) {
                error = t.userMessage()
                onError?.invoke(t)
            }
            false
        } finally {
            if (token == generation) {
                loading = false
            }
        }
    }

    suspend fun loadMore(): Boolean {
        if (loading || !hasMore) return false
        val token = ++generation
        val targetPage = page
        loading = true
        error = null
        return try {
            val result = fetch(targetPage)
            if (token != generation) return false
            val fresh = if (result.items.isEmpty() || items.isEmpty()) {
                result.items
            } else {
                val existingKeys = HashSet<String>((items.size / 0.75f).toInt() + 1)
                for (item in items) {
                    existingKeys.add(keyOf(item))
                }
                result.items.filter { keyOf(it) !in existingKeys }
            }
            items = items + fresh
            total = result.total
            hasMore = fresh.isNotEmpty() && items.size < total
            page = targetPage + 1
            result.onCommit?.invoke()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (token == generation) {
                error = t.userMessage()
                onError?.invoke(t)
            }
            false
        } finally {
            if (token == generation) {
                loading = false
            }
        }
    }
}
