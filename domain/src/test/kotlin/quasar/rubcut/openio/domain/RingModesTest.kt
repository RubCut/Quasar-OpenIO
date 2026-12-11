package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.audio.Pcm
import quasar.rubcut.openio.domain.model.AudioChunk
import quasar.rubcut.openio.domain.model.QuasarMode
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput
import java.time.LocalTime

class RingModesTest {
    private class Output : ScreenOutput, RingOutput {
        var ring = RingFrame()
        override fun drawScreen(frame: ScreenFrame) = true
        override fun drawRing(frame: RingFrame): Boolean { ring = frame.copy(); return true }
    }

    @Test fun switchingModesUsesTheirIndependentRingSettings() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        engine.setModeRingEnabled(QuasarMode.CLOCK, false)
        engine.setModeRingEnabled(QuasarMode.OSCILLOSCOPE, true)
        engine.tick(LocalTime.NOON)
        assertTrue(out.ring.pixels.all { it == 0 })
        engine.onAudioChunk(AudioChunk(Pcm.sineTone(440.0, 16_000, 50, .5), 16_000, 0))
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.scopeTick()
        assertTrue(out.ring.pixels.any { it != 0 })
        engine.setMode(QuasarMode.CLOCK)
        assertTrue(out.ring.pixels.all { it == 0 })
        assertFalse(engine.clockRingEnabled)
        assertTrue(engine.visualizerRingEnabled)
    }

    @Test fun editingInactiveModeDoesNotTurnOffTheActiveRing() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        engine.setMode(QuasarMode.CLOCK)
        engine.setModeRingEnabled(QuasarMode.OSCILLOSCOPE, false)
        assertTrue(out.ring.pixels.any { it != 0 })
        assertTrue(engine.ringEnabled)
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.scopeTick()
        assertFalse(engine.ringEnabled)
        assertTrue(out.ring.pixels.all { it == 0 })
    }

    @Test fun volumeFeedbackCannotLightADisabledModeOrOffMode() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        engine.setModeRingEnabled(QuasarMode.CLOCK, false)
        engine.drawCustomRing(RingFrame().apply { pixels.fill(0xFFFFFF) })
        engine.tick(LocalTime.NOON)
        assertTrue(out.ring.pixels.all { it == 0 })
        engine.setMode(QuasarMode.OFF)
        engine.drawCustomRing(RingFrame().apply { pixels.fill(0xFFFFFF) })
        assertTrue(out.ring.pixels.all { it == 0 })
    }

    @Test fun legacyGlobalToggleStillUpdatesBothModes() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        engine.setRingEnabled(false)
        assertFalse(engine.clockRingEnabled)
        assertFalse(engine.visualizerRingEnabled)
        engine.setRingEnabled(true)
        assertTrue(engine.clockRingEnabled)
        assertTrue(engine.visualizerRingEnabled)
    }
}
