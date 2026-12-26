package com.jmreader.ui.library

import com.jmreader.data.local.BackupData
import com.jmreader.data.local.BackupManager
import com.jmreader.data.local.BlockRules
import com.jmreader.data.local.LastRead
import com.jmreader.data.local.ReadingStatsSnapshot

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest

import java.util.concurrent.Executors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsGroupExportTest {

    private fun validBackup() = BackupData(
        version = 1,
        exportedAt = 1_700_000_000_000L,
        history = listOf(LastRead(albumId = 1, cid = 2, title = "測試漫畫", page = 3, updatedAt = 100L)),
        blocks = BlockRules(keywords = listOf("關鍵詞")),
        stats = ReadingStatsSnapshot(totalSeconds = 60, totalPages = 5),
        searchHistory = listOf("海賊王"),
        progress = mapOf("2" to 3),
        bookmarks = mapOf("2" to 1),
    )

    @Test
    fun `valid export encodes on compute dispatcher, writes on io dispatcher, and stays restorable`() = runTest {
        val computeExec = Executors.newSingleThreadExecutor { r -> Thread(r, "export-compute-test") }
        val ioExec = Executors.newSingleThreadExecutor { r -> Thread(r, "export-io-test") }
        try {
            val out = ByteArrayOutputStream()
            var openThread: String? = null
            var closed = false
            val trackedOut = object : OutputStream() {
                override fun write(b: Int) = out.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                override fun close() {
                    closed = true
                    super.close()
                }
            }
            val result = exportBackup(
                collect = { validBackup() },
                openOutputStream = {
                    openThread = Thread.currentThread().name
                    trackedOut
                },
                computeDispatcher = computeExec.asCoroutineDispatcher(),
                ioDispatcher = ioExec.asCoroutineDispatcher(),
            )
            assertTrue(result.isSuccess)
            assertTrue(closed)
            assertEquals("export-io-test", openThread)
            assertEquals(validBackup(), BackupManager.decodeForRestore(out.toByteArray()))
        } finally {
            computeExec.shutdown()
            ioExec.shutdown()
        }
    }

    @Test
    fun `invalid backup fails with clear message before opening output stream`() = runTest {
        var opened = false
        val result = exportBackup(
            collect = { validBackup().copy(progress = mapOf("bad" to 1)) },
            openOutputStream = {
                opened = true
                ByteArrayOutputStream()
            },
        )
        assertTrue(result.isFailure)
        assertFalse(opened)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("閱讀進度"))
    }

    @Test
    fun `oversized encoded backup fails with clear message before opening output stream`() = runTest {
        var opened = false
        val sample = validBackup().copy(searchHistory = listOf("中".repeat(50)))
        val encodedSize = BackupManager.encodeForExport(sample).size
        val result = exportBackup(
            collect = { sample },
            openOutputStream = {
                opened = true
                ByteArrayOutputStream()
            },
            maxBytes = encodedSize - 1,
        )
        assertTrue(result.isFailure)
        assertFalse(opened)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("過大"))
    }

    @Test
    fun `null output stream and write failure report explicit errors`() = runTest {
        val nullStream = exportBackup(
            collect = { validBackup() },
            openOutputStream = { null },
        )
        assertTrue(nullStream.isFailure)
        assertEquals("無法寫入備份檔", nullStream.exceptionOrNull()?.message)

        var closed = false
        val writeFail = exportBackup(
            collect = { validBackup() },
            openOutputStream = {
                object : OutputStream() {
                    override fun write(b: Int) {
                        throw IOException("disk full")
                    }

                    override fun close() {
                        closed = true
                    }
                }
            },
        )
        assertTrue(writeFail.isFailure)
        assertTrue(closed)
        assertEquals("disk full", writeFail.exceptionOrNull()?.message)
    }

    @Test
    fun `cancellation propagates without being wrapped as failure`() = runTest {
        var opened = false
        var cancelled = false
        try {
            exportBackup(
                collect = { throw CancellationException("left screen") },
                openOutputStream = {
                    opened = true
                    ByteArrayOutputStream()
                },
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertFalse(opened)
    }
}
