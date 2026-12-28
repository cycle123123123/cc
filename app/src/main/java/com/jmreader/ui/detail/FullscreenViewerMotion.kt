package com.jmreader.ui.detail

import android.graphics.Bitmap
import android.os.Build
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.jmreader.ui.navigation.detailCoverFrame
import com.jmreader.ui.theme.IosFillGray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val ViewerOpenEasing = CubicBezierEasing(0.20f, 0.90f, 0.25f, 1f)
private val ViewerCloseEasing = CubicBezierEasing(0.32f, 0f, 0.20f, 1f)

internal class ViewerMotion(
    private val scope: CoroutineScope,
    private val onDismiss: () -> Unit,
) {
    private val animation = Animatable(0f)
    private val transforms = mutableMapOf<Int, Pair<Float, Offset>>()
    private var closing = false
    var exitTransform: Pair<Float, Offset>? = null
        private set

    val progress: Float get() = animation.value
    private val atFullSize = derivedStateOf { progress >= 0.999f }
    val showingImage: Boolean get() = atFullSize.value

    suspend fun open() {
        if (!closing) animation.animateTo(1f, tween(320, easing = ViewerOpenEasing))
    }

    fun updateTransform(index: Int, scale: Float, offset: Offset) {
        if (!closing) transforms[index] = scale to offset
    }

    fun dismiss(index: Int = 0) {
        if (closing) return
        closing = true
        if (showingImage) exitTransform = transforms[index]
        scope.launch {
            animation.animateTo(0f, tween(260, easing = ViewerCloseEasing))
            onDismiss()
        }
    }
}

@Composable
internal fun rememberViewerMotion(onDismiss: () -> Unit): ViewerMotion {
    val scope = rememberCoroutineScope()
    val currentDismiss = rememberUpdatedState(onDismiss)
    val motion = remember(scope) { ViewerMotion(scope) { currentDismiss.value() } }
    LaunchedEffect(motion) { motion.open() }
    return motion
}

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
    motion: ViewerMotion,
    cornerRadiusDp: Float,
) {
    val image = remember(bitmap) { bitmap?.asImageBitmap() }
    Canvas(Modifier.fillMaxSize()) {
        val p = motion.progress.coerceIn(0f, 1f)
        val source = origin?.takeIf { it.isFinite && !it.isEmpty }
        val aspect = image?.let { it.width.toFloat() / it.height }
            ?: source?.let { it.width / it.height } ?: 0.75f
        val fitted = fittedTargetRect(IntSize(size.width.roundToInt(), size.height.roundToInt()), aspect)
        if (fitted.isEmpty) return@Canvas
        val (scale, pan) = motion.exitTransform ?: (1f to Offset.Zero)
        val target = scaledViewerRect(fitted, scale, pan)
        val frame = detailCoverFrame(source ?: scaledViewerRect(fitted, 0.86f, Offset.Zero), target, p)
        if (source == null && image == null) return@Canvas
        val width = frame.width.roundToInt().coerceAtLeast(1)
        val height = frame.height.roundToInt().coerceAtLeast(1)
        val radius = (cornerRadiusDp * (1f - p)).dp.toPx()
        val drawingBounds = Rect(
            Offset(frame.left.roundToInt().toFloat(), frame.top.roundToInt().toFloat()),
            Size(width.toFloat(), height.toFloat()),
        )
        clipPath(Path().apply { addRoundRect(RoundRect(drawingBounds, CornerRadius(radius))) }) {
            if (source != null) {
                drawRect(IosFillGray, topLeft = drawingBounds.topLeft, size = drawingBounds.size)
            }
            if (image != null) {
                val cropWidth = (image.height.toFloat() * width / height)
                    .roundToInt().coerceIn(1, image.width)
                val cropHeight = (image.width.toFloat() * height / width)
                    .roundToInt().coerceIn(1, image.height)
                drawImage(
                    image,
                    srcOffset = IntOffset((image.width - cropWidth) / 2, (image.height - cropHeight) / 2),
                    srcSize = IntSize(cropWidth, cropHeight),
                    dstOffset = IntOffset(frame.left.roundToInt(), frame.top.roundToInt()),
                    dstSize = IntSize(width, height),
                    alpha = if (source == null) p else 1f,
                    filterQuality = FilterQuality.Low,
                )
            }
        }
    }
}

internal fun scaledViewerRect(rect: Rect, scale: Float, pan: Offset): Rect {
    val halfWidth = rect.width * scale / 2f
    val halfHeight = rect.height * scale / 2f
    val center = rect.center + pan
    return Rect(center.x - halfWidth, center.y - halfHeight, center.x + halfWidth, center.y + halfHeight)
}
