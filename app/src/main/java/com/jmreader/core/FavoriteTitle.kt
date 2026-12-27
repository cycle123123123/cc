package com.jmreader.core

import java.text.Normalizer

private val leadingGroup = Regex("^\\s*\\[[^]]*]")
private val trailingEdition = Regex("\\s*(?:\\[(?:中文|中國翻譯|中国翻译|漢化|汉化|DL版|Digital|Chinese|無修正|无修正)]|\\((?:中文|中國翻譯|中国翻译|DL版|Digital|Chinese)\\))\\s*$", RegexOption.IGNORE_CASE)
private val editionPrefix = Regex("^\\s*\\((?:C\\d+|同人志|Digital|DL版)\\)", RegexOption.IGNORE_CASE)
private val partMarker = Regex("(?:第\\s*[\\p{L}\\p{N}]{1,5}\\s*[話话章卷部]|(?:前|中|後|后|終|终|最終)[篇編编話话]|(?:vol|part|chapter)\\.?\\s*\\d+)", RegexOption.IGNORE_CASE)

private fun canonicalText(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()

internal fun favoriteTitle(name: String): String? {
    var title = canonicalText(name)
    val parts = partMarker.findAll(title).map { it.value.filter(Char::isLetterOrDigit) }.toList()
    do {
        val previous = title
        title = title.replaceFirst(leadingGroup, "").replaceFirst(editionPrefix, "")
            .replace(trailingEdition, "").trim()
    } while (previous != title)
    val key = title.filter(Char::isLetterOrDigit).takeIf { it.length >= 6 } ?: return null
    // Keep chapter markers even when a site puts them inside a release prefix.
    val extraParts = parts.filterNot { it in key }
    return (listOf(key) + extraParts).joinToString("|")
}

private val favoriteAuthorSeparator = Regex("[、,，;；|｜]|\\s+[/&]\\s+")

internal fun splitFavoriteAuthors(author: String): List<String> =
    author.split(favoriteAuthorSeparator).map(String::trim).filter(String::isNotEmpty)

internal fun favoriteAuthor(author: String): String =
    canonicalText(author).filter(Char::isLetterOrDigit)
