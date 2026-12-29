package com.jmreader.ui.reader

/**
 * 单调时钟阅读时长累计器：仅在章节处于活跃、前台、无错误且已加载可读内容时计时。
 *
 * - 使用单调时钟（生产环境为 [android.os.SystemClock.elapsedRealtime]），不受系统校时/夏令时影响；
 * - 切后台、锁屏、失去窗口焦点、加载中/加载失败、空章节以及切话退出重叠期均暂停计时；
 * - 若时钟意外回退，增量钳制为 0，绝不出现负时长。
 */
internal class ReaderSessionTimer(
    private val clockMs: () -> Long,
) {
    private var accumulatedMs: Long = 0L
    private var activeSinceMs: Long? = null
    private var finished: Boolean = false

    val isRunning: Boolean get() = activeSinceMs != null

    /** 更新是否处于可读状态；在状态边界结算已流逝片段。 */
    fun setReadable(readable: Boolean) {
        if (finished) return
        val now = clockMs()
        if (readable) {
            if (activeSinceMs == null) {
                activeSinceMs = now
            }
        } else {
            flushSegment(now)
        }
    }

    /** 结束会话并返回累计整秒数（幂等：重复调用不会重复计入或抛错）。 */
    fun finishSeconds(): Long {
        if (!finished) {
            flushSegment(clockMs())
            finished = true
        }
        return accumulatedMs / 1000L
    }

    /** 当前已累计毫秒数（含进行中片段）。 */
    fun elapsedMillis(): Long {
        val start = activeSinceMs ?: return accumulatedMs
        val delta = (clockMs() - start).coerceAtLeast(0L)
        return accumulatedMs + delta
    }

    private fun flushSegment(now: Long) {
        val start = activeSinceMs ?: return
        accumulatedMs += (now - start).coerceAtLeast(0L)
        activeSinceMs = null
    }
}

internal class ReaderAccounting {
    private var seconds = 0L
    private var pages = 0
    fun flush(elapsed: Long, seen: Int, record: (Long, Int) -> Unit) {
        if (elapsed < 5 && seen <= 1 || elapsed == seconds && seen == pages) return
        record(elapsed - seconds, seen - pages)
        seconds = elapsed
        pages = seen
    }
}
