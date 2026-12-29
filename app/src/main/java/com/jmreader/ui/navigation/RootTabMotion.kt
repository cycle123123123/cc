package com.jmreader.ui.navigation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.invisibleToUser
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import com.jmreader.ui.theme.MotionEaseOut
import kotlin.math.roundToInt

internal const val ROOT_TAB_FADE_MS = 160

@Stable
internal class RootTabMotion(initial: RootTab = RootTab.HOME) {
    private val tabs = RootTab.entries
    var settled by mutableStateOf(initial)
        private set
    var position by mutableFloatStateOf(initial.ordinal.toFloat())
        private set
    var dragging by mutableStateOf(false)
        private set
    private var visited by mutableStateOf(setOf(initial))
    private var fadeProgress by mutableFloatStateOf(0f)
    var fade by mutableStateOf<Fade?>(null)
        private set
    var lens by mutableStateOf<Lens?>(null)
        private set

    val moving get() = dragging || fade != null || lens != null
    val highlighted by derivedStateOf {
        if (dragging) nearestTab(position) else fade?.target ?: settled
    }

    internal class Fade(val target: RootTab, val from: List<Float>)
    internal class Lens(val start: Float, val target: RootTab)

    fun composedTabs() = visited

    fun beginDrag() {
        lens = null
        dragging = true
    }

    fun dragBy(delta: Float) {
        if (dragging) position = (position + delta).coerceIn(0f, tabs.lastIndex.toFloat())
    }

    fun endDrag(cancelled: Boolean, velocityTabsPerSecond: Float = 0f) {
        if (!dragging) return
        val projection = (velocityTabsPerSecond * 0.10f).coerceIn(-0.65f, 0.65f)
        val target = if (cancelled) fade?.target ?: settled else nearestTab(position + projection)
        select(target)
    }

    fun select(target: RootTab) {
        dragging = false
        if ((fade?.target ?: settled) != target) {
            val current = tabs.map(::weight)
            fadeProgress = 0f
            fade = Fade(target, current)
            visited = visited + target
        }
        if (position == target.ordinal.toFloat()) lens = null
        else if (lens?.target != target) lens = Lens(position, target)
    }

    fun showLayer(tab: RootTab): Boolean {
        val current = fade ?: return tab == settled
        return current.target == tab || current.from[tab.ordinal] > 0f
    }

    fun weight(tab: RootTab): Float {
        val current = fade ?: return if (tab == settled) 1f else 0f
        val source = current.from[tab.ordinal]
        val destination = if (tab == current.target) 1f else 0f
        return source + (destination - source) * fadeProgress
    }

    // The bottom visible page stays opaque so blending never exposes the window background.
    fun layerAlpha(tab: RootTab): Float {
        val own = weight(tab)
        if (own <= 0f) return 0f
        val totalBelow = (0..tab.ordinal).sumOf { weight(tabs[it]).toDouble() }.toFloat()
        return (own / totalBelow).coerceIn(0f, 1f)
    }

    fun advanceFade(request: Fade, progress: Float) {
        if (fade === request) fadeProgress = progress
    }

    fun completeFade(request: Fade) {
        if (fade !== request) return
        settled = request.target
        fade = null
    }

    fun advanceLens(request: Lens, progress: Float) {
        if (lens === request) {
            position = request.start + (request.target.ordinal - request.start) * progress
        }
    }

    fun completeLens(request: Lens) {
        if (lens !== request) return
        position = request.target.ordinal.toFloat()
        lens = null
    }

    private fun nearestTab(position: Float) =
        tabs[position.roundToInt().coerceIn(0, tabs.lastIndex)]
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun RootTabPages(
    motion: RootTabMotion,
    modifier: Modifier = Modifier,
    content: @Composable (RootTab) -> Unit,
) {
    val fade = motion.fade
    LaunchedEffect(fade) {
        if (fade != null) {
            Animatable(0f).animateTo(1f, tween(ROOT_TAB_FADE_MS, easing = RootTabFadeEasing)) {
                motion.advanceFade(fade, value)
            }
            motion.completeFade(fade)
        }
    }

    val lens = motion.lens
    LaunchedEffect(lens) {
        if (lens != null) {
            Animatable(0f).animateTo(1f, tween(240, easing = MotionEaseOut)) {
                motion.advanceLens(lens, value)
            }
            motion.completeLens(lens)
        }
    }

    val tabs = motion.composedTabs().sortedBy { it.ordinal }
    val active = motion.settled
    Layout(
        modifier = modifier.clipToBounds().pointerInput(motion) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (motion.fade != null) event.changes.forEach { it.consume() }
                }
            }
        },
        content = {
            for (tab in tabs) key(tab) {
                Layout(
                    modifier = if (active == tab) Modifier else Modifier.semantics { invisibleToUser() },
                    content = { content(tab) },
                ) { children, constraints ->
                    val items = children.map { it.measure(constraints) }
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        items.forEach { it.placeRelative(0, 0) }
                    }
                }
            }
        },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val pages = children.map { it.measure(Constraints.fixed(width, height)) }
        layout(width, height) {
            pages.forEachIndexed { index, page ->
                val tab = tabs[index]
                if (motion.showLayer(tab)) {
                    page.placeRelativeWithLayer(0, 0) { alpha = motion.layerAlpha(tab) }
                }
            }
        }
    }
}

private val RootTabFadeEasing = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)
