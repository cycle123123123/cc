package com.jmreader.ui.search

import com.jmreader.data.model.AlbumBrief
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthorFavoritesTest {
    @Test fun matchesExactAuthorAndSharedCreditsInFavoriteOrder() {
        val favorites = listOf(
            AlbumBrief(id = "7", author = "共同作者、Ａｕｔｈｏｒ"),
            AlbumBrief(id = "8", author = "Author Extra"),
            AlbumBrief(id = "9", author = " author "),
            AlbumBrief(id = "10", author = ""),
        )
        assertEquals(listOf("7", "9"), favoritesByAuthor(favorites, "Author").map { it.id })
        assertEquals(emptyList<AlbumBrief>(), favoritesByAuthor(favorites, ""))
    }

    @Test fun matchesWholeAuthorNameThatContainsASeparator() {
        val favorites = listOf(AlbumBrief(id = "7", author = "A / B"))
        assertEquals(favorites, favoritesByAuthor(favorites, "A / B"))
    }
}
