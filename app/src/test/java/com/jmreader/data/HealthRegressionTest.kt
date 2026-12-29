package com.jmreader.data

import com.jmreader.app.safeTrace
import com.jmreader.core.ScrambleParams
import com.jmreader.data.local.*
import com.jmreader.data.model.*
import com.jmreader.data.page.PageLoader
import com.jmreader.data.update.UpdateChecker
import com.jmreader.ui.reader.ReaderAccounting
import com.jmreader.ui.search.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class HealthRegressionTest {
    private fun page(n: Int, size: Int, total: String) = FavoritePage(
        list = (1..size).map { AlbumBrief(id = (n + it).toString()) }, total = total,
    )

    @Test fun shortPagesUnknownTotalsAndBudget() = runTest {
        assertEquals(40, readWatchPages(12) { page((it - 1) * 20, 20, "40") }.size)
        assertEquals(42, readWatchPages(12) {
            when (it) { 1 -> page(0, 40, "?"); 2 -> page(40, 2, "?"); else -> page(0, 0, "?") }
        }.size)
        assertEquals(12, readWatchPages(12) { page(it, 1, "100") }.size)
        assertTrue(runCatching { readWatchPages(12) { page(0, 20, "40") } }.isFailure)
    }

    @Test fun shrinkingCatalogRequiresAgreement() = runTest {
        assertEquals(2, readCompleteFavoriteCatalog(3, { page(0, 2, "2") }, { page(0, 2, "2") }).size)
        val incomplete = runCatching { readCompleteFavoriteCatalog(3, { page(0, 2, "2") }, { page(0, 1, "2") }) }
        assertTrue(incomplete.isFailure)
    }

    @Test fun boundariesUseOriginalHeightAndCoverAllRows() {
        for ((raw, decoded, first) in listOf(Triple(4000, 2000, 1900), Triple(4020, 2010, 1909),
            Triple(4060, 1015, 964), Triple(4061, 1016, 965))) {
            val strips = ScrambleParams.scaledStripPlan(raw, decoded, 20)
            assertEquals(first, strips.first().srcTop)
            val markers = IntArray(decoded) { it }
            val restored = strips.flatMap { markers.slice(it.srcTop until it.srcTop + it.height) }
            assertEquals((0 until decoded).toList(), restored.sorted())
            assertEquals(0, strips.last().srcTop)
        }
    }

    @Test fun sampledStripsNeverPickUpAnAdjacentMarker() {
        for (sample in listOf(1, 2, 4)) {
            val source = IntArray(4016 / sample) { (it * sample + sample / 2) / 251 }
            val strips = ScrambleParams.scaledStripPlan(4016, source.size, 16)
            assertEquals(16, strips.size)
            strips.forEachIndexed { i, stripe ->
                val rows = source.slice(stripe.srcTop until stripe.srcTop + stripe.height)
                assertTrue(rows.all { it == 15 - i })
            }
        }
    }

    @Test fun extensionlessOfflineGifSkipsDescrambling() = runTest {
        for (prefix in listOf("GIF87a", "GIF89a")) {
            val result = PageLoader.decodePageBytes("local://chapter/1", 100, { prefix.toByteArray() },
                { 10 to 20 }, { _, _ -> "original" }, { _, _ -> error("should skip") }, {})
            assertEquals("original", result)
        }
    }

    @Test fun stopAndDisposeOnlyRecordDeltas() {
        val accounting = ReaderAccounting()
        val rows = mutableListOf<Pair<Long,Int>>()
        for ((s,p) in listOf(4L to 1, 6L to 1, 6L to 1, 9L to 3, 9L to 3)) {
            accounting.flush(s, p) { sec, pages -> rows.add(sec to pages) }
        }
        assertEquals(listOf(6L to 1, 3L to 2), rows)
    }

    @Test fun importedCountsMatchHistoryAndCanonicalProgress() {
        val normalized = BackupManager.validateAndNormalize(BackupData(
            history = (1L..101L).map { LastRead(it, it, "x", 1, it) } + LastRead(3, 7, "latest", 2, 102),
            progress = mapOf("1" to 1, "001" to 2), bookmarks = mapOf("002" to 1),
        ))
        assertEquals(100, normalized.history.size)
        assertEquals("latest", normalized.history.first().title)
        assertEquals(mapOf("1" to 2), normalized.progress)
        assertEquals(mapOf("2" to 1), normalized.bookmarks)
    }

    @Test fun explicitlyTypedDigitsStillWorkButClipboardDoesNotSuggestCodes() {
        assertEquals(123456L, parseJmId("123456"))
        assertNull(clipboardJmId("123456"))
        assertNull(clipboardJmId("jm12345678"))
        assertNull(clipboardJmId("https://example.org/album/12345678"))
        assertEquals(12345L, clipboardJmId("JM 12345"))
    }

    @Test fun fractionalSeriesAndDuplicateIds() {
        val json = Json.parseToJsonElement("""[{"id":3,"sort":2},{"id":2,"sort":"1.5"},{"id":1,"sort":"1"},{"id":2}]""")
        assertEquals(listOf(1L,2L,3L), SeriesParser.parse(json).map { it.id })
    }

    @Test fun diagnosticsDropMessagesAndDoNotRepeatCauses() {
        val report = safeTrace(IllegalStateException("token=secret", IllegalArgumentException("private")))
        assertFalse("secret" in report || "private" in report)
        assertEquals(1, report.lines().count { it == "java.lang.IllegalArgumentException" })
    }

    @Test fun prereleaseIsNotOfferedAsStable() {
        assertFalse(UpdateChecker.isNewer("2.0.1-rc", "1.0.0"))
    }

    @Test fun cachedLibraryPagersCanAlternateAndKeepLoading() = runTest {
        val state = com.jmreader.ui.library.LibraryState()
        val owner = Any()
        state.loadFavoritesIfNeeded("A", owner, { owner }, onAuthError = {}) { i, _ ->
            page(i, 1, "4")
        }
        state.loadHistoryIfNeeded("A", owner, { owner }, onAuthError = {}) { i ->
            HistoryPage(listOf(AlbumBrief(id = "h$i")), 4)
        }
        repeat(4) { i ->
            state.tab.intValue = i % 2
            if (i % 2 == 0) state.activeFavoritesPager(owner, "")!!.loadMore()
            else state.activeHistoryPager(owner)!!.loadMore()
        }
        assertEquals(listOf("2","3","4"), state.activeFavoritesPager(owner, "")!!.items.map { it.id })
        assertEquals(listOf("h1","h2","h3"), state.activeHistoryPager(owner)!!.items.map { it.id })
    }

    @Test fun releaseTrustAndBoundedBody() = runTest {
        val info = com.jmreader.data.update.UpdateInfo("1.2.3", "",
            "https://github.com/cycle123123123/cc/releases/download/v1.2.3/jmreader.apk", 12L)
        assertTrue(UpdateChecker.validReleaseAsset(info))
        assertFalse(UpdateChecker.validReleaseAsset(info.copy(sizeBytes = Long.MAX_VALUE)))
        assertFalse(UpdateChecker.validReleaseAsset(info.copy(downloadUrl = "https://other.org/update.apk")))
        assertFalse(UpdateChecker.validUpgrade("1.2.3", "1.2.2", 48, 49))
        assertFalse(UpdateChecker.validUpgrade("1.2.3", "1.2.3", 48, 48))
        assertTrue(UpdateChecker.validUpgrade("1.2.3", "1.2.3", 48, 49))
        for (count in listOf(11, 12, 13)) {
            val output = java.io.ByteArrayOutputStream()
            val result = runCatching {
                UpdateChecker.copyUpdate(ByteArray(count).inputStream(), output, 12L) {}
            }
            assertEquals(count == 12, result.isSuccess)
            assertTrue(output.size() <= 12)
        }
    }
}
