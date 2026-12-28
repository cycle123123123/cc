package com.jmreader.ui.detail

import android.graphics.Bitmap
import android.os.Build
import android.view.WindowManager
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.jmreader.ui.navigation.detailCoverFrame
import com.jmreader.ui.theme.IosFillGray
import kotlin.math.roundToInt

internal const val VIEWER_OPEN_MS = 320
internal const val VIEWER_CLOSE_MS = 260
internal val ViewerOpenEasing = CubicBezierEasing(0.20f, 0.90f, 0.25f, 1f)
internal val ViewerCloseEasing = CubicBezierEasing(0.32f, 0f, 0.20f, 1f)

internal fun fittedTargetRect(container: IntSize, aspectRatio: Float): Rect {
    val w = container.width.toFloat()
    val h = container.height.toFloat()
    if (w <= 0f || h <= 0f) return Rect.Zero
    val safeAspect = if (aspectRatio.isFinite() && aspectRatio > 0f) aspectRatio else 0.75f
    val containerAspect = w / h
    val targetW: Float
    val targetH: Float
    if (safeAspect > containerAspect) {
        targetW = w
        targetH = w / safeAspect
    } else {
        targetH = h
        targetW = h * safeAspect
    }
    val left = (w - targetW) / 2f
    val top = (h - targetH) / 2f
    return Rect(left, top, left + targetW, top + targetH)
}

@Composable
internal fun ConfigureEdgeToEdgeDialogWindow() {
    val view = LocalView.current
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        window.setDimAmount(0f)
        window.setWindowAnimations(0)
        window.statusBarColor = Color.Transparent.toArgb()
        window.navigationBarColor = Color.Transparent.toArgb()
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
    }
}

@Composable
internal fun FlyingViewerImage(
    bitmap: Bitmap?,
    origin: Rect?,
    container: IntSize,
    progress: Float,
    cornerRadiusDp: Float,
) {
    val p = progress.coerceIn(0f, 1f)
    val aspect = if (bitmap != null && bitmap.height > 0) {
        bitmap.width.toFloat() / bitmap.height.toFloat()
    } else if (origin != null && origin.height > 0f) {
        origin.width / origin.height
    } else {
        0.75f
    }
    val target = fittedTargetRect(container, aspect)
    if (origin != null && !origin.isEmpty && !target.isEmpty) {
        val frame = detailCoverFrame(origin, target, p)
        val density = LocalDensity.current
        val widthDp = with(density) { frame.width.toDp() }
        val heightDp = with(density) { frame.height.toDp() }
        val radiusDp = ((1f - p) * cornerRadiusDp).dp
        Box(
            modifier = Modifier
                .offset { IntOffset(frame.left.roundToInt(), frame.top.roundToInt()) }
                .size(widthDp, heightDp)
                .clip(RoundedCornerShape(radiusDp))
                .background(IosFillGray),
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val s = 0.86f + 0.14f * p
                    scaleX = s
                    scaleY = s
                    alpha = p
                },
            contentAlignment = Alignment.Center,
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}
