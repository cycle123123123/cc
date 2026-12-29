package com.jmreader.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationMemoryTest {
    @Test fun recreationKeepsRootAndChapterWithoutRestartingTheChapter() {
        val memory = NavigationMemory()
        val stack = mutableListOf(Screen.Downloads, Screen.Reader(7, 8, "book", restoreProgress = false))
        memory.retain(RootTab.ME, stack)
        stack.clear()
        val motion = RootTabMotion(memory.tab)
        assertEquals(RootTab.ME, motion.settled)
        assertEquals(2f, motion.position, 0f)
        assertTrue(RootTab.ME in motion.composedTabs())
        assertEquals(listOf(Screen.Downloads, Screen.Reader(7, 8, "book")), memory.stack)
        memory.retain(RootTab.ME, listOf(Screen.Stats))
        assertEquals(listOf(Screen.Stats), memory.stack)
    }
}
