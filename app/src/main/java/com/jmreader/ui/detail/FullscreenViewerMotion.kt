package com.jmreader.ui.detail

import com.jmreader.ui.theme.configureLegacyBarColors
import android.graphics.Bitmap
import android.os.Build
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.jmreader.ui.navigation.detailCoverFrame
import com.jmreader.ui.theme.IosFillGray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt

private val ViewerOpenEasing = CubicBezierEasing(0.20f, 0.90f, 0.25f, 1f)
private val ViewerCloseEasing = CubicBezierEasing(0.32f, 0f, 0.20f, 1f)

internal class ViewerMotion(
    private val scope: CoroutineScope,
    private val onDismiss: () -> Unit,
) {
    private val animation = Animatable(0f)
    private val transforms = mutableMapOf<Int, Pair<Float, Offset>>()
    var exit by mutableStateOf<ViewerExit?>(null)
        private set

    val progress: Float get() = animation.value
    val showingImage by derivedStateOf { exit == null && progress == 1f }

    suspend fun open() {
        if (exit == null) animation.animateTo(1f, tween(320, easing = ViewerOpenEasing))
    }

    fun updateTransform(index: Int, scale: Float, offset: Offset) {
        if (exit == null) transforms[index] = scale to offset
    }

    fun dismiss(bitmap: Bitmap?, origin: ViewerOrigin?, index: Int = 0) {
        if (exit != null) return
        val (scale, pan) = if (showingImage) transforms[index] ?: (1f to Offset.Zero) else (1f to Offset.Zero)
        exit = ViewerExit(bitmap, origin, scale, pan)
        scope.launch {
            animation.animateTo(0f, tween(260, easing = ViewerCloseEasing))
            onDismiss()
        }
    }
}

internal data class ViewerExit(
    val bitmap: Bitmap?,
    val origin: ViewerOrigin?,
    val scale: Float,
    val pan: Offset,
)

internal data class ViewerOrigin(val bounds: Rect, val visibleBounds: Rect)

internal fun LayoutCoordinates.viewerOrigin(): ViewerOrigin? {
    val visible = boundsInWindow()
    if (visible.isEmpty || !visible.isFinite) return null
    // The activity and dialog can have different window origins, including status bar insets.
    val screenStart = localToScreen(Offset.Zero)
    val bounds = Rect(screenStart, localToScreen(Offset(size.width.toFloat(), size.height.toFloat())))
    if (bounds.isEmpty || !bounds.isFinite) return null
    return ViewerOrigin(bounds, visible.translate(screenStart - localToWindow(Offset.Zero)))
}

@Composable
internal fun rememberViewerMotion(onDismiss: () -> Unit): ViewerMotion {
    val scope = rememberCoroutineScope()
    val currentDismiss = rememberUpdatedState(onDismiss)
    return remember(scope) { ViewerMotion(scope) { currentDismiss.value() } }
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
        window.configureLegacyBarColors()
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
    thumbnail: Bitmap?,
    origin: ViewerOrigin?,
    motion: ViewerMotion,
    cornerRadiusDp: Float,
) {
    val exit = motion.exit
    val flightBitmap = if (exit == null) bitmap else exit.bitmap
    val screenOrigin = if (exit == null) origin else exit.origin
    val image = remember(flightBitmap) { flightBitmap?.asImageBitmap() }
    val thumb = remember(thumbnail) { thumbnail?.asImageBitmap() }
    var canvasPosition by remember { mutableStateOf(Offset.Zero) }
    Canvas(Modifier.fillMaxSize().onGloballyPositioned {
        canvasPosition = it.localToScreen(Offset.Zero)
    }) {
        val source = screenOrigin?.let {
            ViewerOrigin(it.bounds.translate(-canvasPosition), it.visibleBounds.translate(-canvasPosition))
        }
        val p = motion.progress.coerceIn(0f, 1f)
        val aspect = image?.let { it.width.toFloat() / it.height }
            ?: source?.bounds?.let { it.width / it.height } ?: 0.75f
        val fitted = fittedTargetRect(IntSize(size.width.roundToInt(), size.height.roundToInt()), aspect)
        if (fitted.isEmpty || (source == null && image == null)) return@Canvas
        val target = scaledViewerRect(fitted, exit?.scale ?: 1f, exit?.pan ?: Offset.Zero)
        val start = source?.bounds ?: scaledViewerRect(fitted, 0.86f, Offset.Zero)
        val frame = detailCoverFrame(start, target, p)
        // Keep the crop centered on the full slot even if the scroll container clips part of it.
        val visibleFrame = detailCoverFrame(source?.visibleBounds ?: start, target, p)
        val radius = (cornerRadiusDp * (1f - p)).dp.toPx()
        clipRect(visibleFrame.left, visibleFrame.top, visibleFrame.right, visibleFrame.bottom) {
            clipPath(Path().apply { addRoundRect(RoundRect(frame, CornerRadius(radius))) }) {
                if (image == null) {
                    drawRect(IosFillGray, topLeft = frame.topLeft, size = frame.size)
                } else {
                    drawViewerImage(image, frame, if (source == null) p else 1f)
                    // The server's portrait thumbnail can be a different crop of the original.
                    if (source != null && thumb != null && thumbnail !== flightBitmap && p < 0.35f) {
                        drawViewerImage(thumb, frame, 1f - p / 0.35f)
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawViewerImage(image: ImageBitmap, frame: Rect, opacity: Float) {
    val imageSize = Size(image.width.toFloat(), image.height.toFloat())
    val imageScale = viewerCropScale(imageSize, frame)
    val offset = frame.center - Offset(imageSize.width, imageSize.height) * (imageScale / 2f)
    withTransform({
        translate(offset.x, offset.y)
        scale(imageScale, imageScale, pivot = Offset.Zero)
    }) {
        drawImage(
            image,
            dstSize = IntSize(image.width, image.height),
            alpha = opacity,
            filterQuality = FilterQuality.Low,
        )
    }
}

internal fun viewerCropScale(imageSize: Size, frame: Rect): Float =
    max(frame.width / imageSize.width, frame.height / imageSize.height)

internal fun scaledViewerRect(rect: Rect, scale: Float, pan: Offset): Rect {
    val halfWidth = rect.width * scale / 2f
    val halfHeight = rect.height * scale / 2f
    val center = rect.center + pan
    return Rect(center.x - halfWidth, center.y - halfHeight, center.x + halfWidth, center.y + halfHeight)
}
