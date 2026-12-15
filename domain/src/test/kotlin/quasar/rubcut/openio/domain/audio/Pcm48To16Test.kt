package quasar.rubcut.openio.domain.audio

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Pcm48To16Test {
    @Test fun arbitraryReadSplitsMatchOneContinuousBlock() {
        val random = Random(48_016)
        val input = ShortArray(48_002) { random.nextInt(-20_000, 20_001).toShort() }
        val expected = Pcm48To16().process(input)
        val converter = Pcm48To16()
        val actual = ArrayList<Short>()
        var offset = 0
        while (offset < input.size) {
            val count = minOf(random.nextInt(1, 998), input.size - offset)
            actual.addAll(converter.process(input.copyOfRange(offset, offset + count)).toList())
            assertTrue(converter.process(shortArrayOf()).isEmpty())
            offset += count
        }
        assertArrayEquals(expected, actual.toShortArray())
    }

    @Test fun everyPartialReadProducesExactlyOneSamplePerThreeInputs() {
        val converter = Pcm48To16()
        val chunks = intArrayOf(1, 2, 7, 64, 511, 3, 1024, 5)
        var consumed = 0
        var produced = 0
        var chunk = 0
        while (consumed < Pcm48To16.CAPTURE_RATE) {
            val count = minOf(chunks[chunk++ % chunks.size], Pcm48To16.CAPTURE_RATE - consumed)
            val output = converter.process(ShortArray(count))
            assertEquals((consumed + count) / 3 - consumed / 3, output.size)
            consumed += count
            produced += output.size
        }
        assertEquals(Pcm48To16.OUTPUT_RATE, produced)
        assertTrue(converter.process(shortArrayOf(0)).isEmpty())
        assertTrue(converter.process(shortArrayOf(0)).isEmpty())
        assertEquals(1, converter.process(shortArrayOf(0)).size)
    }

    @Test fun onlyValidReadPrefixIsConsumedAndInputIsUnchanged() {
        val input = ShortArray(1024) { if (it < 97) (it * 173 - 8_000).toShort() else Short.MAX_VALUE }
        val original = input.copyOf()
        val converter = Pcm48To16()
        val reference = Pcm48To16()
        assertArrayEquals(reference.process(input.copyOf(97)), converter.process(input, 97))
        assertTrue(converter.process(input, 0).isEmpty())
        assertArrayEquals(reference.process(ShortArray(200)), converter.process(ShortArray(200)))
        assertArrayEquals(original, input)
    }

    @Test fun resetDropsAudibleHistoryAndPartialSampleGroup() {
        val converter = Pcm48To16()
        converter.process(ShortArray(197) { 12_000 }) // nonzero tail and two pending inputs
        converter.reset()
        assertTrue(converter.process(shortArrayOf(0, 0)).isEmpty())
        assertArrayEquals(shortArrayOf(0), converter.process(shortArrayOf(0)))
        assertTrue(converter.process(ShortArray(999)).all { it == 0.toShort() })
    }

    @Test fun resetAndUnmuteStartLikeANewStream() {
        val converter = Pcm48To16()
        converter.process(tone(1_000.0, 2_000))
        converter.reset() // mute
        converter.process(ShortArray(107))
        converter.reset() // unmute
        val fresh = tone(4_000.0, 997)
        assertArrayEquals(Pcm48To16().process(fresh), converter.process(fresh))
    }

    @Test fun dcGainIsUnityWithoutFullScaleWraparound() {
        for (level in listOf(10_000, -10_000, Short.MAX_VALUE.toInt(), Short.MIN_VALUE.toInt())) {
            val output = Pcm48To16().process(ShortArray(960) { level.toShort() })
            assertTrue("DC level $level", output.drop(32).all { it.toInt() == level })
        }
    }

    @Test fun inbandTonesRetainAmplitude() {
        for (frequency in listOf(1_000.0, 4_000.0)) {
            val output = Pcm48To16().process(tone(frequency))
            val gain = rms(output, 128) / (AMPLITUDE / sqrt(2.0))
            assertEquals("gain at $frequency Hz", 1.0, gain, 0.02)
        }
    }

    @Test fun stopbandTonesAreFilteredBeforeTheyCanAlias() {
        val passRms = rms(Pcm48To16().process(tone(1_000.0)), 128)
        for (frequency in listOf(9_000.0, 12_000.0, 18_000.0)) {
            val output = Pcm48To16().process(tone(frequency))
            val ratio = rms(output, 128) / passRms
            assertTrue("alias ratio at $frequency Hz: $ratio", ratio < 0.0032) // at least 50 dB down
        }
    }

    private fun tone(frequency: Double, count: Int = Pcm48To16.CAPTURE_RATE): ShortArray =
        ShortArray(count) { i ->
            (AMPLITUDE * sin(2 * PI * frequency * i / Pcm48To16.CAPTURE_RATE)).roundToInt().toShort()
        }

    private fun rms(input: ShortArray, skip: Int): Double =
        sqrt(input.drop(skip).sumOf { it.toDouble() * it } / (input.size - skip))

    companion object {
        private const val AMPLITUDE = 12_000.0
    }
}
