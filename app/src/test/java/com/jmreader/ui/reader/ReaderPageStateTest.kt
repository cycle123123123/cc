package com.jmreader.ui.reader

import com.jmreader.data.model.ChapterEntry

import java.io.IOException

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ReaderPageStateTest {

    @Test
    fun `external entry restores saved progress only after alignment`() {
        val state = ReaderPageState(
            cid = 101L,
            restoreProgress = true,
            savedPage = 7,
            initialMode = ReaderMode.VERTICAL,
        )

        assertEquals(7, state.initialSeedPage)
        assertFalse(state.canPersistProgress(101L))
        assertNull(state.onScrolledTo(0))

        state.onDataLoaded(20)
        val pending = state.pendingAlignment
        assertNotNull(pending)
        assertEquals(7, pending!!.targetPage)
        assertEquals(7, state.currentPage)
        // 未完成容器滚动对齐前禁止写进度，防止写入过渡页码 0
        assertFalse(state.canPersistProgress(101L))
        assertNull(state.onScrolledTo(0))

        assertTrue(state.confirmAligned(pending.token))
        assertNull(state.pendingAlignment)
        assertTrue(state.canPersistProgress(101L))
        assertEquals(7, state.onScrolledTo(7))
        assertEquals(12, state.onScrolledTo(12))
        assertEquals(12, state.currentPage)
    }

    @Test
    fun `in-reader chapter switch starts from page 0 even when target has saved progress`() {
        val state = ReaderPageState(
            cid = 202L,
            restoreProgress = false,
            savedPage = 18,
            initialMode = ReaderMode.HORIZONTAL,
        )

        assertEquals(0, state.initialSeedPage)
        assertFalse(state.canPersistProgress(202L))

        state.onDataLoaded(30)
        val pending = state.pendingAlignment!!
        assertEquals(0, pending.targetPage)
        assertEquals(0, state.currentPage)
        assertFalse(state.canPersistProgress(202L))

        assertTrue(state.confirmAligned(pending.token))
        assertTrue(state.canPersistProgress(202L))
        assertEquals(0, state.onScrolledTo(0))
    }

    @Test
    fun `out-of-range saved page is clamped before persisting`() {
        val state = ReaderPageState(
            cid = 303L,
            restoreProgress = true,
            savedPage = 99,
            initialMode = ReaderMode.VERTICAL,
        )

        state.onDataLoaded(12)
        val pending = state.pendingAlignment!!
        assertEquals(11, pending.targetPage)
        assertEquals(11, state.currentPage)
        assertNull(state.onScrolledTo(99))

        assertTrue(state.confirmAligned(pending.token))
        assertEquals(11, state.onScrolledTo(99))
        assertEquals(11, state.currentPage)
    }

    @Test
    fun `empty page list disables persistence and avoids writing 0`() {
        val state = ReaderPageState(
            cid = 404L,
            restoreProgress = true,
            savedPage = 10,
            initialMode = ReaderMode.VERTICAL,
        )

        state.onDataLoaded(0)
        assertNull(state.pendingAlignment)
        assertEquals(0, state.currentPage)
        assertFalse(state.hasInitializedChapter)
        assertFalse(state.canPersistProgress(404L))
        assertNull(state.onScrolledTo(0))
    }

    @Test
    fun `local metadata refresh to online preserves current page and handles shrink or empty`() {
        val state = ReaderPageState(
            cid = 505L,
            restoreProgress = true,
            savedPage = 4,
            initialMode = ReaderMode.HORIZONTAL,
        )

        state.onDataLoaded(20)
        state.confirmAligned(state.pendingAlignment!!.token)
        assertEquals(14, state.onScrolledTo(14))

        // 线上数据到达（页数充足）：保留用户当前页 14，不回退到 0 或 4
        state.onDataLoaded(20)
        assertNull(state.pendingAlignment)
        assertTrue(state.canPersistProgress(505L))
        assertEquals(14, state.currentPage)

        // 线上数据页数变少：夹紧到最后一页 7，对齐就绪后才允许写入
        state.onDataLoaded(8)
        val shrinkAlign = state.pendingAlignment!!
        assertEquals(7, shrinkAlign.targetPage)
        assertEquals(7, state.currentPage)
        assertFalse(state.canPersistProgress(505L))
        assertTrue(state.confirmAligned(shrinkAlign.token))
        assertTrue(state.canPersistProgress(505L))
        assertEquals(7, state.onScrolledTo(7))

        // 线上意外返回空列表：关闭写入，避免覆盖旧进度
        state.onDataLoaded(0)
        assertFalse(state.canPersistProgress(505L))
        assertNull(state.onScrolledTo(0))
    }

    @Test
    fun `rapid mode toggle preserves page and rejects stale alignment and transitional scroll`() {
        val state = ReaderPageState(
            cid = 606L,
            restoreProgress = true,
            savedPage = 2,
            initialMode = ReaderMode.VERTICAL,
        )

        state.onDataLoaded(30)
        state.confirmAligned(state.pendingAlignment!!.token)
        assertEquals(15, state.onScrolledTo(15))

        // 第一次切横向
        assertEquals(ReaderMode.HORIZONTAL, state.toggleMode())
        val firstToken = state.pendingAlignment!!.token
        assertEquals(15, state.currentPage)
        assertFalse(state.canPersistProgress(606L))
        assertNull(state.onScrolledTo(2))

        // 尚未对齐完成前再次快速切回纵向
        assertEquals(ReaderMode.VERTICAL, state.toggleMode())
        val secondToken = state.pendingAlignment!!.token
        assertEquals(15, state.currentPage)
        assertFalse(state.confirmAligned(firstToken))
        assertFalse(state.canPersistProgress(606L))

        // 只有最新对齐确认才会恢复可写
        assertTrue(state.confirmAligned(secondToken))
        assertTrue(state.canPersistProgress(606L))
        assertEquals(15, state.onScrolledTo(15))
    }

    @Test
    fun `mismatched cid cannot persist progress`() {
        val state = ReaderPageState(
            cid = 707L,
            restoreProgress = true,
            savedPage = 3,
            initialMode = ReaderMode.VERTICAL,
        )
        state.onDataLoaded(10)
        state.confirmAligned(state.pendingAlignment!!.token)

        assertFalse(state.canPersistProgress(999L))
        assertNull(state.onScrolledTo(5, activeCid = 999L))
        assertEquals(3, state.currentPage)
    }

    @Test
    fun `nextChapterToPrefetch stays stable across last three pages and respects boundaries`() {
        val chapters = listOf(
            ChapterEntry(id = 1L, sort = 1, title = "Ch 1"),
            ChapterEntry(id = 2L, sort = 2, title = "Ch 2"),
            ChapterEntry(id = 3L, sort = 3, title = "Ch 3"),
        )

        // 窗口外不触发
        assertNull(nextChapterToPrefetch(cid = 1L, pageCount = 10, currentIndex = 6, chapters = chapters))
        // 末三页内 key 稳定不变（7, 8, 9）
        assertEquals(2L, nextChapterToPrefetch(cid = 1L, pageCount = 10, currentIndex = 7, chapters = chapters))
        assertEquals(2L, nextChapterToPrefetch(cid = 1L, pageCount = 10, currentIndex = 8, chapters = chapters))
        assertEquals(2L, nextChapterToPrefetch(cid = 1L, pageCount = 10, currentIndex = 9, chapters = chapters))
        // 最后一话无下一话
        assertNull(nextChapterToPrefetch(cid = 3L, pageCount = 10, currentIndex = 9, chapters = chapters))
        // 空正文不触发
        assertNull(nextChapterToPrefetch(cid = 1L, pageCount = 0, currentIndex = 0, chapters = chapters))
        // 当前话不在目录中时不得误取第一话
        assertNull(nextChapterToPrefetch(cid = 999L, pageCount = 10, currentIndex = 9, chapters = chapters))
        // 目录迟到：从空变为有内容后立即产生候选 nextCid
        assertNull(nextChapterToPrefetch(cid = 1L, pageCount = 10, currentIndex = 9, chapters = emptyList()))
        assertEquals(2L, nextChapterToPrefetch(cid = 1L, pageCount = 10, currentIndex = 9, chapters = chapters))
        // 切换到新章节后按新章节计算下一话
        assertEquals(3L, nextChapterToPrefetch(cid = 2L, pageCount = 10, currentIndex = 7, chapters = chapters))
    }

    @Test
    fun `runChapterPrefetch marks done only after completion and retries after cancellation or error`() = runBlocking {
        val prefetched = mutableSetOf<Long>()
        val started = CompletableDeferred<Unit>()
        var attempts = 0

        // 离开窗口取消：异常继续传播且不得标记为已完成
        val firstJob = launch {
            runChapterPrefetch(2L, prefetched) {
                attempts++
                started.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        started.await()
        firstJob.cancel()
        firstJob.join()
        assertTrue(firstJob.isCancelled)
        assertEquals(1, attempts)
        assertFalse(2L in prefetched)

        // 显式取消异常同样传播且不标记
        try {
            runChapterPrefetch(2L, prefetched) {
                attempts++
                throw CancellationException("left window")
            }
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(2, attempts)
        assertFalse(2L in prefetched)

        // 非取消异常也不标记，允许后续重试
        runChapterPrefetch(2L, prefetched) {
            attempts++
            throw IOException("transient failure")
        }
        assertEquals(3, attempts)
        assertFalse(2L in prefetched)

        // 回到窗口重试并成功完成后才标记
        runChapterPrefetch(2L, prefetched) {
            attempts++
        }
        assertEquals(4, attempts)
        assertTrue(2L in prefetched)

        // 完成后再次进入窗口不会重复预取
        runChapterPrefetch(2L, prefetched) {
            attempts++
        }
        assertEquals(4, attempts)
    }

    @Test
    fun `controller leave captures same-frame index freezes inertia and flushes once`() {
        val state = ReaderPageState(
            cid = 101L,
            restoreProgress = true,
            savedPage = 4,
            initialMode = ReaderMode.VERTICAL,
        )
        state.onDataLoaded(20)
        state.confirmAligned(state.pendingAlignment!!.token)

        var liveIndex = 4
        val saved = mutableListOf<Int>()
        var flushes = 0
        val controller = ReaderProgressController(
            pageState = state,
            cid = 101L,
            currentIndex = { liveIndex },
            saveProgress = { saved.add(it) },
            flush = { flushes++ },
        )

        // 先通过 snapshotFlow 记录到第 4 页
        assertEquals(4, controller.onObservedIndex(4, isActive = true))
        // 同帧滚到第 12 页，snapshotFlow 尚未回调即触发返回（系统返回或顶栏返回）
        liveIndex = 12
        assertEquals(12, controller.captureAndFlushOnLeave())
        assertTrue(controller.leaving)
        assertEquals(listOf(4, 12), saved)
        assertEquals(1, flushes)

        // 退出动画期间产生惯性页 15 与 ON_STOP，必须全部被冻结拦截
        liveIndex = 15
        assertNull(controller.onObservedIndex(15, isActive = false))
        assertNull(controller.onObservedIndex(15, isActive = true))
        assertNull(controller.captureAndFlushOnStop(isActive = true))
        assertNull(controller.captureAndFlushOnStop(isActive = false))
        assertNull(controller.captureAndFlushOnLeave())
        assertEquals(listOf(4, 12), saved)
        assertEquals(2, flushes)
    }

    @Test
    fun `controller ON_STOP captures same-frame page and flushes without freezing reader`() {
        val state = ReaderPageState(
            cid = 202L,
            restoreProgress = true,
            savedPage = 2,
            initialMode = ReaderMode.HORIZONTAL,
        )
        state.onDataLoaded(20)
        state.confirmAligned(state.pendingAlignment!!.token)

        var liveIndex = 2
        val saved = mutableListOf<Int>()
        var flushes = 0
        val controller = ReaderProgressController(
            pageState = state,
            cid = 202L,
            currentIndex = { liveIndex },
            saveProgress = { saved.add(it) },
            flush = { flushes++ },
        )

        // 同帧翻到第 9 页后立刻进后台（snapshotFlow 尚未回调）
        liveIndex = 9
        assertEquals(9, controller.captureAndFlushOnStop(isActive = true))
        assertFalse(controller.leaving)
        assertEquals(listOf(9), saved)
        assertEquals(1, flushes)

        // 随后 snapshotFlow 迟到送达相同的第 9 页，不重复写入/不重进防抖
        assertNull(controller.onObservedIndex(9, isActive = true))
        assertEquals(listOf(9), saved)

        // 回到前台后仍可继续翻页更新进度
        liveIndex = 10
        assertEquals(10, controller.onObservedIndex(10, isActive = true))
        assertEquals(listOf(9, 10), saved)
    }

    @Test
    fun `controller captures initial aligned page 0 on ON_STOP and ignores unaligned or inactive stop`() {
        val state = ReaderPageState(
            cid = 303L,
            restoreProgress = false,
            savedPage = 18,
            initialMode = ReaderMode.VERTICAL,
        )
        var liveIndex = 18
        val saved = mutableListOf<Int>()
        var flushes = 0
        val controller = ReaderProgressController(
            pageState = state,
            cid = 303L,
            currentIndex = { liveIndex },
            saveProgress = { saved.add(it) },
            flush = { flushes++ },
        )

        // 尚未对齐完成前 ON_STOP 不得写入过渡位置，但仍会 flush
        state.onDataLoaded(25)
        assertNull(controller.captureAndFlushOnStop(isActive = true))
        assertTrue(saved.isEmpty())
        assertEquals(1, flushes)

        // 对齐到第 0 页后、snapshotFlow 首发射前 ON_STOP，必须补采第 0 页
        liveIndex = 0
        state.confirmAligned(state.pendingAlignment!!.token)
        assertEquals(0, controller.captureAndFlushOnStop(isActive = true))
        assertEquals(listOf(0), saved)
        assertEquals(2, flushes)

        // 退出中的非交互 reader 忽略 ON_STOP，不补采也不 flush
        liveIndex = 5
        assertNull(controller.captureAndFlushOnStop(isActive = false))
        assertEquals(listOf(0), saved)
        assertEquals(2, flushes)
    }
}
