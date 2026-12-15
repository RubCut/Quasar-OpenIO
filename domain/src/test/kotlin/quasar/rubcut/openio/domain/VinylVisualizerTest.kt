package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.audio.BassBeatDetector
import quasar.rubcut.openio.domain.model.AudioChunk
import quasar.rubcut.openio.domain.model.QuasarMode
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput
import quasar.rubcut.openio.domain.render.GifAnimation
import quasar.rubcut.openio.domain.render.SpectrogramStyle
import quasar.rubcut.openio.domain.render.VinylRenderer
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

class VinylVisualizerTest {
    /** Match Visualizer's overlapping 1024/44.1k snapshots resampled to 16k. */
    private fun block(nowMs: Long, bpm: Double = 120.0, hz: Double = 70.0, sustained: Boolean = false): ShortArray =
        ShortArray(371) { i ->
            val ms = nowMs - (370 - i) * 1000.0 / 16_000
            val period = 60_000.0 / bpm
            val age = (ms % period + period) % period
            val envelope = if (sustained) 0.5 else if (age < 95.0) 0.6 * exp(-age / 45.0) else 0.0
            (sin(2.0 * PI * hz * ms / 1000.0) * envelope * 32767.0).toInt().toShort()
        }

    @Test fun countsBassAttacksRatherThanCyclesAndRejectsTrebleDcAndSilence() {
        for (bpm in listOf(60.0, 120.0, 180.0, 240.0, 300.0)) {
            val detector = BassBeatDetector()
            val hits = (0L until 3000L step 20).filter { detector.observe(block(it, bpm), 16_000, it) }
            assertEquals("$bpm BPM: $hits", (bpm / 20.0).toInt(), hits.size)
        }
        for (hz in listOf(1000.0, 4000.0)) {
            val detector = BassBeatDetector()
            assertFalse((0L until 3000L step 20).any { detector.observe(block(it, hz = hz), 16_000, it) })
        }
        val detector = BassBeatDetector()
        assertFalse(detector.observe(ShortArray(371), 16_000, 0))
        assertFalse(detector.observe(ShortArray(371) { 6000 }, 16_000, 20))
        assertFalse(detector.observe(ShortArray(0), 0, 40))
        val sustained = BassBeatDetector()
        assertEquals(1, (0L until 3000L step 20).count {
            sustained.observe(block(it, sustained = true), 16_000, it)
        })
    }

    @Test fun firstSecondMeasuresSilentlyThenTempoControlsRotationAndBassControlsZoom() {
        for (bpm in listOf(60.0, 120.0, 180.0, 240.0, 300.0)) {
            val renderer = VinylRenderer()
            renderer.reset(0)
            for (ms in 0L until 1000L step 20) {
                renderer.observe(block(ms, bpm), 16_000, ms)
                val state = renderer.state(ms)
                assertTrue(state.measuring)
                assertNull(state.bpm)
                assertEquals(VinylRenderer.NORMAL_RPM, state.rpm, 0.001)
                assertEquals(1.0, state.zoom, 0.0)
            }
            val estimated = renderer.state(1000)
            assertFalse(estimated.measuring)
            assertEquals(bpm, estimated.bpm!!, 6.0) // capture is sampled every 20 ms
            assertEquals(VinylRenderer.NORMAL_RPM * estimated.bpm!! / 120.0, estimated.rpm, 0.001)
        }
        val renderer = VinylRenderer()
        renderer.reset(0)
        for (ms in 0L..980L step 20) renderer.observe(block(ms), 16_000, ms)
        for (ms in 1000L..1020L step 20) renderer.observe(block(ms), 16_000, ms)
        assertTrue(renderer.state(1020).zoom > 1.2)
        assertTrue(renderer.state(1100).zoom in 1.0..1.1)
        assertEquals(1.0, renderer.state(1260).zoom, 0.0)
        val before = renderer.state(1300).angle
        val after = renderer.state(1400).angle
        assertEquals(100.0 * VinylRenderer.NORMAL_RPM * 2.0 * PI / 60_000.0, after - before, 0.001)
    }

    @Test fun noBassKeepsNormalRotationAndResetDiscardsPreviousTempoAndKick() {
        val renderer = VinylRenderer()
        renderer.reset(0)
        for (ms in 0L..1240L step 20) renderer.observe(block(ms, 240.0), 16_000, ms)
        assertTrue(renderer.state(1240).rpm > VinylRenderer.NORMAL_RPM)
        renderer.reset(2000)
        for (ms in 2000L..2980L step 20) {
            renderer.observe(block(ms, 60.0), 16_000, ms)
            assertTrue(renderer.state(ms).measuring)
            assertEquals(1.0, renderer.state(ms).zoom, 0.0)
        }
        assertEquals(60.0, renderer.state(3000).bpm!!, 0.001)
        renderer.reset(4000)
        val frame = renderer.render(4000)
        val rotated = renderer.render(4500)
        assertFalse(frame.pixels.contentEquals(rotated.pixels))
        val silent = renderer.state(5100)
        assertFalse(silent.measuring)
        assertNull(silent.bpm)
        assertEquals(1.0, silent.zoom, 0.0)
        assertEquals(VinylRenderer.NORMAL_RPM, silent.rpm, 0.001)
        assertTrue(frame.pixels.any { it != 0 })
        assertTrue(frame.pixels.all { (it and 255) == (it shr 8 and 255) && (it and 255) == (it shr 16 and 255) })
    }

    private class Output : ScreenOutput, RingOutput {
        val frames = mutableListOf<ScreenFrame>()
        override fun drawScreen(frame: ScreenFrame): Boolean { frames.add(frame.copy()); return true }
        override fun drawRing(frame: RingFrame) = true
    }

    @Test fun engineAnimatesWithoutPcmResetsOnResumeAndPreservesFeedbackAndClock() {
        var now = 1_000_000_000L
        val output = Output()
        val engine = QuasarEngine(output, output, nanoTime = { now })
        engine.setScopeStyle(SpectrogramStyle.VINYL)
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.setPlaybackActive(true)
        repeat(60) {
            engine.onAudioChunk(AudioChunk(block(it * 20L), 16_000, now / 1_000_000))
            engine.scopeTick()
            now += 20_000_000
        }
        assertFalse(engine.vinylState!!.measuring)
        assertEquals(120.0, engine.vinylState!!.bpm!!, 0.001)
        output.frames.clear()
        repeat(25) { now += 20_000_000; engine.scopeTick() }
        assertEquals(25, output.frames.size)
        assertFalse(output.frames.first().pixels.contentEquals(output.frames.last().pixels))
        engine.setPlaybackActive(false)
        now += 2_000_000_000
        engine.setPlaybackActive(true)
        assertTrue(engine.vinylState!!.measuring)
        assertEquals(0, engine.vinylState!!.beats)
        assertEquals(1.0, engine.vinylState!!.zoom, 0.0)
        val overlay = GifAnimation(25, 16, List(500) { GifAnimation.Frame(IntArray(400) { 0x888888 }, 20) }, false)
        engine.showVolumeFeedback(overlay, 25, rotary = true)
        now += 20_000_000
        engine.scopeTick()
        assertTrue(output.frames.last().pixels.all { it == 0x888888 })
        engine.setMode(QuasarMode.CLOCK)
        val clock = output.frames.last().pixels.copyOf()
        assertTrue(clock.any { it != 0 })
        repeat(100) {
            now += 10_000_000
            engine.onAudioChunk(AudioChunk(block(it * 10L), 16_000, now / 1_000_000))
            engine.scopeTick()
            assertArrayEquals(clock, output.frames.last().pixels)
        }
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        assertTrue(engine.vinylState!!.measuring)
        assertEquals(0, engine.vinylState!!.beats)
    }
}
