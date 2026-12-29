package com.jmreader.ui.navigation

import com.jmreader.ui.search.AlbumQueryState
sealed interface Screen {
    data class Search(val query: String = "", val state: AlbumQueryState = AlbumQueryState()) : Screen
    data class AuthorWorks(val name: String, val state: AlbumQueryState = AlbumQueryState()) : Screen
    data class Detail(val id: Long, val cover: CoverLaunch? = null) : Screen
    data class Reader(
        val aid: Long,
        val cid: Long,
        val title: String,
        val restoreProgress: Boolean = true,
        val directory: com.jmreader.ui.reader.ReaderChaptersState? = null,
    ) : Screen
    data object Downloads : Screen
    data object Blocks : Screen
    data object Stats : Screen
    data object Diagnostics : Screen
}

/** 底部三个 root tab，仅 AppRoot 使用。 */
internal enum class RootTab { HOME, DISCOVER, ME }

/** 仅跨同一进程中的 Activity 重建保留路由。搜索及阅读内容不写入系统保存的 Bundle。 */
internal class NavigationMemory : androidx.lifecycle.ViewModel() {
    var tab = RootTab.HOME
        private set
    var stack: List<Screen> = emptyList()
        private set

    fun retain(current: RootTab, screens: List<Screen>) {
        tab = current
        stack = screens.map { screen ->
            when (screen) {
                is Screen.Detail -> Screen.Detail(screen.id)
                is Screen.Reader -> screen.copy(restoreProgress = true, directory = null)
                is Screen.Search -> Screen.Search(screen.state.submittedSearch?.parameters?.query ?: screen.query)
                is Screen.AuthorWorks -> Screen.AuthorWorks(screen.name)
                Screen.Stats, Screen.Blocks, Screen.Downloads, Screen.Diagnostics -> screen
            }
        }
    }
}
