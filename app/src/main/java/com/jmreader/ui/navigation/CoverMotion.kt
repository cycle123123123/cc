package com.jmreader.ui.navigation

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import com.jmreader.ui.theme.IosFillGray
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.math.PI
import kotlin.math.sin

internal const val DETAIL_ENTER_MS = 400
internal const val DETAIL_RETURN_MS = 320
internal val CoverEasing = CubicBezierEasing(0.20f, 0.90f, 0.25f, 1f)

internal class CoverSource(val url: String, val session: Any?) {
    var coordinates: LayoutCoordinates? = null
    var bitmap: Bitmap? = null

    fun bounds(): Rect? {
        val coordinates = coordinates?.takeIf { it.isAttached } ?: return null
        val size = coordinates.size
        val origin = coordinates.localToRoot(Offset.Zero)
        val end = coordinates.localToRoot(Offset(size.width.toFloat(), size.height.toFloat()))
        return Rect(origin, end).takeIf { !it.isEmpty && it.isFinite }
    }
}

class CoverLaunch internal constructor(
    private val source: CoverSource,
    internal val origin: Rect,
    private val bitmap: Bitmap?,
) {
    internal fun matches(url: String, session: Any?): Boolean =
        source.url == url && source.session === session

    internal fun bitmapFor(url: String, session: Any?): Bitmap? =
        bitmap?.takeIf { matches(url, session) }

    internal fun returnBounds(): Rect? = source.bounds()
}

internal class CoverClicks {
    var launch: CoverLaunch? = null
        private set

    fun dispatch(source: CoverSource, open: () -> Unit) {
        val bounds = source.bounds()
        launch = bounds?.let { CoverLaunch(source, it, source.bitmap) }
        try {
            open()
        } finally {
            launch = null
        }
    }
}

internal val LocalCoverClicks = compositionLocalOf { CoverClicks() }
internal class CoverFlight(val origin: Rect, val bitmap: Bitmap?, val progress: State<Float>)
internal val LocalCoverFlight = compositionLocalOf<CoverFlight?> { null }

// 与详情页首项相同的内边距和尺寸。浮层放在列表外，避免被滚动容器裁切。
internal val DetailCoverWidth = 114.dp
internal val DetailSideInset = 16.dp
internal val DetailTopInset = 4.dp
internal val DetailCardInset = 14.dp

@Composable
internal fun MovingCover(flight: CoverFlight, loading: Boolean) {
    val moving = remember(flight.progress) { derivedStateOf { flight.progress.value < 1f } }
    if (!loading && !moving.value) return
    val anchor = remember { mutableStateOf<Offset?>(null) }
    Box(
        modifier = Modifier
            .padding(start = DetailSideInset + DetailCardInset, top = DetailTopInset + DetailCardInset)
            .width(DetailCoverWidth)
            .aspectRatio(3f / 4f)
            .onGloballyPositioned { anchor.value = it.positionInRoot() }
            .graphicsLayer {
                val target = anchor.value
                val t = flight.progress.value
                alpha = if (target == null) 0f else 1f - detailCoverReveal(t)
                if (target != null && size.width > 0f && size.height > 0f) {
                    val destination = Rect(target, Size(size.width, size.height))
                    val frame = detailCoverFrame(flight.origin, destination, t)
                    val lift = sin(PI * t.coerceIn(0f, 1f)).toFloat().coerceAtLeast(0f)
                    transformOrigin = TransformOrigin(0f, 0f)
                    translationX = frame.left - target.x
                    translationY = frame.top - target.y
                    scaleX = frame.width / size.width
                    scaleY = frame.height / size.height
                    shape = RoundedCornerShape((10f + 2f * t).dp)
                    shadowElevation = (2f + 16f * lift).dp.toPx()
                    ambientShadowColor = Color.Black.copy(alpha = 0.22f)
                    spotShadowColor = Color.Black.copy(alpha = 0.28f)
                    clip = true
                }
            }
            .background(IosFillGray),
    ) {
        flight.bitmap?.let {
            Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.matchParentSize())
        }
    }
}


internal fun detailCoverReveal(progress: Float): Float =
    ((progress - 0.80f) / 0.20f).coerceIn(0f, 1f)

internal fun detailCoverFrame(origin: Rect, target: Rect, progress: Float): Rect {
    val t = progress.coerceIn(0f, 1f)
    fun interpolate(from: Float, to: Float) = from + (to - from) * t
    return Rect(
        interpolate(origin.left, target.left),
        interpolate(origin.top, target.top),
        interpolate(origin.right, target.right),
        interpolate(origin.bottom, target.bottom),
    )
}
