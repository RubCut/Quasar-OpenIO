package quasar.rubcut.openio.domain.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class WaveformResamplerTest {
    @Test
    fun preservesLevelWhenCaptureAndDisplayChangeSampleCount() {
        for ((sourceSize, targetSize) in listOf(1024 to 341, 320 to 25, 1 to 25)) {
            val result = WaveformResampler(sourceSize, targetSize).resample(ShortArray(sourceSize) { 12_000 })
            assertEquals(targetSize, result.size)
            assertTrue("resampling must not normalise the signal", result.all { abs(it - 12_000f) < 1f })
        }
    }

    @Test
    fun rejectsUltrasonicContentBeforeConvertingCaptureTo16kHz() {
        val sampler = WaveformResampler(1024, 341)
        val bass = sampler.resample(tone(1024, 48_000, 200.0))
        val ultrasonic = sampler.resample(tone(1024, 48_000, 18_000.0))
        assertTrue("capture decimation must not fold 18 kHz into the waveform", rms(ultrasonic) < rms(bass) * 0.03)
    }

    @Test
    fun keepsBassWhileRejectingFalseSlowWavesOnTheLedPanel() {
        val sampler = WaveformResampler(320, 25)
        val bass = sampler.resample(tone(320, 16_000, 100.0))
        val treble = sampler.resample(tone(320, 16_000, 3000.0))
        assertTrue("a bass cycle must retain its amplitude", rms(bass) > 18_000 * 0.6)
        assertTrue("treble must not alias into a large bass-shaped curve", rms(treble) < rms(bass) * 0.05)
    }

    @Test
    fun windowOffsetDoesNotMixInOlderAudio() {
        val sampler = WaveformResampler(320, 25)
        val padded = ShortArray(640) { if (it < 320) -20_000 else 10_000 }
        assertTrue(sampler.resample(padded, 320).all { abs(it - 10_000f) < 1f })
    }

    private fun tone(size: Int, rate: Int, frequency: Double) = ShortArray(size) {
        (sin(2 * PI * frequency * it / rate) * 18_000).toInt().toShort()
    }

    private fun rms(samples: FloatArray): Double {
        // Discard the finite-window boundaries when measuring filter rejection.
        val interior = samples.sliceArray(4 until samples.size - 4)
        return sqrt(interior.sumOf { it.toDouble() * it } / interior.size)
    }
}
