package com.jmreader.data.page

import kotlinx.coroutines.sync.withPermit
import android.graphics.Bitmap
import android.graphics.BitmapFactory

import com.jmreader.core.ImageDescrambler
import com.jmreader.data.JmRepository
import com.jmreader.data.model.JmException

import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
/**
 * 阅读页加载：下载目录 → 页缓存 → 网络 → 采样解码 → 分条还原。
 *
 * 从 [JmRepository] 拆出来，和「接口调用/线路选择」分开。
 *
 * 本地页由调用方以 [localPage] 注入，而不是在这里取 `DownloadRepository.of()`：
 * 下载仓库在构造时会懒取 [JmRepository]，两边互相持有会让单例初始化顺序变成隐式约束。
 */
internal class PageLoader(
    private val pageCache: PageCache,
    private val localPage: (Long, Int, String) -> File?,
    private val fetchBytes: suspend (String) -> ByteArray,
) {

    suspend fun load(
        cid: Long,
        page: Int,
        url: String,
        aid: Long,
        scrambleId: Long,
        targetWidth: Int,
        thumbnail: Boolean = false,
    ): Bitmap = withContext(Dispatchers.IO) {
        suspend fun decode(bytes: ByteArray): Bitmap = decodeSlots.withPermit {
            var originalHeight = 0
            // 乱序图直接降采样会把相邻条带的像素混在一起。先在像素预算内还原，再缩略。
            val restoreFirst = thumbnail && scrambleId > 0 && aid >= scrambleId
            val restored = decodePageBytes(
                url = url,
                targetWidth = if (restoreFirst) Int.MAX_VALUE else targetWidth,
                loadBytes = { bytes },
                readBounds = { bytes ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    originalHeight = bounds.outHeight
                    bounds.outWidth to bounds.outHeight
                },
                decodeBitmap = { bytes, sample ->
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                        ?: throw JmException.Parse(IOException("圖片解碼失敗"))
                },
                descramble = { bitmap, key ->
                    ImageDescrambler.decode(bitmap, aid, scrambleId, key, originalHeight)
                },
                recycle = { bitmap ->
                    if (!bitmap.isRecycled) bitmap.recycle()
                },
            )
            val width = targetWidth.coerceAtLeast(1)
            if (!thumbnail || restored.width <= width) return@withPermit restored
            val height = (restored.height.toDouble() * width / restored.width).roundToInt().coerceAtLeast(1)
            try {
                Bitmap.createScaledBitmap(restored, width, height, true)
            } finally {
                restored.recycle()
            }
        }
        currentCoroutineContext().ensureActive()
        val local = localPage(cid, page, url)
        if (local != null) {
            com.jmreader.core.runCatchingCancellable { decode(local.readBytes()) }
                .onSuccess { return@withContext it }
                .onFailure { if (!url.startsWith("https://") && !url.startsWith("http://")) throw it }
        }
        currentCoroutineContext().ensureActive()
        pageCache.decodeOrFetch(cid, page, {
            if (url.startsWith("local:")) throw IOException("離線檔案遺失")
            fetchBytes(url)
        }, ::decode)
    }

    internal companion object {
        // 同时限制预览、切话动画中新旧 store 及正文的解码峰值。
        private val decodeSlots = kotlinx.coroutines.sync.Semaphore(
            (Runtime.getRuntime().maxMemory() / (128L * 1024 * 1024)).coerceIn(1, 3).toInt(),
        )
        const val MAX_DECODE_PIXELS = 6_000_000L

        internal fun computeSampleSize(
            rawWidth: Int,
            rawHeight: Int,
            targetWidth: Int,
            maxDecodePixels: Long = MAX_DECODE_PIXELS,
        ): Int {
            var sample = 1
            val srcWidth = rawWidth.coerceAtLeast(1)
            val srcHeight = rawHeight.coerceAtLeast(1)
            while (true) {
                val width = srcWidth / sample
                val height = srcHeight / sample
                val withinWidth = width / 2 < targetWidth.coerceAtLeast(1)
                val withinPixels = width.toLong() * height <= maxDecodePixels
                if (withinWidth && withinPixels) break
                sample *= 2
            }
            return sample
        }

        internal suspend fun <B : Any> decodePageBytes(
            url: String,
            targetWidth: Int,
            loadBytes: suspend () -> ByteArray,
            readBounds: (ByteArray) -> Pair<Int, Int>,
            decodeBitmap: (ByteArray, Int) -> B,
            descramble: (B, String) -> B,
            recycle: (B) -> Unit,
            isActive: suspend () -> Boolean = { currentCoroutineContext().isActive },
            ensureActive: suspend () -> Unit = { currentCoroutineContext().ensureActive() },
        ): B {
            ensureActive()
            val bytes = loadBytes()

            ensureActive()
            val (rawWidth, rawHeight) = readBounds(bytes)
            ensureActive()

            val sample = computeSampleSize(rawWidth, rawHeight, targetWidth)
            val bitmap = decodeBitmap(bytes, sample)
            if (!isActive()) {
                recycle(bitmap)
                ensureActive()
            }

            val cleanUrl = url.substringBefore('?')
            val gif = bytes.size >= 6 && (String(bytes, 0, 6, Charsets.US_ASCII) in setOf("GIF87a", "GIF89a"))
            if (gif || cleanUrl.endsWith(".gif", ignoreCase = true)) {
                return bitmap
            }

            val key = cleanUrl.substringAfterLast('/').substringBeforeLast('.')
            val decoded = try {
                descramble(bitmap, key)
            } catch (throwable: Throwable) {
                recycle(bitmap)
                throw throwable
            }
            if (!isActive()) {
                recycle(decoded)
                ensureActive()
            }
            return decoded
        }
    }
}
