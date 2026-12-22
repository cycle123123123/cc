package com.jmreader.data.page

import android.graphics.Bitmap
import android.graphics.BitmapFactory

import com.jmreader.core.ImageDescrambler
import com.jmreader.data.JmRepository
import com.jmreader.data.model.JmException

import java.io.File
import java.io.IOException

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
    private val localPage: (Long, Int) -> File?,
    private val fetchBytes: suspend (String) -> ByteArray,
) {

    suspend fun load(
        cid: Long,
        page: Int,
        url: String,
        aid: Long,
        scrambleId: Long,
        targetWidth: Int,
    ): Bitmap = withContext(Dispatchers.IO) {
        decodePageBytes(
            url = url,
            targetWidth = targetWidth,
            loadBytes = {
                val local = localPage(cid, page)
                local?.readBytes()
                    ?: pageCache.read(cid, page)
                    ?: fetchBytes(url).also { bytes ->
                        currentCoroutineContext().ensureActive()
                        pageCache.write(cid, page, bytes)
                    }
            },
            readBounds = { bytes ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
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
                ImageDescrambler.decode(bitmap, aid, scrambleId, key)
            },
            recycle = { bitmap ->
                if (!bitmap.isRecycled) bitmap.recycle()
            },
        )
    }

    internal companion object {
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
                val withinWidth = width / 2 < targetWidth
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
            if (cleanUrl.endsWith(".gif", ignoreCase = true)) {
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
