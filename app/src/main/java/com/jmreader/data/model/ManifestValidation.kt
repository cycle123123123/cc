package com.jmreader.data.model

internal sealed interface ManifestValidation {
    data class Valid(val pages: List<PageImage>, val totalPages: Int) : ManifestValidation
    data class Invalid(val error: String) : ManifestValidation
}

internal fun validateManifest(comic: ComicRead): ManifestValidation {
    if (comic.images.isEmpty()) {
        return ManifestValidation.Invalid(EMPTY_MANIFEST_ERROR)
    }
    val sorted = comic.images.sortedBy { it.page }
    val maxPage = sorted.last().page.coerceAtLeast(0)
    val expectedTotal = maxOf(comic.totalPage, maxPage)
    if (comic.totalPage < 0) {
        return ManifestValidation.Invalid(INVALID_MANIFEST_ERROR)
    }
    if (sorted.any { it.page <= 0 || it.image.isBlank() }) {
        return ManifestValidation.Invalid(INVALID_MANIFEST_ERROR)
    }
    for (i in 1 until sorted.size) {
        if (sorted[i].page == sorted[i - 1].page) {
            return ManifestValidation.Invalid(INVALID_MANIFEST_ERROR)
        }
    }
    if (expectedTotal <= 0 || sorted.size != expectedTotal || sorted.last().page != expectedTotal) {
        return ManifestValidation.Invalid(INCOMPLETE_ERROR)
    }
    return ManifestValidation.Valid(pages = sorted, totalPages = expectedTotal)
}

internal const val INCOMPLETE_ERROR = "下載檔案不完整，請重試"
internal const val EMPTY_MANIFEST_ERROR = "章節圖片清單為空，無法完成下載"
internal const val INVALID_MANIFEST_ERROR = "章節圖片清單異常，無法完成下載"
