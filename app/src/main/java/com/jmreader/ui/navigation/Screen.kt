package com.jmreader.ui.navigation

import com.jmreader.ui.search.AlbumQueryState
sealed interface Screen {
    data class Search(val query: String = "", val state: AlbumQueryState = AlbumQueryState()) : Screen
    data class AuthorWorks(val name: String, val state: AlbumQueryState = AlbumQueryState()) : Screen
    data class Detail(val id: Long, val origin: androidx.compose.ui.geometry.Rect? = null) : Screen
    data class Reader(
        val aid: Long,
        val cid: Long,
        val title: String,
        val restoreProgress: Boolean = true,
    ) : Screen
    data object Downloads : Screen
    data object Blocks : Screen
    data object Stats : Screen
    data object Diagnostics : Screen
}

/** 底部三个 root tab，仅 AppRoot 使用。 */
internal enum class RootTab { HOME, DISCOVER, ME }
