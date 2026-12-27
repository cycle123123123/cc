package com.jmreader.data.local

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupManagerTest {

    private fun sample() = BackupData(
        version = 1,
        exportedAt = 1_700_000_000_000L,
        history = listOf(
            LastRead(albumId = 101, cid = 201, title = "測試作品", page = 5, updatedAt = 1_700_000_000_000L),
        ),
        blocks = BlockRules(
            keywords = listOf("NTR"),
            authors = listOf("某人"),
            albums = listOf("999"),
        ),
        stats = ReadingStatsSnapshot(
            totalSeconds = 3600,
            totalPages = 120,
            albumIds = setOf(101L),
            days = listOf(DayStat(day = 20_000, seconds = 600, pages = 30)),
        ),
        searchHistory = listOf("海賊王", "JM123456"),
        progress = mapOf("201" to 7),
        bookmarks = mapOf("201" to 3),
    )

    @Test
    fun `restore removes duplicate block keys while keeping first occurrence order`() {
        val backup = sample().copy(
            blocks = BlockRules(
                keywords = listOf("first", "second", "first"),
                authors = listOf("author", "author"),
                albums = listOf("42", "42"),
            ),
        )
        val restored = BackupManager.decodeForRestore(BackupManager.encode(backup))
        assertEquals(listOf("first", "second"), restored.blocks.keywords)
        assertEquals(listOf("author"), restored.blocks.authors)
        assertEquals(listOf("42"), restored.blocks.albums)
    }

    @Test
    fun `json round trip keeps every field`() {
        val encoded = BackupManager.encode(sample())
        val decoded = BackupManager.decode(encoded)
        assertEquals(1, decoded.version)
        assertEquals(1, decoded.history.size)
        assertEquals(101L, decoded.history.first().albumId)
        assertEquals(listOf("NTR"), decoded.blocks.keywords)
        assertEquals(listOf("某人"), decoded.blocks.authors)
        assertEquals(3600, decoded.stats.totalSeconds)
        assertEquals(120, decoded.stats.totalPages)
        assertEquals(setOf(101L), decoded.stats.albumIds)
        assertEquals(30, decoded.stats.days.first().pages)
        assertEquals(listOf("海賊王", "JM123456"), decoded.searchHistory)
        assertEquals(7, decoded.progress["201"])
        assertEquals(3, decoded.bookmarks["201"])
    }

    @Test
    fun `unknown json keys are ignored for forward compatibility`() {
        val raw = """
            {
              "version": 1,
              "exportedAt": 1,
              "searchHistory": ["a"],
              "futureField": {"x": 1}
            }
        """.trimIndent()
        val decoded = BackupManager.decode(raw)
        assertEquals(listOf("a"), decoded.searchHistory)
        assertTrue(decoded.history.isEmpty())
    }

    @Test
    fun `backup never contains account credentials`() {
        val encoded = BackupManager.encode(sample())
        // 注意不能拿 "auth" 當關鍵字：屏蔽規則裡的 authors 是正常字段
        listOf("jwttoken", "password", "cookie", "AVS", "bearer").forEach { secret ->
            assertTrue("encoded backup should not contain $secret", !encoded.contains(secret, ignoreCase = true))
        }
    }

    @Test
    fun `restore rejects empty unrelated and partial backup files`() {
        listOf("{}", """{"title":"unrelated"}""", """{"version":1,"history":[]}""").forEach { raw ->
            assertThrows(IllegalArgumentException::class.java) { BackupManager.decodeForRestore(raw) }
        }
    }

    @Test
    fun `restore accepts complete v1 including a genuine empty backup`() {
        listOf(sample(), BackupData()).forEach { backup ->
            assertEquals(backup, BackupManager.decodeForRestore(BackupManager.encode(backup)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.decodeForRestore(BackupManager.encode(sample().copy(version = 2)))
        }
    }

    @Test
    fun `readBoundedBytes enforces actual utf8 byte limit and stops reading early`() {
        val text = "測".repeat(40) // 40 chars, 120 UTF-8 bytes
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertEquals(40, text.length)
        assertEquals(120, bytes.size)

        var bytesServed = 0
        val countingStream = object : InputStream() {
            override fun read(): Int = if (bytesServed < bytes.size) bytes[bytesServed++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (bytesServed >= bytes.size) return -1
                val count = minOf(len, 16, bytes.size - bytesServed)
                System.arraycopy(bytes, bytesServed, b, off, count)
                bytesServed += count
                return count
            }
        }

        // Limit by actual bytes (100 < 120), even though char length (40) is far below 100
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.readBoundedBytes(countingStream, maxBytes = 100)
        }
        assertTrue(bytesServed < bytes.size)

        assertEquals(text, String(BackupManager.readBoundedBytes(ByteArrayInputStream(bytes), maxBytes = 120), Charsets.UTF_8))
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.decodeForRestore(bytes, maxBytes = 100)
        }
    }

    @Test
    fun `decodeForRestore rejects invalid utf8 and malformed field types or values`() {
        val badUtf8 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x7B)
        assertThrows(IllegalArgumentException::class.java) { BackupManager.decodeForRestore(badUtf8) }

        val badInputs = listOf(
            // Wrong types
            """{"version":"1","exportedAt":0,"history":[],"blocks":{},"stats":{},"searchHistory":[],"progress":{},"bookmarks":{}}""",
            """{"version":1,"exportedAt":0,"history":{},"blocks":{},"stats":{},"searchHistory":[],"progress":{},"bookmarks":{}}""",
            """{"version":1,"exportedAt":0,"history":[],"blocks":{"hideFavoritedAlbums":"true"},"stats":{},"searchHistory":[],"progress":{},"bookmarks":{}}""",
            """{"version":1,"exportedAt":0,"history":[],"blocks":{},"stats":{},"searchHistory":[],"progress":{"10":"2"},"bookmarks":{}}""",
            // Invalid values
            BackupManager.encode(sample().copy(exportedAt = -1L)),
            BackupManager.encode(sample().copy(history = listOf(LastRead(albumId = 0, cid = 2, title = "x", page = 0)))),
            BackupManager.encode(sample().copy(history = listOf(LastRead(albumId = 1, cid = 2, title = "x", page = -1)))),
            BackupManager.encode(sample().copy(stats = ReadingStatsSnapshot(totalSeconds = -5))),
            BackupManager.encode(sample().copy(stats = ReadingStatsSnapshot(days = listOf(DayStat(1, seconds = -1, pages = 1))))),
            BackupManager.encode(sample().copy(progress = mapOf("abc" to 1))),
            BackupManager.encode(sample().copy(progress = mapOf("0" to 1))),
            BackupManager.encode(sample().copy(progress = mapOf("10" to -3))),
            BackupManager.encode(sample().copy(bookmarks = mapOf("-5" to 1))),
        )
        badInputs.forEach { raw ->
            assertThrows("expected rejection for: $raw", IllegalArgumentException::class.java) {
                BackupManager.decodeForRestore(raw)
            }
        }
    }

    @Test
    fun `legacy backup keeps manual block rules and strips account favorite snapshots`() {
        val legacyRaw = """
            {
              "version": 1,
              "exportedAt": 1000,
              "history": [{"albumId": 1, "cid": 2, "title": "legacy", "page": 3}],
              "blocks": {
                "keywords": ["NTR"],
                "authors": ["bad"],
                "albums": ["99"],
                "favoritedAlbums": ["acc-1"],
                "favoritedAuthors": ["acc-author"],
                "syncedAt": 123456
              },
              "stats": {"totalSeconds": 10, "totalPages": 2},
              "searchHistory": ["tag"],
              "progress": {"2": 3},
              "bookmarks": {"2": 1},
              "unknownFuture": true
            }
        """.trimIndent()
        val withBom = ("\uFEFF" + legacyRaw).toByteArray(Charsets.UTF_8)
        val decoded = BackupManager.decodeForRestore(withBom)

        assertEquals(listOf("NTR"), decoded.blocks.keywords)
        assertEquals(listOf("bad"), decoded.blocks.authors)
        assertEquals(listOf("99"), decoded.blocks.albums)
        assertTrue(decoded.blocks.favoritedAlbums.isEmpty())
        assertTrue(decoded.blocks.favoritedAuthors.isEmpty())
        assertEquals(0L, decoded.blocks.syncedAt)
    }

    @Test
    fun `applyWithStatus validates before mutating any store and reports queued honestly`() {
        val calls = mutableListOf<String>()
        val targets = object : BackupRestoreTargets {
            override fun restoreHistory(items: List<LastRead>) { calls += "history" }
            override fun restoreBlocks(rules: BlockRules) { calls += "blocks" }
            override fun restoreStats(snapshot: ReadingStatsSnapshot) { calls += "stats" }
            override fun restoreSearchHistory(items: List<String>) { calls += "search" }
            override fun restoreProgress(progress: Map<String, Int>, bookmarks: Map<String, Int>) { calls += "progress" }
        }

        // Invalid backup must not mutate ANY store
        val invalid = BackupManager.applyWithStatus(sample().copy(progress = mapOf("bad" to 1)), targets)
        assertTrue(invalid is BackupRestoreOutcome.Failed)
        assertFalse((invalid as BackupRestoreOutcome.Failed).partiallyApplied)
        assertTrue(calls.isEmpty())

        // Valid backup applies & explicitly reports queued (not persisted!)
        val valid = BackupManager.applyWithStatus(sample(), targets)
        assertTrue(valid is BackupRestoreOutcome.Queued)
        val queued = valid as BackupRestoreOutcome.Queued
        assertEquals(3, queued.appliedCount)
        assertEquals(3, queued.manualBlockRulesCount)
        assertTrue(queued.message().contains("排隊"))
        assertEquals(listOf("history", "blocks", "stats", "search", "progress"), calls)

        // Mid-apply failure marks partiallyApplied = true
        val failingTargets = object : BackupRestoreTargets {
            override fun restoreHistory(items: List<LastRead>) { }
            override fun restoreBlocks(rules: BlockRules) { throw IOException("prefs error") }
            override fun restoreStats(snapshot: ReadingStatsSnapshot) { }
            override fun restoreSearchHistory(items: List<String>) { }
            override fun restoreProgress(progress: Map<String, Int>, bookmarks: Map<String, Int>) { }
        }
        val midFail = BackupManager.applyWithStatus(sample(), failingTargets)
        assertTrue(midFail is BackupRestoreOutcome.Failed)
        assertTrue((midFail as BackupRestoreOutcome.Failed).partiallyApplied)
    }

    @Test
    fun `encodeForExport validates fields, strips favorite snapshots, and round trips with decodeForRestore`() {
        val withLegacyFavorites = sample().copy(
            blocks = sample().blocks.copy(
                favoritedAlbums = listOf("acc-album"),
                favoritedAuthors = listOf("acc-author"),
                syncedAt = 999L,
            ),
        )
        val bytes = BackupManager.encodeForExport(withLegacyFavorites)
        val restored = BackupManager.decodeForRestore(bytes)
        assertEquals(listOf("NTR"), restored.blocks.keywords)
        assertEquals(listOf("某人"), restored.blocks.authors)
        assertEquals(listOf("999"), restored.blocks.albums)
        assertTrue(restored.blocks.favoritedAlbums.isEmpty())
        assertTrue(restored.blocks.favoritedAuthors.isEmpty())
        assertEquals(0L, restored.blocks.syncedAt)
        assertEquals(sample(), restored)

        // Genuine empty v1 backup remains valid
        val emptyBytes = BackupManager.encodeForExport(BackupData())
        assertEquals(BackupData(), BackupManager.decodeForRestore(emptyBytes))

        val invalidSamples = listOf(
            sample().copy(version = 2),
            sample().copy(exportedAt = -1L),
            sample().copy(history = listOf(LastRead(albumId = 0, cid = 2, title = "x", page = 0))),
            sample().copy(history = listOf(LastRead(albumId = 1, cid = 2, title = "x", page = -1))),
            sample().copy(stats = ReadingStatsSnapshot(totalSeconds = -1L)),
            sample().copy(progress = mapOf("abc" to 1)),
            sample().copy(progress = mapOf("1" to -2)),
            sample().copy(bookmarks = mapOf("0" to 1)),
        )
        invalidSamples.forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) {
                BackupManager.encodeForExport(bad)
            }
        }
    }

    @Test
    fun `encodeForExport enforces encoded utf8 byte limit`() {
        val cjkSample = sample().copy(searchHistory = listOf("測".repeat(50)))
        val fullBytes = BackupManager.encodeForExport(cjkSample)
        // Limit equal to exact encoded byte size succeeds
        assertEquals(fullBytes.size, BackupManager.encodeForExport(cjkSample, maxBytes = fullBytes.size).size)
        // One byte below encoded UTF-8 byte size fails
        val err = assertThrows(IllegalArgumentException::class.java) {
            BackupManager.encodeForExport(cjkSample, maxBytes = fullBytes.size - 1)
        }
        assertTrue(err.message.orEmpty().contains("過大"))
        assertThrows(IllegalArgumentException::class.java) {
            BackupManager.encodeForExport(cjkSample, maxBytes = 0)
        }
    }
}
