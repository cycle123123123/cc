package com.jmreader.ui.navigation

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import com.jmreader.ui.theme.MotionEaseOut

private fun <T> travel(duration: Int) = tween<T>(duration, easing = MotionEaseOut)

internal fun overlayMotion(
    initialDepth: Int,
    targetDepth: Int,
    detail: Boolean,
    rtl: Boolean,
): ContentTransform {
    val forward = targetDepth > initialDepth
    val direction = if (rtl) -1 else 1
    val duration = if (forward) 280 else 250
    return when {
        initialDepth == targetDepth ->
            fadeIn(travel(160)) togetherWith fadeOut(travel(145))

        detail && forward ->
            fadeIn(tween(240, delayMillis = 30, easing = MotionEaseOut)) togetherWith
                fadeOut(tween(DETAIL_ENTER_MS), targetAlpha = 1f)

        detail ->
            fadeIn(tween(DETAIL_RETURN_MS), initialAlpha = 1f) togetherWith
                fadeOut(tween(220, easing = MotionEaseOut))

        forward ->
            slideInHorizontally(travel(duration)) { direction * it } togetherWith
                slideOutHorizontally(travel(duration)) { -direction * it / 6 }

        else ->
            slideInHorizontally(travel(duration)) { -direction * it / 6 } togetherWith
                slideOutHorizontally(travel(duration)) { direction * it }
    }
}
