package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.model.QuasarMode
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput
import quasar.rubcut.openio.domain.render.ClockSize
import quasar.rubcut.openio.domain.render.GifAnimation

class OverlayReturnTest {
    private class Output : ScreenOutput, RingOutput {
        val frames = mutableListOf<ScreenFrame>()
        override fun drawScreen(frame: ScreenFrame): Boolean { frames.add(frame.copy()); return true }
        override fun drawRing(frame: RingFrame) = true
    }

    private fun checkReturn(mode: QuasarMode, cancel: Boolean) {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        // A distinctive idle frame makes even one accidental intermediate
        // frame observable, like the bundled large-clock GIF on the Station.
        engine.setIdleAnimation(GifAnimation(25, 16, listOf(GifAnimation.Frame(IntArray(400) { 0xFFFFFF }, 100)), true))
        engine.setClockSize(ClockSize.SMALL)
        engine.setMode(mode)
        engine.scopeTick()
        engine.playOverlayAnimation(GifAnimation(25, 16, listOf(GifAnimation.Frame(IntArray(400) { 0x333333 }, 50)), false))
        engine.scopeTick()
        out.frames.clear()
        if (cancel) engine.stopOverlayAnimation() else {
            now = 60_000_000L
            engine.frameTick()
        }
        assertFalse(engine.overlayVisible)
        assertEquals("the first frame after the overlay must already be the active renderer", 1, out.frames.size)
        val restored = out.frames.single()
        assertTrue(restored.pixels.any { it == 0 })
        if (mode == QuasarMode.OSCILLOSCOPE) {
            assertEquals(25, restored.pixels.count { it != 0 })
            assertTrue(restored.pixels.withIndex().filter { it.value != 0 }.all { it.index / 25 == 8 })
        } else {
            val lit = restored.pixels.withIndex().filter { it.value != 0 }
            assertTrue(lit.isNotEmpty())
            assertTrue("small clock stays within its five centre rows", lit.all { it.index / 25 in 5..9 })
        }
    }

    @Test fun expiredVolumeOverlayReturnsToSmallClock() = checkReturn(QuasarMode.CLOCK, false)
    @Test fun cancelledVolumeOverlayReturnsToSmallClock() = checkReturn(QuasarMode.CLOCK, true)
    @Test fun expiredVolumeOverlayReturnsToVisualizer() = checkReturn(QuasarMode.OSCILLOSCOPE, false)
    @Test fun cancelledVolumeOverlayReturnsToVisualizer() = checkReturn(QuasarMode.OSCILLOSCOPE, true)
}
