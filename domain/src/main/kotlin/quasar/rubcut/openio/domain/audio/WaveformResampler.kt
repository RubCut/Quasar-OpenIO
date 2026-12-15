package quasar.rubcut.openio.domain.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/** Band-limited waveform sampling for capture conversion and the LED trace. */
class WaveformResampler(val sourceSize: Int, val targetSize: Int) {
    private class Kernel(val first: Int, val weights: FloatArray)

    init {
        require(sourceSize > 0 && targetSize > 0) { "waveform sizes must be positive" }
    }

    // Cache the kernels: capture and display reuse the same sizes every frame.
    // Four lobes of a windowed sinc retain the bass shape while rejecting
    // frequencies that would fold into a false, slower wave on 25 columns.
    private val kernels = Array(targetSize) { x ->
        val step = sourceSize.toDouble() / targetSize
        val cutoff = min(1.0, 1.0 / step)
        val center = (x + 0.5) * step - 0.5
        val radius = LOBES / cutoff
        val first = ceil(center - radius).toInt().coerceAtLeast(0)
        val last = floor(center + radius).toInt().coerceAtMost(sourceSize - 1)
        val weights = FloatArray(last - first + 1)
        var total = 0.0
        for (i in weights.indices) {
            val distance = (first + i - center) * cutoff
            val weight = if (abs(distance) >= LOBES) 0.0 else sinc(distance) * sinc(distance / LOBES)
            weights[i] = weight.toFloat()
            total += weight
        }
        for (i in weights.indices) weights[i] = (weights[i] / total).toFloat()
        Kernel(first, weights)
    }

    fun resample(samples: ShortArray, offset: Int = 0): FloatArray {
        require(offset >= 0 && offset + sourceSize <= samples.size) { "waveform window exceeds samples" }
        return FloatArray(targetSize) { x ->
            val kernel = kernels[x]
            var value = 0f
            for (i in kernel.weights.indices) {
                value += samples[offset + kernel.first + i] * kernel.weights[i]
            }
            value
        }
    }

    private fun sinc(x: Double): Double = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)

    private companion object {
        const val LOBES = 4.0
    }
}
