package com.jmreader.app

import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager

import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import com.jmreader.ui.navigation.NavigationMemory
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

import com.jmreader.ui.common.LocalAppContainer
import com.jmreader.ui.navigation.AppRoot
import com.jmreader.ui.reader.ReaderKeyBus
import com.jmreader.ui.theme.JmTheme
class MainActivity : ComponentActivity() {

    private val navigation by viewModels<NavigationMemory>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val container = (application as JmApplication).container
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) { container.favoriteCovers.runWhileVisible() }
        }
        setContent {
            // 隱私防窺：開啟後多任務縮略圖與截屏都會被系統遮掉
            val secure = container.appPrefs.privacySecureState.value
            LaunchedEffect(secure) {
                if (secure) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }
            CompositionLocalProvider(LocalAppContainer provides container) {
                JmTheme {
                    AppRoot(container.repository, navigation)
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        val container = (application as JmApplication).container
        // 全局托底：当前可见 reader 已在 ON_STOP 观察者补采并 flush，这里覆盖转场与其他 cid
        container.readerPrefs.flush()
        container.readingHistory.flush()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (ReaderKeyBus.active && isVolumeKey(keyCode)) {
            ReaderKeyBus.emit(keyCode)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (ReaderKeyBus.active && isVolumeKey(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun isVolumeKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
}
