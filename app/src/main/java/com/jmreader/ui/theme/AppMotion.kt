package com.jmreader.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween

internal val MotionEaseOut = CubicBezierEasing(0.18f, 0.72f, 0.30f, 1f)

internal fun pressMotion(pressed: Boolean) =
    if (pressed) tween<Float>(65, easing = MotionEaseOut)
    else spring(dampingRatio = 0.89f, stiffness = 630f)
