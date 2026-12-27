package com.jmreader.ui.detail

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jmreader.core.runCatchingCancellable
import com.jmreader.data.model.ComicRead
import com.jmreader.data.model.PageImage
import kotlin.random.Random

/** Retains selected pages and decoded thumbnails while the detail header is off screen. */
internal class DetailPreviewState<T : Any>(val chapterId: Long) {
    var comic by mutableStateOf<ComicRead?>(null)
        private set
    var thumbs by mutableStateOf<List<Pair<PageImage, T>>>(emptyList())
        private set
    var completed by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    private var loading = false

    suspend fun load(
        read: suspend () -> ComicRead,
        thumbnail: suspend (ComicRead, PageImage) -> T,
        retry: Boolean = false,
    ) {
        if (loading || completed || (failed && !retry)) return
        loading = true
        failed = false
        try {
            val data = comic ?: runCatchingCancellable { read() }.getOrNull()
            if (data == null) {
                failed = true
                return
            }
            comic = data
            val picked = data.images.shuffled(Random(chapterId)).take(PREVIEW_COUNT).sortedBy { it.page }
            val ready = thumbs.associate { (page, image) -> page.page to image }.toMutableMap()
            for (page in picked) {
                if (page.page in ready) continue
                val image = runCatchingCancellable { thumbnail(data, page) }.getOrNull() ?: continue
                ready[page.page] = image
                thumbs = picked.mapNotNull { selected -> ready[selected.page]?.let { selected to it } }
            }
            completed = picked.isEmpty() || thumbs.isNotEmpty()
            failed = !completed
        } finally {
            loading = false
        }
    }
}
