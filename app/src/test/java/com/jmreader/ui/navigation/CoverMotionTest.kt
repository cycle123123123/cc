package com.jmreader.ui.navigation

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Test

class CoverMotionTest {
    @Test fun coverMustStillBelongToSameSourceAndSession() {
        val owner = Any()
        val source = CoverSource("book/1", owner)
        val launch = CoverLaunch(source, Rect(1f, 1f, 2f, 2f), null)
        assertEquals(true, launch.matches("book/1", owner))
        assertEquals(false, launch.matches("book/2", owner))
        assertEquals(false, launch.matches("book/1", Any()))
        assertEquals(null, launch.returnBounds())
    }

    @Test fun coverMatchesBothFramesAndInterpolatesBothDimensions() {
        val card = Rect(130f, 340f, 240f, 510f)
        val header = Rect(30f, 120f, 201f, 348f)
        assertEquals(card, detailCoverFrame(card, header, 0f))
        assertEquals(header, detailCoverFrame(card, header, 1f))
        assertEquals(Rect(80f, 230f, 220.5f, 429f), detailCoverFrame(card, header, 0.5f))
    }

    @Test fun readerCoverTakesOverOnlyAtEndOfFlight() {
        assertEquals(0f, detailCoverReveal(0.8f), 0f)
        assertEquals(0.5f, detailCoverReveal(0.9f), 0.001f)
        assertEquals(1f, detailCoverReveal(1f), 0.001f)
    }
}
