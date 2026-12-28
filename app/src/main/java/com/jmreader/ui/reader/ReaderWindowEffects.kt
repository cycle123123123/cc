package com.jmreader.ui.reader

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.View
import android.view.WindowManager

import androidx.compose.runtime.compositionLocalOf
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

internal val LocalReaderWindowEffects = compositionLocalOf<ReaderWindowEffectsController?> { null }

internal data class ReaderWindowState(
    val brightness: Float,
    val lockOrientation: Boolean,
    val isLandscape: Boolean,
    val systemBarsVisible: Boolean,
) {
    val normalizedBrightness: Float
        get() = if (brightness < 0f) SYSTEM_BRIGHTNESS else brightness

    companion object {
        const val SYSTEM_BRIGHTNESS: Float = -1f
    }
}

internal interface ReaderSystemEffects {
    fun setKeyBusActive(active: Boolean)
    fun setScreenBrightness(brightness: Float)
    fun setOrientationLocked(locked: Boolean, isLandscape: Boolean)
    fun setSystemBarsVisible(visible: Boolean)
}

/**
 * 统一管理活动阅读器对音量键监听、亮度、方向锁定和系统栏的副作用所有权。
 *
 * - 切话期间 AnimatedContent 新旧章节会同时存在，旧章节只能通过 [detachOwner] 交还所有权，
 *   不能无条件关闭 [ReaderKeyBus.active] 或复位亮度/方向/系统栏；
 * - 真正退出阅读器时由宿主（或独立模式下的阅读器自身）调用 [restore] 一次性恢复全部系统状态。
 */
internal class ReaderWindowEffectsController(
    private val effects: ReaderSystemEffects,
) {
    private var activeOwner: Any? = null
    private var appliedState: ReaderWindowState? = null
    private var keyBusApplied: Boolean = false

    fun activate(owner: Any, state: ReaderWindowState) {
        val normalized = state.copy(brightness = state.normalizedBrightness)
        activeOwner = owner
        if (!keyBusApplied) {
            keyBusApplied = true
            effects.setKeyBusActive(true)
        }
        val prev = appliedState
        if (prev == null) {
            if (normalized.brightness >= 0f) {
                effects.setScreenBrightness(normalized.brightness)
            }
            if (normalized.lockOrientation) {
                effects.setOrientationLocked(locked = true, isLandscape = normalized.isLandscape)
            }
            if (!normalized.systemBarsVisible) {
                effects.setSystemBarsVisible(false)
            }
        } else {
            if (prev.brightness != normalized.brightness) {
                effects.setScreenBrightness(normalized.brightness)
            }
            if (prev.lockOrientation != normalized.lockOrientation ||
                (normalized.lockOrientation && prev.isLandscape != normalized.isLandscape)
            ) {
                effects.setOrientationLocked(
                    locked = normalized.lockOrientation,
                    isLandscape = normalized.isLandscape,
                )
            }
            if (prev.systemBarsVisible != normalized.systemBarsVisible) {
                effects.setSystemBarsVisible(normalized.systemBarsVisible)
            }
        }
        appliedState = normalized
    }

    /** 仅当 [owner] 仍是当前活动所有者时释放音量键监听，不提前复位窗口属性以免切话闪烁。 */
    fun detachOwner(owner: Any) {
        if (activeOwner !== owner) return
        activeOwner = null
        if (keyBusApplied) {
            keyBusApplied = false
            effects.setKeyBusActive(false)
        }
    }

    /** 真正退出阅读器时恢复音量键状态、屏幕亮度、方向锁定和系统栏可见性。 */
    fun restore() {
        val previous = appliedState
        activeOwner = null
        appliedState = null
        if (keyBusApplied) {
            keyBusApplied = false
            effects.setKeyBusActive(false)
        }
        if (previous != null) {
            if (previous.brightness >= 0f) {
                effects.setScreenBrightness(ReaderWindowState.SYSTEM_BRIGHTNESS)
            }
            if (previous.lockOrientation) {
                effects.setOrientationLocked(locked = false, isLandscape = false)
            }
            if (!previous.systemBarsVisible) {
                effects.setSystemBarsVisible(true)
            }
        }
    }
}

internal class AndroidReaderSystemEffects(
    private val activity: Activity?,
    private val view: View,
) : ReaderSystemEffects {
    override fun setKeyBusActive(active: Boolean) {
        ReaderKeyBus.active = active
    }

    override fun setScreenBrightness(brightness: Float) {
        val window = activity?.window ?: return
        val params = window.attributes
        params.screenBrightness =
            if (brightness < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else brightness
        window.attributes = params
    }

    override fun setOrientationLocked(locked: Boolean, isLandscape: Boolean) {
        activity?.requestedOrientation = if (locked) {
            if (isLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    override fun setSystemBarsVisible(visible: Boolean) {
        val window = activity?.window ?: return
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (visible) controller.show(WindowInsetsCompat.Type.systemBars())
        else controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
