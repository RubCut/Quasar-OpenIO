package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.model.*
import quasar.rubcut.openio.domain.port.*
import quasar.rubcut.openio.domain.render.*
import java.io.File

class MediaOverlayTest {
    private class Output : ScreenOutput, RingOutput {
        var frame = ScreenFrame()
        override fun drawScreen(frame: ScreenFrame): Boolean { this.frame = frame.copy(); return true }
        override fun drawRing(frame: RingFrame) = true
    }

    private fun stock(name: String): GifAnimation = GifDecoder.decode(
        File("../app/src/main/assets/anim/media/25x16_$name.gif").readBytes(),
    ) ?: error("Cannot decode $name")

    @Test fun stockPauseFinishesIntoClockAndStockResumeFinishesIntoSelectedVisualizer() {
        var now = 1_000_000_000L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        val pause = stock("Pause")
        val resume = stock("Resume")
        assertEquals(980, GifDecoder.durationMs(pause))
        assertEquals(1300, GifDecoder.durationMs(resume))
        engine.setScopeStyle(SpectrogramStyle.VINYL)
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.setMode(QuasarMode.CLOCK)
        engine.playOverlayAnimation(pause)
        assertTrue(engine.overlayVisible)
        repeat(49) { now += 20_000_000; engine.frameTick() }
        assertFalse(engine.overlayVisible)
        assertEquals(QuasarMode.CLOCK, engine.mode)
        assertTrue(out.frame.pixels.any { it != 0 })
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.playOverlayAnimation(resume)
        repeat(65) { now += 20_000_000; engine.frameTick() }
        assertFalse(engine.overlayVisible)
        assertEquals(SpectrogramStyle.VINYL, engine.scopeStyle)
        assertTrue(out.frame.pixels.any { it != 0 })
        val before = out.frame.pixels.copyOf()
        now += 100_000_000
        engine.frameTick()
        assertFalse(before.contentEquals(out.frame.pixels))
    }

    @Test fun rapidOppositeTransitionReplacesClipAndVolumeAndMicrophoneRetainPriority() {
        var now = 1_000_000_000L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        val pause = stock("Pause")
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.playOverlayAnimation(stock("Resume"))
        now += 100_000_000
        engine.setMode(QuasarMode.CLOCK)
        engine.playOverlayAnimation(pause)
        val mono = AnimationRenderer().render(pause, 0, loop = false)
        assertArrayEquals(mono.pixels, out.frame.pixels)
        val feedback = GifAnimation(25, 16, listOf(GifAnimation.Frame(IntArray(400) { 0x888888 }, 300)), false)
        engine.showVolumeFeedback(feedback, 25, rotary = true)
        assertTrue(out.frame.pixels.all { it == 0x888888 })
        val mute = GifAnimation(25, 16, listOf(GifAnimation.Frame(IntArray(400) { 0x444444 }, 100)), false)
        engine.setMicrophoneMuted(true, mute)
        assertTrue(out.frame.pixels.all { it == 0x444444 })
        now += 1_000_000_000
        engine.frameTick()
        assertFalse(engine.overlayVisible)
        assertEquals(QuasarMode.CLOCK, engine.mode)
        assertTrue(out.frame.pixels.any { it != 0 })
    }
}
