package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.audio.Pcm
import quasar.rubcut.openio.domain.model.*
import quasar.rubcut.openio.domain.port.*
import quasar.rubcut.openio.domain.render.*

class SpectrogramSelectionTest {
    private class Output : ScreenOutput, RingOutput {
        var screen = ScreenFrame()
        override fun drawScreen(frame: ScreenFrame): Boolean { screen = frame.copy(); return true }
        override fun drawRing(frame: RingFrame) = true
    }

    @Test fun selectedStockStyleReachesTheRendererAndReturningRestoresFurnace() {
        val out = Output()
        val styles = mutableListOf<SpectrogramStyle>()
        val source = object : StockFrameSource {
            override fun render(style: SpectrogramStyle, levels: FloatArray): FloatArray {
                styles.add(style)
                return FloatArray(400) { if (it == 0) 1f else 0f }
            }
        }
        val engine = QuasarEngine(out, out, stockFrames = source)
        val samples = Pcm.sineTone(100.0, 16_000, 40, 0.7)
        engine.onAudioChunk(AudioChunk(samples, 16_000, 1000))
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.scopeTick()
        val original = out.screen.pixels.copyOf()
        for (style in SpectrogramStyle.entries.filter { it.kind !in setOf(SpectrogramStyle.Kind.TRACE, SpectrogramStyle.Kind.VINYL, SpectrogramStyle.Kind.RANDOM) }) {
            engine.setScopeStyle(style)
            assertEquals(style, styles.last())
            assertEquals(style, engine.scopeStyle)
            assertEquals(1, out.screen.pixels.count { it != 0 })
        }
        engine.setScopeStyle(SpectrogramStyle.WAVE_TRACE)
        assertArrayEquals(original, out.screen.pixels)
    }

    @Test fun automaticSelectionChangesAfter12SecondsWithoutRepeatingCurrentStyle() {
        var now = 1_000_000_000L
        val selected = mutableListOf<SpectrogramStyle>()
        val renderer = SpectrogramRenderer(stock = object : StockFrameSource {
            override fun render(style: SpectrogramStyle, levels: FloatArray): FloatArray {
                selected.add(style)
                return FloatArray(400)
            }
        }, nanoTime = { now })
        repeat(15) {
            renderer.render(ShortArray(512), SpectrogramStyle.RANDOM)
            val current = selected.last()
            now += 11_000_000_000L
            renderer.render(ShortArray(512), SpectrogramStyle.RANDOM)
            assertEquals(current, selected.last())
            now += 1_000_000_000L
            renderer.render(ShortArray(512), SpectrogramStyle.RANDOM)
            assertNotEquals(current, selected.last())
        }
        assertFalse(selected.contains(SpectrogramStyle.WAVE_TRACE))
    }

    @Test fun staleMusicDecaysToBlackAndVolumeFeedbackStillOverridesStockRendering() {
        var now = 1_000_000_000L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.setScopeStyle(SpectrogramStyle.BARS_BOTTOM)
        engine.onAudioChunk(AudioChunk(Pcm.sineTone(440.0, 16_000, 40, 0.5), 16_000, 1000))
        engine.setMode(QuasarMode.OSCILLOSCOPE)
        engine.scopeTick()
        assertTrue(out.screen.pixels.any { it != 0 })
        val gif = GifAnimation(25, 16, List(500) { GifAnimation.Frame(IntArray(400) { 0x888888 }, 20) }, false)
        engine.showVolumeFeedback(gif, 25, rotary = true)
        now += 20_000_000L
        engine.scopeTick()
        assertTrue(out.screen.pixels.all { it == 0x888888 })
        now += 3_000_000_000L
        repeat(60) { now += 20_000_000L; engine.scopeTick() }
        assertTrue(out.screen.pixels.all { it == 0 })
    }

    @Test fun spectrumRetainsLevelDifferencesInsteadOfClippingOrdinaryMusic() {
        fun frame(amplitude: Double) = SpectrogramRenderer().render(
            Pcm.sineTone(440.0, 16_000, 32, amplitude), SpectrogramStyle.BARS_BOTTOM)
        assertTrue(frame(0.5).pixels.count { it != 0 } > frame(0.01).pixels.count { it != 0 })
    }
}
