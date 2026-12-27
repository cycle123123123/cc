package com.jmreader.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FavoriteTitleTest {
    @Test fun editionLabelsAreIgnored() {
        assertEquals(
            favoriteTitle("[譯者][作者] 憧れの友ママとマッチングした件 [中國翻譯]"),
            favoriteTitle("[作者] 憧れの友ママとマッチングした件 [DL版]"),
        )
    }

    @Test fun chapterAndPartStillDistinguishEntries() {
        assertNotEquals(favoriteTitle("共有標題作品 第一話"), favoriteTitle("共有標題作品 第二話"))
        assertNotEquals(favoriteTitle("[後篇] 共有標題作品名字"), favoriteTitle("[前篇] 共有標題作品名字"))
        assertNotEquals(favoriteTitle("Long Series 1"), favoriteTitle("Long Series 2"))
        assertNull(favoriteTitle("作品"))
    }
}
