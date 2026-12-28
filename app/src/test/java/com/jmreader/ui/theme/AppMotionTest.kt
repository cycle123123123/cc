package com.jmreader.ui.theme

import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMotionTest {
    @Test fun quickReleaseStartsAtTheCurrentPressScale() {
        val press = TargetBasedAnimation(pressMotion(true), Float.VectorConverter, 1f, 0.98f)
        val interruptedScale = press.getValueFromNanos(28_000_000L)
        assertTrue(interruptedScale > 0.98f && interruptedScale < 1f)
        val release = TargetBasedAnimation(
            animationSpec = pressMotion(false),
            typeConverter = Float.VectorConverter,
            initialValue = interruptedScale,
            targetValue = 1f,
        )
        assertEquals(interruptedScale, release.getValueFromNanos(0), 0.001f)
        assertEquals(1f, release.getValueFromNanos(release.durationNanos), 0.001f)
    }

    @Test fun navigationEasingKeepsProgressInBoundsAndMonotonic() {
        var previous = 0f
        for (sample in 0..100) {
            val next = MotionEaseOut.transform(sample / 100f)
            assertTrue(next in previous..1f)
            previous = next
        }
        assertEquals(1f, previous, 0.001f)
    }
}
