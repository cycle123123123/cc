package com.jmreader.ui.detail

import android.graphics.Bitmap
import com.jmreader.core.TtlCache

/** Keep only completed previews, bounded by count and bitmap allocation size. */
internal class DetailPreviewCache(clock: () -> Long = System::currentTimeMillis) {
    data class Key(val albumId: Long, val chapterId: Long, val session: Any?)

    private val entries = TtlCache<Key, DetailPreviewState<Bitmap>>(2, 60_000L, clock)

    fun clear() = entries.clear()

    fun get(key: Key) = entries.get(key)

    fun put(key: Key, preview: DetailPreviewState<Bitmap>) {
        if (!preview.completed || preview.thumbs.isEmpty()) return
        val bytes = preview.thumbs.sumOf { (_, image) -> image.allocationByteCount.toLong() }
        if (bytes <= 4L * 1024 * 1024) entries.put(key, preview)
    }
}
