package com.jmreader.data.local

import com.jmreader.data.model.AlbumBrief
import com.jmreader.data.model.FavoritePage
import com.jmreader.data.model.JmException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class FavoriteCoversTest {
    private fun page(total: Int, vararg ids: String) =
        FavoritePage(list = ids.map { AlbumBrief(id = it) }, total = total.toString())

    @Test fun repeatedPagesAndEarlyEmptyPagesCannotPublishAPartialCatalog() = runTest {
        try {
            readCompleteFavoriteCatalog(3, { page(3, "1") }, {
                if (it == 1) page(3, "2") else page(3)
            })
            fail("expected an incomplete catalog to fail")
        } catch (_: JmException.Parse) {
            // No replacement catalog is returned.
        }
    }

    @Test fun alternateOrderingCanCompleteTheCatalog() = runTest {
        val rows = readCompleteFavoriteCatalog(3, { page(3, "1") }, { page(3, "2", "3") })
        assertEquals(setOf("1", "2", "3"), rows.keys)
    }

    @Test fun cappedTotalsCannotCertifyAnUnknownAccountTotal() = runTest {
        val capped = FavoritePage(list = (1..1200).map { AlbumBrief(id = it.toString()) }, total = "1200")
        try {
            readCompleteFavoriteCatalog(1200, { capped }, { capped })
            fail("a capped total cannot certify completeness")
        } catch (_: JmException.Parse) {
            // The caller keeps its last verified catalog.
        }
    }

    @Test fun structuredAuthorsKeepSpacesAndMatchEachContributor() {
        val album = AlbumBrief(id = "1", name = "Synthetic title", localAuthors = listOf("Alice Smith", "Bob"))
        val index = CoverIndex(entries = mapOf("1" to album))
        assertEquals("1", index.byTitle(album.name, listOf("Alice Smith")))
        assertEquals("1", index.byTitle(album.name, listOf("Bob")))
        assertNull(index.byTitle(album.name, listOf("Alice")))
    }
}
