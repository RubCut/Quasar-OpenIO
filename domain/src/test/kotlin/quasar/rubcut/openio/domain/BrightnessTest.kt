package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.model.QuasarMode
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput
import quasar.rubcut.openio.domain.render.GifAnimation
import java.time.LocalTime

class BrightnessTest {
    private class Output : ScreenOutput, RingOutput {
        var screen = ScreenFrame()
        var ring = RingFrame()
        override fun drawScreen(frame: ScreenFrame): Boolean { screen = frame.copy(); return true }
        override fun drawRing(frame: RingFrame): Boolean { ring = frame.copy(); return true }
    }

    @Test fun screenAndRingScaleIndependentlyAndRecoverWithoutLosingColour() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        engine.drawCustomFrame(ScreenFrame().clear(0x804020))
        engine.drawCustomRing(RingFrame().clear(0x204080))
        engine.setScreenBrightness(50)
        assertTrue(out.screen.pixels.all { it == 0x402010 })
        assertTrue(out.ring.pixels.all { it == 0x204080 })
        engine.setRingBrightness(25)
        assertTrue(out.screen.pixels.all { it == 0x402010 })
        assertTrue(out.ring.pixels.all { it == 0x081020 })
        assertArrayEquals(out.screen.pixels, engine.snapshotFrame().pixels)
        assertArrayEquals(out.ring.pixels, engine.snapshotRing().pixels)
        engine.setScreenBrightness(100)
        engine.setRingBrightness(100)
        assertTrue(out.screen.pixels.all { it == 0x804020 })
        assertTrue(out.ring.pixels.all { it == 0x204080 })
    }

    @Test fun brightnessAppliesToVolumeOverlayAndRestoredClock() {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.setScreenBrightness(25)
        engine.setRingBrightness(50)
        engine.setRingColor(0xFFFFFF)
        engine.playOverlayAnimation(GifAnimation(25, 16, listOf(GifAnimation.Frame(IntArray(400) { 0xFFFFFF }, 50)), false))
        engine.frameTick()
        assertTrue(out.screen.pixels.all { it == 0x404040 })
        assertEquals(0x808080, out.ring.pixels.maxOrNull())
        now = 60_000_000L
        engine.frameTick()
        assertFalse(engine.overlayVisible)
        assertEquals(0x404040, out.screen.pixels.maxOrNull())
        assertEquals(0x808080, out.ring.pixels.maxOrNull())
    }

    @Test fun zeroBrightnessStaysDarkAcrossModesAndNewFrames() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        engine.setScreenBrightness(0)
        engine.setRingBrightness(0)
        for (mode in listOf(QuasarMode.CLOCK, QuasarMode.OSCILLOSCOPE, QuasarMode.OFF)) {
            engine.setMode(mode)
            engine.tick(LocalTime.NOON)
            engine.scopeTick()
            engine.drawCustomRing(RingFrame().clear(0xFFFFFF))
            assertTrue(out.screen.pixels.all { it == 0 })
            assertTrue(out.ring.pixels.all { it == 0 })
        }
        engine.drawCustomFrame(ScreenFrame().clear(0xFFFFFF))
        assertTrue(out.screen.pixels.all { it == 0 })
    }

    @Test fun brightnessCannotEnableADisabledRingOrOffScreen() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        engine.setModeRingEnabled(QuasarMode.CLOCK, false)
        engine.setRingBrightness(100)
        engine.drawCustomRing(RingFrame().clear(0xFFFFFF))
        assertTrue(out.ring.pixels.all { it == 0 })
        engine.setMode(QuasarMode.OFF)
        engine.playOverlayAnimation(GifAnimation(25, 16, listOf(GifAnimation.Frame(IntArray(400) { 0xFFFFFF }, 50)), false))
        engine.frameTick()
        engine.setScreenBrightness(100)
        assertTrue(out.screen.pixels.all { it == 0 })
        assertTrue(engine.snapshotFrame().pixels.all { it == 0 })
    }
}
