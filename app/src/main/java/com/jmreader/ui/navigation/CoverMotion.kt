package com.jmreader.ui.navigation

import androidx.compose.animation.core.CubicBezierEasing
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

internal val CoverEasing = CubicBezierEasing(0.22f, 0.82f, 0.24f, 1f)

internal class CoverSource {
    var coordinates: LayoutCoordinates? = null
}

// 只在同步导航回调期间提供点击位置。同一作品可同时出现在多个分区。
internal class CoverClicks {
    var origin: Rect? = null
        private set

    fun dispatch(source: CoverSource, open: () -> Unit) {
        val coordinates = source.coordinates
        try {
            if (coordinates != null && coordinates.isAttached) {
                val size = coordinates.size
                val rect = Rect(coordinates.localToRoot(Offset.Zero),
                    coordinates.localToRoot(Offset(size.width.toFloat(), size.height.toFloat())))
                origin = rect.takeIf { !it.isEmpty && it.isFinite }
            }
            open()
        } finally {
            origin = null
        }
    }
}

internal val LocalCoverClicks = compositionLocalOf { CoverClicks() }
internal class CoverFlight(val origin: Rect, val progress: State<Float>)
internal val LocalCoverFlight = compositionLocalOf<CoverFlight?> { null }

// 与详情页首项相同的内边距和尺寸。浮层放在列表外，避免被滚动容器裁切。
internal val DetailCoverWidth = 114.dp
internal val DetailSideInset = 16.dp
internal val DetailTopInset = 4.dp
internal val DetailCardInset = 14.dp

@Composable
internal fun MovingCover(model: String, flight: CoverFlight, loading: Boolean) {
    val moving = remember(flight.progress) { derivedStateOf { flight.progress.value < 1f } }
    if (!loading && !moving.value) return
    val anchor = remember { mutableStateOf<Offset?>(null) }
    AsyncImage(
        model = model,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .padding(start = DetailSideInset + DetailCardInset, top = DetailTopInset + DetailCardInset)
            .width(DetailCoverWidth)
            .aspectRatio(3f / 4f)
            .onGloballyPositioned { anchor.value = it.positionInRoot() }
            .graphicsLayer {
                val target = anchor.value
                val t = flight.progress.value
                alpha = if (target == null) 0f else if (loading) 1f else ((1f - t) * 10f).coerceIn(0f, 1f)
                if (target != null && size.width > 0f) {
                    val start = flight.origin
                    val scale = 1f + (start.width / size.width - 1f) * (1f - t)
                    transformOrigin = TransformOrigin(0f, 0f)
                    translationX = (start.left - target.x) * (1f - t)
                    translationY = (start.top - target.y) * (1f - t)
                    scaleX = scale
                    scaleY = scale
                    shape = RoundedCornerShape((10f + 2f * t).dp)
                    clip = true
                }
            },
    )
}
