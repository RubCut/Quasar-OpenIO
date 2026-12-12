package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.led.LedPattern
import quasar.rubcut.openio.domain.model.QuasarMode
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput
import quasar.rubcut.openio.domain.render.GifAnimation
import quasar.rubcut.openio.domain.render.GifDecoder
import java.io.File

class MicrophoneFeedbackTest {
    private class Output : ScreenOutput, RingOutput {
        var screen = ScreenFrame()
        var ring = RingFrame()
        var screenWrites = 0
        override fun drawScreen(frame: ScreenFrame): Boolean { screen = frame.copy(); screenWrites++; return true }
        override fun drawRing(frame: RingFrame): Boolean { ring = frame.copy(); return true }
    }

    private fun animation(first: Int, second: Int) = GifAnimation(25, 16,
        listOf(first, second).map { color -> GifAnimation.Frame(IntArray(400) { color }, 50) }, false)

    private fun asset(id: String): File = listOf(File("../app/src/main/assets/$id"), File("app/src/main/assets/$id"))
        .first { it.exists() }

    @Test fun bundledVolumeAndMicrophoneArtworksHaveExpectedTimelines() {
        val volume = GifDecoder.decode(asset("anim/whole_volume.gif").readBytes())!!
        assertEquals(500, volume.frames.size)
        assertTrue(volume.frames.all { it.delayMs == 20 })
        for (id in listOf("Mics_Off", "Mics_On")) {
            val gif = GifDecoder.decode(asset("anim/mics/25x16_$id.gif").readBytes())!!
            assertEquals(48, gif.frames.size)
            assertEquals(960, GifDecoder.durationMs(gif))
        }
        val pattern = LedPattern.parse("mute", asset("plugins/quasar.yandex-station2/led/station/mute_mics.led").readText(), shortDurations = true)!!
        assertEquals(1_200L, pattern.totalMs)
        assertEquals(65, pattern.frames.first().holdMs)
        assertEquals(45, pattern.frames[3].holdMs)
        assertTrue(pattern.frames[12].colors.any { it == 0xFF0000 })
    }

    @Test fun initialStateCanBeRestoredWithoutShowingAnAnimation() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        engine.drawCustomFrame(ScreenFrame().clear(0x123456))
        out.screenWrites = 0
        engine.setMicrophoneMuted(true)
        assertEquals(true, engine.microphoneMuted)
        assertFalse(engine.overlayVisible)
        assertEquals(0, out.screenWrites)
        assertTrue(out.screen.pixels.all { it == 0x123456 })
    }

    @Test fun duplicateSwitchStatesDoNotRestartAndUnmuteReplacesTheOffClip() {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.drawCustomFrame(ScreenFrame().clear(0x123456))
        val off = animation(0x808080, 0x404040)
        val on = animation(0x202020, 0x101010)
        engine.setMicrophoneMuted(true, off)
        now = 50_000_000
        engine.setMicrophoneMuted(true, off)
        engine.frameTick()
        assertTrue(out.screen.pixels.all { it == 0x404040 })
        engine.setMicrophoneMuted(false, on)
        assertEquals(false, engine.microphoneMuted)
        assertTrue(out.screen.pixels.all { it == 0x202020 })
        now = 150_000_000
        out.screenWrites = 0
        engine.frameTick()
        assertFalse(engine.overlayVisible)
        assertEquals(1, out.screenWrites)
        assertTrue(out.screen.pixels.all { it == 0x123456 })
    }

    @Test fun microphoneKeepsPriorityAcrossMediaFeedbackAndModeChanges() {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.setMicrophoneMuted(true, animation(0x808080, 0x404040))
        engine.playOverlayAnimation(animation(0xFFFFFF, 0xFFFFFF), loop = true)
        engine.frameTick()
        assertTrue(out.screen.pixels.all { it == 0x808080 })
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        now = 50_000_000
        engine.frameTick()
        assertTrue(out.screen.pixels.all { it == 0x404040 })
        now = 100_000_000
        engine.frameTick()
        assertFalse(engine.overlayVisible)
        assertEquals(true, engine.microphoneMuted)
        assertEquals(25, out.screen.pixels.count { it != 0 })
    }

    @Test fun muteRingTemporarilyOverridesThenRestoresUserRingWithoutChangingBrightness() {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.drawCustomFrame(ScreenFrame().clear(0x102030))
        engine.drawCustomRing(RingFrame().clear(0x204060))
        engine.setScreenBrightness(25)
        engine.setRingBrightness(50)
        val pattern = LedPattern.parse("mute", List(24) { "ff0000" }.joinToString(" ") + " 100")!!
        engine.setMicrophoneMuted(true, animation(0x808080, 0x404040), pattern)
        assertTrue(out.screen.pixels.all { it == 0x202020 })
        assertTrue(out.ring.pixels.all { it == 0x800000 })
        now = 100_000_000
        engine.frameTick()
        assertTrue(out.screen.pixels.all { it == 0x04080C })
        assertTrue(out.ring.pixels.all { it == 0x102030 })
        assertEquals(25, engine.screenBrightness)
        assertEquals(50, engine.ringBrightness)
    }

    @Test fun microphoneDoesNotLightDisabledRingOrOffMode() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        val pattern = LedPattern.parse("mute", List(24) { "ff0000" }.joinToString(" ") + " 100")!!
        engine.setModeRingEnabled(QuasarMode.CLOCK, false)
        engine.setMicrophoneMuted(true, animation(0x808080, 0x404040), pattern)
        assertTrue(out.ring.pixels.all { it == 0 })
        engine.setMode(QuasarMode.OFF)
        engine.frameTick()
        engine.setScreenBrightness(100)
        engine.setRingBrightness(100)
        assertTrue(out.screen.pixels.all { it == 0 })
        assertTrue(out.ring.pixels.all { it == 0 })
    }
}
