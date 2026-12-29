package com.jmreader.ui.reader

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PageSaverTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeMediaStoreOps(
        private val createdUri: String? = "content://media/1",
        private val openStream: (String) -> OutputStream? = { ByteArrayOutputStream() },
        private val publishResult: Boolean = true,
    ) : MediaStoreSaveOps<String> {
        val log = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val published = mutableListOf<String>()

        override fun createPendingEntry(displayName: String): String? {
            log += "create:$displayName"
            return createdUri
        }

        override fun openOutputStream(uri: String): OutputStream? {
            log += "open:$uri"
            return openStream(uri)
        }

        override fun publishEntry(uri: String): Boolean {
            log += "publish:$uri"
            published += uri
            return publishResult
        }

        override fun deleteEntry(uri: String) {
            log += "delete:$uri"
            deleted += uri
        }
    }

    private class TrackingStream(
        private val failOnClose: Boolean = false,
        private val failOnFlush: Boolean = false,
        private val onClose: () -> Unit = {},
    ) : FilterOutputStream(ByteArrayOutputStream()) {
        var closed = false

        override fun flush() {
            if (failOnFlush) throw IOException("flush boom")
            super.flush()
        }

        override fun close() {
            closed = true
            onClose()
            if (failOnClose) throw IOException("close boom")
            super.close()
        }
    }

    @Test
    fun `media store publishes only after compress returns true and stream closes`() = runTest {
        val stream = TrackingStream(onClose = { })
        val ops = FakeMediaStoreOps(openStream = { stream })
        val result = saveViaMediaStore(
            displayName = "JM_1_p1.png",
            compress = { out ->
                out.write(byteArrayOf(1, 2, 3))
                assertTrue(ops.published.isEmpty())
                assertFalse(stream.closed)
                true
            },
            ops = ops,
        )
        assertTrue(result.isSuccess)
        assertTrue(stream.closed)
        assertEquals(listOf("content://media/1"), ops.published)
        assertTrue(ops.deleted.isEmpty())
    }

    @Test
    fun `media store cleans up entry when compress returns false`() = runTest {
        val stream = TrackingStream()
        val ops = FakeMediaStoreOps(openStream = { stream })
        val result = saveViaMediaStore("JM_1_p1.png", compress = { false }, ops = ops)

        assertTrue(result.isFailure)
        assertTrue(stream.closed)
        assertTrue(ops.published.isEmpty())
        assertEquals(listOf("content://media/1"), ops.deleted)
    }

    @Test
    fun `media store cleans up entry when openStream fails or flush or close throws`() = runTest {
        val openFailOps = FakeMediaStoreOps(openStream = { null })
        assertTrue(saveViaMediaStore("a.png", { true }, openFailOps).isFailure)
        assertTrue(openFailOps.published.isEmpty())
        assertEquals(listOf("content://media/1"), openFailOps.deleted)

        val flushFailOps = FakeMediaStoreOps(openStream = { TrackingStream(failOnFlush = true) })
        assertTrue(saveViaMediaStore("a.png", { true }, flushFailOps).isFailure)
        assertTrue(flushFailOps.published.isEmpty())
        assertEquals(listOf("content://media/1"), flushFailOps.deleted)

        val closeFailOps = FakeMediaStoreOps(openStream = { TrackingStream(failOnClose = true) })
        assertTrue(saveViaMediaStore("a.png", { true }, closeFailOps).isFailure)
        assertTrue(closeFailOps.published.isEmpty())
        assertEquals(listOf("content://media/1"), closeFailOps.deleted)
    }

    @Test
    fun `media store checks publish failure and deletes pending entry`() = runTest {
        val ops = FakeMediaStoreOps(publishResult = false)
        val result = saveViaMediaStore("JM_1_p1.png", compress = { true }, ops = ops)

        assertTrue(result.isFailure)
        assertEquals(listOf("content://media/1"), ops.published)
        assertEquals(listOf("content://media/1"), ops.deleted)
    }

    @Test
    fun `media store insert failure neither publishes nor deletes`() = runTest {
        val ops = FakeMediaStoreOps(createdUri = null)
        val result = saveViaMediaStore("JM_1_p1.png", compress = { true }, ops = ops)

        assertTrue(result.isFailure)
        assertTrue(ops.published.isEmpty())
        assertTrue(ops.deleted.isEmpty())
    }

    @Test
    fun `media store cancellation rethrows and deletes created entry without publishing`() = runTest {
        val ops = FakeMediaStoreOps()
        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            saveViaMediaStore(
                displayName = "JM_1_p1.png",
                compress = { throw CancellationException("left screen") },
                ops = ops,
            )
        }
        var cancelled = false
        try {
            deferred.await()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertTrue(ops.published.isEmpty())
        assertEquals(listOf("content://media/1"), ops.deleted)
    }

    @Test
    fun `legacy file writes temp, avoids overwriting existing file, and cleans up on failure`() = runTest {
        val dir = tmp.newFolder("gallery")
        val existing = File(dir, "JM_1_p1.png").apply { writeBytes(byteArrayOf(9, 9, 9)) }

        var createdTemp: File? = null
        val opsSuccess = object : LegacyFileSaveOps {
            override fun createTempFile(displayName: String): File =
                File.createTempFile(".tmp_", ".tmp", dir).also { createdTemp = it }

            override fun openTempOutputStream(tempFile: File): OutputStream = tempFile.outputStream()

            override fun reserveUniqueTarget(displayName: String): File =
                reserveUniqueGalleryFile(dir, displayName)

            override fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean =
                replaceReservedGalleryFile(tempFile, reservedTarget)

            override fun notifyGallery(targetFile: File): Boolean = true
        }

        val ok = saveViaLegacyFile("JM_1_p1.png", { out ->
            out.write(byteArrayOf(1, 2, 3))
            true
        }, opsSuccess)
        assertTrue(ok.isSuccess)
        assertTrue(existing.exists())
        assertEquals(listOf<Byte>(9, 9, 9), existing.readBytes().toList())
        val saved = File(dir, "JM_1_p1_1.png")
        assertTrue(saved.exists())
        assertEquals(listOf<Byte>(1, 2, 3), saved.readBytes().toList())
        assertFalse(createdTemp!!.exists())

        // Compress failure: temp deleted, existing untouched
        var failedTemp: File? = null
        val opsFail = object : LegacyFileSaveOps {
            override fun createTempFile(displayName: String): File =
                File.createTempFile(".tmp_", ".tmp", dir).also { failedTemp = it }

            override fun openTempOutputStream(tempFile: File): OutputStream = tempFile.outputStream()
            override fun reserveUniqueTarget(displayName: String): File = error("must not reserve")
            override fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean = error("must not replace")
            override fun notifyGallery(targetFile: File): Boolean = error("must not notify")
        }
        assertTrue(saveViaLegacyFile("JM_1_p1.png", { false }, opsFail).isFailure)
        assertFalse(failedTemp!!.exists())
        assertTrue(existing.exists())

        // replaceReservedTarget failure: temp and reserved target deleted, existing untouched
        var replaceFailTemp: File? = null
        val opsReplaceFail = object : LegacyFileSaveOps {
            override fun createTempFile(displayName: String): File =
                File.createTempFile(".tmp_", ".tmp", dir).also { replaceFailTemp = it }

            override fun openTempOutputStream(tempFile: File): OutputStream = tempFile.outputStream()
            override fun reserveUniqueTarget(displayName: String): File = reserveUniqueGalleryFile(dir, displayName)
            override fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean = false
            override fun notifyGallery(targetFile: File): Boolean = error("must not notify")
        }
        assertTrue(saveViaLegacyFile("JM_1_p1.png", { out -> out.write(1); true }, opsReplaceFail).isFailure)
        assertFalse(replaceFailTemp!!.exists())
        assertTrue(existing.exists())
        assertFalse(File(dir, "JM_1_p1_2.png").exists())

        // notifyGallery failure: newly created target deleted, existing untouched
        val opsNotifyFail = object : LegacyFileSaveOps {
            override fun createTempFile(displayName: String): File = File.createTempFile(".tmp_", ".tmp", dir)
            override fun openTempOutputStream(tempFile: File): OutputStream = tempFile.outputStream()
            override fun reserveUniqueTarget(displayName: String): File = reserveUniqueGalleryFile(dir, displayName)
            override fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean =
                replaceReservedGalleryFile(tempFile, reservedTarget)
            override fun notifyGallery(targetFile: File): Boolean = false
        }
        assertTrue(saveViaLegacyFile("JM_1_p1.png", { out -> out.write(1); true }, opsNotifyFail).isFailure)
        assertTrue(existing.exists())
        assertFalse(File(dir, "JM_1_p1_2.png").exists())
    }

    @Test
    fun `legacy file cancellation deletes temp and reserved target without touching existing file`() = runTest {
        val dir = tmp.newFolder("gallery_cancel")
        val existing = File(dir, "JM_1_p1.png").apply { writeBytes(byteArrayOf(7, 7)) }
        var createdTemp: File? = null
        var reserved: File? = null
        val gate = CompletableDeferred<Unit>()
        val ops = object : LegacyFileSaveOps {
            override fun createTempFile(displayName: String): File =
                File.createTempFile(".tmp_", ".tmp", dir).also { createdTemp = it }

            override fun openTempOutputStream(tempFile: File): OutputStream = tempFile.outputStream()
            override fun reserveUniqueTarget(displayName: String): File =
                reserveUniqueGalleryFile(dir, displayName).also { reserved = it }
            override fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean {
                gate.complete(Unit)
                throw CancellationException("cancelled after reserve")
            }
            override fun notifyGallery(targetFile: File): Boolean = error("must not notify")
        }
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            saveViaLegacyFile("JM_1_p1.png", { out -> out.write(1); true }, ops)
        }
        gate.await()
        var cancelled = false
        try {
            job.await()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertFalse(createdTemp!!.exists())
        assertFalse(reserved!!.exists())
        assertTrue(existing.exists())
        assertEquals(listOf<Byte>(7, 7), existing.readBytes().toList())
    }

    @Test
    fun `reserveUniqueGalleryFile stops after bounded attempts and propagates IO error immediately`() = runTest {
        val dir = tmp.newFolder("gallery_bounded")
        File(dir, "JM_1_p1.png").writeBytes(byteArrayOf(1))
        File(dir, "JM_1_p1_1.png").writeBytes(byteArrayOf(2))
        File(dir, "JM_1_p1_2.png").writeBytes(byteArrayOf(3))

        var temp: File? = null
        var attempts = 0
        val opsExhausted = object : LegacyFileSaveOps {
            override fun createTempFile(displayName: String): File =
                File.createTempFile(".tmp_", ".tmp", dir).also { temp = it }

            override fun openTempOutputStream(tempFile: File): OutputStream = tempFile.outputStream()
            override fun reserveUniqueTarget(displayName: String): File =
                reserveUniqueGalleryFile(dir, displayName, maxAttempts = 3) { candidate ->
                    attempts++
                    candidate.createNewFile()
                }
            override fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean = error("must not replace")
            override fun notifyGallery(targetFile: File): Boolean = error("must not notify")
        }
        val result = saveViaLegacyFile("JM_1_p1.png", { out -> out.write(9); true }, opsExhausted)
        assertTrue(result.isFailure)
        assertEquals(3, attempts)
        assertFalse(temp!!.exists())
        assertEquals(listOf<Byte>(1), File(dir, "JM_1_p1.png").readBytes().toList())
        assertEquals(listOf<Byte>(2), File(dir, "JM_1_p1_1.png").readBytes().toList())
        assertEquals(listOf<Byte>(3), File(dir, "JM_1_p1_2.png").readBytes().toList())

        var ioAttempts = 0
        try {
            reserveUniqueGalleryFile(dir, "JM_1_p1.png", maxAttempts = 5) {
                ioAttempts++
                throw IOException("read-only dir")
            }
            error("expected IOException")
        } catch (_: IOException) {
            assertEquals(1, ioAttempts)
        }
    }

    @Test
    fun `concurrent legacy saves reserve distinct files and never overwrite or delete each other`() = runTest {
        val dir = tmp.newFolder("gallery_concurrent")
        val count = 12
        val ready = CountDownLatch(count)
        val start = CountDownLatch(1)

        val jobs = (0 until count).map { id ->
            async(Dispatchers.IO) {
                val payload = byteArrayOf(id.toByte(), (id * 3 + 1).toByte(), (id * 7 + 2).toByte())
                val ops = object : LegacyFileSaveOps {
                    override fun createTempFile(displayName: String): File =
                        File.createTempFile(".jm_c_${id}_", ".tmp", dir)

                    override fun openTempOutputStream(tempFile: File): OutputStream = tempFile.outputStream()
                    override fun reserveUniqueTarget(displayName: String): File {
                        ready.countDown()
                        assertTrue(start.await(5, TimeUnit.SECONDS))
                        return reserveUniqueGalleryFile(dir, displayName)
                    }
                    override fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean =
                        replaceReservedGalleryFile(tempFile, reservedTarget)
                    override fun notifyGallery(targetFile: File): Boolean = true
                }
                saveViaLegacyFile("JM_9_p1.png", { out ->
                    out.write(payload)
                    true
                }, ops) to payload.toList()
            }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        val results = jobs.awaitAll()

        assertTrue(results.all { it.first.isSuccess })
        val files = dir.listFiles().orEmpty().filter { it.isFile }
        assertEquals(count, files.size)
        assertTrue(files.none { it.name.endsWith(".tmp") })
        val actualPayloads = files.map { it.readBytes().toList() }.toSet()
        val expectedPayloads = results.map { it.second }.toSet()
        assertEquals(expectedPayloads, actualPayloads)
    }

    @Test
    fun `concurrent failure deletes only its own reserved file and preserves sibling save`() = runTest {
        val dir = tmp.newFolder("gallery_concurrent_fail")
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val bothReserved = CountDownLatch(2)
        val failIndex = AtomicInteger(-1)

        val jobs = (0 until 2).map { id ->
            val payload = byteArrayOf((id + 10).toByte(), (id + 20).toByte())
            async(Dispatchers.IO) {
                var targetName: String? = null
                val ops = object : LegacyFileSaveOps {
                    override fun createTempFile(displayName: String): File =
                        File.createTempFile(".jm_cf_${id}_", ".tmp", dir)

                    override fun openTempOutputStream(tempFile: File): OutputStream = tempFile.outputStream()
                    override fun reserveUniqueTarget(displayName: String): File {
                        ready.countDown()
                        assertTrue(start.await(5, TimeUnit.SECONDS))
                        return reserveUniqueGalleryFile(dir, displayName).also {
                            targetName = it.name
                            bothReserved.countDown()
                        }
                    }
                    override fun replaceReservedTarget(tempFile: File, reservedTarget: File): Boolean {
                        assertTrue(bothReserved.await(5, TimeUnit.SECONDS))
                        return replaceReservedGalleryFile(tempFile, reservedTarget)
                    }
                    override fun notifyGallery(targetFile: File): Boolean {
                        return if (id == 0) {
                            failIndex.set(id)
                            false
                        } else {
                            true
                        }
                    }
                }
                Triple(
                    id,
                    targetName to saveViaLegacyFile("JM_7_p1.png", { out -> out.write(payload); true }, ops),
                    payload.toList(),
                )
            }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        val outcomes = jobs.awaitAll()

        val failed = outcomes.first { it.first == 0 }
        val succeeded = outcomes.first { it.first == 1 }
        assertTrue(failed.second.second.isFailure)
        assertTrue(succeeded.second.second.isSuccess)
        assertEquals(0, failIndex.get())

        val remaining = dir.listFiles().orEmpty().filter { it.isFile }
        assertEquals(1, remaining.size)
        assertFalse(remaining.first().name.endsWith(".tmp"))
        assertEquals(succeeded.third, remaining.first().readBytes().toList())
    }
}
