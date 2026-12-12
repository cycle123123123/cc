package com.jmreader.data.download

import com.jmreader.data.model.ComicRead
import com.jmreader.data.model.PageImage

import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `old response after pause cannot write or remove resumed download`() = runTest {
        val requests = mutableListOf<Continuation<ByteArray>>()
        val repo = DownloadRepository(tmp.root, backgroundScope, ::comic) {
            suspendCoroutine { requests += it }
        }

        assertTrue(repo.enqueue(1, 1, "chapter"))
        runCurrent()
        repo.pause(1)
        repo.resume(1)
        runCurrent()

        requests[0].resume(byteArrayOf(1))
        runCurrent()
        assertNull(repo.pageFile(1, 1))
        assertTrue(repo.get(1)?.isRunning == true)
        assertFalse(repo.enqueue(1, 1, "chapter"))

        requests[1].resume(byteArrayOf(2))
        runCurrent()
        assertArrayEquals(byteArrayOf(2), repo.pageFile(1, 1)?.readBytes())
        assertTrue(repo.get(1)?.isDone == true)
    }

    @Test
    fun `deleting blocks late writes without removing another download`() = runTest {
        val requests = mutableMapOf<String, Continuation<ByteArray>>()
        val repo = DownloadRepository(tmp.root, backgroundScope, ::comic) { url ->
            suspendCoroutine { requests[url] = it }
        }

        repo.enqueue(1, 1, "first")
        repo.enqueue(2, 1, "second")
        runCurrent()
        repo.delete(1)
        requests.getValue("1.jpg").resume(byteArrayOf(1))
        requests.getValue("2.jpg").resume(byteArrayOf(2))
        runCurrent()

        assertFalse(tmp.root.resolve("1").exists())
        assertNull(repo.get(1))
        assertTrue(repo.get(2)?.isDone == true)
    }

    private fun comic(cid: Long) = ComicRead(
        id = cid,
        totalPage = 1,
        images = listOf(PageImage(1, "$cid.jpg")),
    )
}
