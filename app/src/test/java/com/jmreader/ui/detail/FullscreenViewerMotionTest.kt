package com.jmreader.ui.detail

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import com.jmreader.ui.navigation.detailCoverFrame
import org.junit.Assert.assertEquals
import org.junit.Test

class FullscreenViewerMotionTest {
    @Test
    fun tallPreviewCropsWithOneScaleFromThumbnailToFullImage() {
        val image = Size(100f, 300f)
        val origin = Rect(0f, 0f, 120f, 124f)
        val fitted = fittedTargetRect(IntSize(400, 900), image.width / image.height)
        val middle = detailCoverFrame(origin, fitted, 0.5f)

        assertEquals(1.2f, viewerCropScale(image, origin), 0.0001f)
        assertEquals(2.1f, viewerCropScale(image, middle), 0.0001f)
        assertEquals(3f, viewerCropScale(image, fitted), 0.0001f)
    }

    @Test
    fun closeFlightStartsAtZoomedAndPannedImage() {
        val origin = Rect(10f, 20f, 70f, 100f)
        val fitted = fittedTargetRect(IntSize(400, 800), 1f)
        val zoomed = scaledViewerRect(fitted, 2f, Offset(50f, -30f))

        assertEquals(Rect(-150f, -30f, 650f, 770f), zoomed)
        assertEquals(zoomed, detailCoverFrame(origin, zoomed, 1f))
        assertEquals(origin, detailCoverFrame(origin, zoomed, 0f))
    }
}
