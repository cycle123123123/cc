package com.jmreader.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderWindowEffectsTest {

    private class FakeEffects : ReaderSystemEffects {
        var keyBusActive = false
            private set
        var brightness = ReaderWindowState.SYSTEM_BRIGHTNESS
        var orientationLocked = false
        var orientationLandscape = false
        var systemBarsVisible = true
            private set
        val log = mutableListOf<String>()

        override fun setKeyBusActive(active: Boolean) {
            keyBusActive = active
            log += "keyBus=$active"
        }

        override fun setScreenBrightness(brightness: Float) {
            this.brightness = brightness
            log += "brightness=$brightness"
        }

        override fun setOrientationLocked(locked: Boolean, isLandscape: Boolean) {
            orientationLocked = locked
            orientationLandscape = isLandscape
            log += "orientation=$locked:$isLandscape"
        }

        override fun setSystemBarsVisible(visible: Boolean) {
            systemBarsVisible = visible
            log += "bars=$visible"
        }
    }

    @Test
    fun `activate applies key bus and non-default settings without redundant calls`() {
        val fake = FakeEffects()
        val controller = ReaderWindowEffectsController(fake)
        val owner = Any()

        controller.activate(
            owner,
            ReaderWindowState(
                brightness = -1f,
                lockOrientation = false,
                isLandscape = false,
                systemBarsVisible = true,
            ),
        )
        assertTrue(fake.keyBusActive)
        assertEquals(listOf("keyBus=true"), fake.log)

        controller.activate(
            owner,
            ReaderWindowState(
                brightness = 0.4f,
                lockOrientation = true,
                isLandscape = false,
                systemBarsVisible = false,
            ),
        )
        assertEquals(0.4f, fake.brightness, 0.0001f)
        assertTrue(fake.orientationLocked)
        assertFalse(fake.orientationLandscape)
        assertFalse(fake.systemBarsVisible)
        assertEquals(
            listOf("keyBus=true", "brightness=0.4", "orientation=true:false", "bars=false"),
            fake.log,
        )
    }

    @Test
    fun `chapter switch keeps shared settings and ignores late detach from old chapter`() {
        val fake = FakeEffects()
        val controller = ReaderWindowEffectsController(fake)
        val ch1 = Any()
        val ch2 = Any()

        controller.activate(
            ch1,
            ReaderWindowState(
                brightness = 0.3f,
                lockOrientation = true,
                isLandscape = false,
                systemBarsVisible = false,
            ),
        )
        fake.log.clear()

        // 切话时新章节先接管，旧章节后 dispose：旧章节不得关闭音量键或复位新章节设置
        controller.activate(
            ch2,
            ReaderWindowState(
                brightness = 0.3f,
                lockOrientation = true,
                isLandscape = false,
                systemBarsVisible = true,
            ),
        )
        controller.detachOwner(ch1)

        assertTrue(fake.keyBusActive)
        assertEquals(0.3f, fake.brightness, 0.0001f)
        assertTrue(fake.orientationLocked)
        assertFalse(fake.orientationLandscape)
        assertTrue(fake.systemBarsVisible)
        assertEquals(listOf("bars=true"), fake.log)
    }

    @Test
    fun `chapter switch detach before activate does not unlock orientation or reset brightness`() {
        val fake = FakeEffects()
        val controller = ReaderWindowEffectsController(fake)
        val ch1 = Any()
        val ch2 = Any()

        controller.activate(
            ch1,
            ReaderWindowState(
                brightness = 0.6f,
                lockOrientation = true,
                isLandscape = true,
                systemBarsVisible = false,
            ),
        )
        fake.log.clear()

        // 旧章节 isActive 先变 false，新章节随后激活：期间不解除方向锁定、不闪回亮度或系统栏
        controller.detachOwner(ch1)
        assertFalse(fake.keyBusActive)
        assertEquals(0.6f, fake.brightness, 0.0001f)
        assertTrue(fake.orientationLocked)
        assertFalse(fake.systemBarsVisible)

        controller.activate(
            ch2,
            ReaderWindowState(
                brightness = 0.6f,
                lockOrientation = true,
                isLandscape = false,
                systemBarsVisible = true,
            ),
        )
        assertTrue(fake.keyBusActive)
        assertEquals(0.6f, fake.brightness, 0.0001f)
        assertTrue(fake.orientationLocked)
        assertFalse(fake.orientationLandscape)
        assertTrue(fake.systemBarsVisible)
        assertEquals(
            listOf("keyBus=false", "keyBus=true", "orientation=true:false", "bars=true"),
            fake.log,
        )
    }

    @Test
    fun `true exit restores system bars brightness orientation and key bus`() {
        val fake = FakeEffects()
        val controller = ReaderWindowEffectsController(fake)
        val ch1 = Any()

        controller.activate(
            ch1,
            ReaderWindowState(
                brightness = 0.2f,
                lockOrientation = true,
                isLandscape = true,
                systemBarsVisible = false,
            ),
        )
        fake.log.clear()

        controller.restore()
        controller.detachOwner(ch1)

        assertFalse(fake.keyBusActive)
        assertEquals(ReaderWindowState.SYSTEM_BRIGHTNESS, fake.brightness, 0.0001f)
        assertFalse(fake.orientationLocked)
        assertTrue(fake.systemBarsVisible)
        assertEquals(
            listOf("keyBus=false", "brightness=-1.0", "orientation=false:false", "bars=true"),
            fake.log,
        )
    }

    @Test
    fun `rapid switches and reopen before old dispose keep latest owner in control`() {
        val fake = FakeEffects()
        val controller = ReaderWindowEffectsController(fake)
        val ch1 = Any()
        val ch2 = Any()
        val ch3 = Any()

        controller.activate(ch1, ReaderWindowState(0.2f, true, false, false))
        controller.activate(ch2, ReaderWindowState(0.5f, true, true, true))
        controller.restore()
        controller.activate(ch3, ReaderWindowState(0.8f, true, false, false))

        // ch1 与 ch2 的延迟退出都不得影响 ch3
        controller.detachOwner(ch1)
        controller.detachOwner(ch2)

        assertTrue(fake.keyBusActive)
        assertEquals(0.8f, fake.brightness, 0.0001f)
        assertTrue(fake.orientationLocked)
        assertFalse(fake.orientationLandscape)
        assertFalse(fake.systemBarsVisible)
    }

    @Test
    fun `negative brightness values normalize to system brightness and restore is idempotent`() {
        val fake = FakeEffects()
        val controller = ReaderWindowEffectsController(fake)
        val owner = Any()

        controller.restore()
        assertTrue(fake.log.isEmpty())

        controller.activate(owner, ReaderWindowState(-1f, false, false, true))
        controller.activate(owner, ReaderWindowState(-2f, false, false, true))
        assertEquals(listOf("keyBus=true"), fake.log)

        controller.restore()
        controller.restore()
        assertEquals(listOf("keyBus=true", "keyBus=false"), fake.log)
    }
}
