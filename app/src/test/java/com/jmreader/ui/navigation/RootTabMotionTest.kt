package com.jmreader.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RootTabMotionTest {
    @Test fun holdingTheDockMovesOnlyTheLensUntilRelease() {
        val motion = RootTabMotion()
        motion.beginDrag()
        motion.dragBy(0.72f)
        assertEquals(RootTab.DISCOVER, motion.highlighted)
        assertEquals(0.72f, motion.position, 0.001f)
        assertNull(motion.fade)
        assertFalse(motion.showLayer(RootTab.DISCOVER))
        assertEquals(1f, motion.layerAlpha(RootTab.HOME), 0f)

        motion.endDrag(cancelled = false)
        val fade = requireNotNull(motion.fade)
        assertEquals(RootTab.DISCOVER, fade.target)
        motion.advanceFade(fade, 0.5f)
        assertEquals(0.5f, motion.weight(RootTab.HOME), 0.001f)
        assertEquals(0.5f, motion.layerAlpha(RootTab.DISCOVER), 0.001f)
        assertEquals(1f, motion.layerAlpha(RootTab.HOME), 0f)
        motion.completeFade(fade)
        assertEquals(RootTab.DISCOVER, motion.settled)
        assertTrue(RootTab.HOME in motion.composedTabs())
        assertFalse(motion.showLayer(RootTab.HOME))
    }

    @Test fun directCrossFadeSkipsMiddleAndRetargetingStartsFromVisibleBlend() {
        val motion = RootTabMotion()
        motion.select(RootTab.ME)
        val outbound = requireNotNull(motion.fade)
        motion.advanceFade(outbound, 0.35f)
        assertFalse(RootTab.DISCOVER in motion.composedTabs())
        motion.select(RootTab.HOME)
        val reverse = requireNotNull(motion.fade)
        assertEquals(0.35f, motion.weight(RootTab.ME), 0.001f)
        motion.completeFade(outbound)
        assertEquals(reverse, motion.fade)
        motion.advanceFade(reverse, 0.5f)
        assertEquals(0.175f, motion.weight(RootTab.ME), 0.001f)
        motion.completeFade(reverse)
        assertEquals(RootTab.HOME, motion.settled)
    }

    @Test fun cancellingDragReturnsLensWithoutChangingPage() {
        val motion = RootTabMotion()
        motion.beginDrag()
        motion.dragBy(1.4f)
        motion.endDrag(cancelled = true)
        val lens = requireNotNull(motion.lens)
        assertEquals(RootTab.HOME, lens.target)
        assertNull(motion.fade)
        motion.completeLens(lens)
        assertEquals(0f, motion.position, 0f)
    }

    @Test fun flingCanCommitNextPageAndOldLensFramesCannotOverwriteNewDrag() {
        val motion = RootTabMotion()
        motion.beginDrag()
        motion.dragBy(0.28f)
        motion.endDrag(cancelled = false, velocityTabsPerSecond = 3f)
        assertEquals(RootTab.DISCOVER, motion.fade?.target)
        val lens = requireNotNull(motion.lens)
        motion.advanceLens(lens, 0.4f)
        val beforeDrag = motion.position
        motion.beginDrag()
        motion.completeLens(lens)
        assertEquals(beforeDrag, motion.position, 0f)
        assertEquals(RootTab.DISCOVER, motion.fade?.target)
    }
}
