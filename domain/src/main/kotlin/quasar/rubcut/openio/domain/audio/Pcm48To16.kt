package quasar.rubcut.openio.domain.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Continuous mono PCM16 48 -> 16 kHz conversion. One instance per capture stream. */
class Pcm48To16 {
    private val history = ShortArray(TAPS)
    private var next = 0
    private var phase = 0

    /** Consume only [count] valid samples; partial groups carry into the next call. */
    fun process(input: ShortArray, count: Int = input.size): ShortArray {
        require(count in 0..input.size)
        val output = ShortArray(((phase + count.toLong()) / FACTOR).toInt())
        var written = 0
        for (i in 0 until count) {
            history[next] = input[i]
            if (++next == TAPS) next = 0
            if (++phase != FACTOR) continue
            phase = 0
            var index = if (next == 0) TAPS - 1 else next - 1
            var value = 0.0
            for (coefficient in coefficients) {
                value += coefficient * history[index]
                if (--index < 0) index = TAPS - 1
            }
            output[written++] = value.roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return output
    }

    /** Drop both the FIR tail and partial sample group at a stream/gate boundary. */
    fun reset() {
        history.fill(0)
        next = 0
        phase = 0
    }

    companion object {
        const val CAPTURE_RATE = 48_000
        const val OUTPUT_RATE = 16_000
        private const val FACTOR = CAPTURE_RATE / OUTPUT_RATE
        private const val TAPS = 63
        private const val CUTOFF_HZ = 6_500.0

        // Symmetric Hamming-windowed sinc, normalized to unity DC gain.
        // Filter before decimation; the 31-frame group delay is about 0.65 ms.
        private val coefficients = DoubleArray(TAPS) { i ->
            val offset = i - (TAPS - 1) / 2
            val cutoff = CUTOFF_HZ / CAPTURE_RATE
            val sinc = if (offset == 0) 2 * cutoff else sin(2 * PI * cutoff * offset) / (PI * offset)
            sinc * (0.54 - 0.46 * cos(2 * PI * i / (TAPS - 1)))
        }.also { taps ->
            val sum = taps.sum()
            for (i in taps.indices) taps[i] /= sum
        }
    }
}
