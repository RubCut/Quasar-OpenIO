package quasar.rubcut.openio.domain

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import quasar.rubcut.openio.domain.audio.Pcm
import quasar.rubcut.openio.domain.audio.ScopeBand
import quasar.rubcut.openio.domain.model.AudioChunk
import quasar.rubcut.openio.domain.model.QuasarMode
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput
import quasar.rubcut.openio.domain.render.OscilloscopeRenderer
import quasar.rubcut.openio.domain.render.SpectrogramStyle

class OscilloscopeTest {
    private class Output : ScreenOutput, RingOutput {
        val frames = mutableListOf<ScreenFrame>()
        override fun drawScreen(frame: ScreenFrame): Boolean { frames.add(frame.copy()); return true }
        override fun drawRing(frame: RingFrame) = true
    }

    @Test
    fun fullMixUsesFurnaces20msTimeBaseAtEachSampleRate() {
        assertEquals(320, ScopeBand.FULL.windowSamples(16_000))
        assertEquals(960, ScopeBand.FULL.windowSamples(48_000))
    }

    @Test
    fun quietPassagesStaySmallerThanLoudPassages() {
        val renderer = OscilloscopeRenderer()
        val quiet = renderer.render(Pcm.sineTone(100.0, 16_000, 40, 0.2))
        val loud = renderer.render(Pcm.sineTone(100.0, 16_000, 40, 0.8))
        assertTrue("the scope must preserve changes in level", verticalSpan(loud) > verticalSpan(quiet) * 2)
    }

    @Test
    fun engineDisplaysTheLatest20msWithoutShorteningTheFullBand() {
        val out = Output()
        val engine = QuasarEngine(out, out)
        val samples = Pcm.sineTone(100.0, 16_000, 40, 0.8)
        engine.onAudioChunk(AudioChunk(samples, 16_000, 1000))
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.scopeTick()
        val expected = OscilloscopeRenderer().render(samples, 320)
        assertArrayEquals(expected.pixels, out.frames.last().pixels)
    }

    @Test
    fun displayTickBetweenCapturePollsDoesNotInventSilence() {
        var now = 1_000_000_000L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.setScopeSmooth(0)
        engine.setScopeFps(50)
        engine.onAudioChunk(AudioChunk(Pcm.sineTone(100.0, 16_000, 40, 0.8), 16_000, 1000))
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.scopeTick()
        val audioFrame = out.frames.last().pixels.copyOf()
        out.frames.clear()

        now += 20_000_000L
        engine.scopeTick()
        assertTrue("fresh capture must stay on screen between polls", out.frames.isEmpty())
        assertArrayEquals(audioFrame, engine.snapshotFrame().pixels)

        now += 200_000_000L
        engine.scopeTick()
        assertEquals("a genuinely stalled capture must return to the flat line", 25,
            out.frames.last().pixels.count { it != 0 })
    }

    private fun verticalSpan(frame: ScreenFrame): Int {
        val rows = frame.pixels.indices.filter { frame.pixels[it] != 0 }.map { it / frame.width }
        return rows.max() - rows.min()
    }

    @Test fun smallTimerJitterDoesNotLoseEveryOtherFrame() {
        var now = 1_000_000_000L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        val samples = Pcm.sineTone(100.0, 16_000, 20, 0.8)
        // An alternating 1 ms scheduling delay used to reject the following
        // on-time wakeup (19 ms since the previous frame), losing 1/3 of frames.
        repeat(100) { tick ->
            now = 1_000_000_000L + (tick * 10L + if (tick % 4 == 2) 1 else 0) * 1_000_000L
            if (tick % 2 == 0) engine.onAudioChunk(AudioChunk(samples, 16_000, now / 1_000_000L))
            engine.scopeTick()
        }
        assertEquals(50, out.frames.size)
    }

    @Test fun capturePhaseJitterDoesNotConsumeAnEmptyDisplaySlot() {
        for (style in listOf(SpectrogramStyle.WAVE_TRACE, SpectrogramStyle.PADS)) {
            val out = Output()
            var now = 1_000_000_000L
            val engine = QuasarEngine(out, out, nanoTime = { now })
            engine.setScopeStyle(style)
            engine.setScopeFps(50)
            engine.setMode(QuasarMode.OSCILLOSCOPE)
            out.frames.clear()
            val samples = Pcm.sineTone(100.0, 16_000, 32, 0.7)
            val capturePhase = intArrayOf(0, 1, 0, 0, 1, 0, 1, 0)
            val frameTimes = mutableListOf<Int>()
            for (ms in 0..10_000) {
                now = 1_000_000_000L + ms * 1_000_000L
                if (ms % 20 == capturePhase[(ms / 20) % capturePhase.size]) {
                    engine.onAudioChunk(AudioChunk(samples, 16_000, ms.toLong()))
                }
                if (ms % 10 == 0) {
                    val previous = out.frames.size
                    engine.scopeTick()
                    if (out.frames.size != previous) frameTimes.add(ms)
                }
            }
            assertTrue("${style.id}: ${frameTimes.size} frames", frameTimes.size >= 499)
            assertTrue("${style.id}: capture gaps", frameTimes.zipWithNext().all { (a, b) -> b - a <= 30 })
            assertTrue("${style.id}: reported FPS ${engine.scopeFpsActual}", engine.scopeFpsActual in 49..50)
        }
    }

    @Test fun stoppingAStockVisualizerPublishesClockBeforeAnyFurtherTimerTick() {
        val out = Output()
        var now = 1_000_000_000L
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.setScopeStyle(SpectrogramStyle.PADS)
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.onAudioChunk(AudioChunk(Pcm.sineTone(100.0, 16_000, 32, 0.7), 16_000, 1000))
        engine.scopeTick()
        engine.setMode(QuasarMode.CLOCK)
        assertTrue("clock must appear immediately", out.frames.last().pixels.any { it != 0 })
        val clock = out.frames.last().pixels.copyOf()
        repeat(100) {
            now += 10_000_000L
            engine.onAudioChunk(AudioChunk(ShortArray(320), 16_000, now / 1_000_000))
            engine.scopeTick()
            assertArrayEquals("late silence cannot blank the clock", clock, out.frames.last().pixels)
        }
    }

    @Test fun longStallDoesNotReplayAnAccumulatedFrameBacklog() {
        var now = 1_000_000_000L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        val samples = Pcm.sineTone(100.0, 16_000, 20, 0.8)
        engine.onAudioChunk(AudioChunk(samples, 16_000, 1000))
        engine.scopeTick()
        now += 500_000_000L
        repeat(10) {
            engine.onAudioChunk(AudioChunk(samples, 16_000, now / 1_000_000L))
            engine.scopeTick()
        }
        assertEquals(2, out.frames.size)
        now += 20_000_000L
        engine.scopeTick()
        assertEquals(3, out.frames.size)
    }
}
