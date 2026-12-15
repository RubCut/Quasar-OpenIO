package quasar.rubcut.openio.domain.audio

import kotlin.math.exp
import kotlin.math.sqrt

/** Detects bass attacks, not the individual oscillations of a bass note. */
class BassBeatDetector {
    private var average = 0.0
    private var peak = 0.0
    private var armed = true
    private var previousMs: Long? = null
    private var lastBeatMs: Long? = null

    fun reset() {
        average = 0.0
        peak = 0.0
        armed = true
        previousMs = null
        lastBeatMs = null
    }

    fun observe(samples: ShortArray, sampleRate: Int, nowMs: Long): Boolean {
        if (samples.size < 32 || sampleRate <= 0) return false
        // Capture provides overlapping waveform snapshots. Independent Hann
        // windows avoid treating their repeated samples as a continuous stream.
        val count = minOf(samples.size, FFT_SIZE)
        val offset = samples.size - count
        var mean = 0.0
        for (i in offset until samples.size) mean += samples[i]
        mean /= count
        // A DC offset in the unsigned 8-bit source must not count as bass.
        val window = ShortArray(count) { (samples[offset + it] - mean).toInt().coerceIn(-32768, 32767).toShort() }
        val spectrum = Fft.magnitude(window, FFT_SIZE)
        val binHz = sampleRate.toDouble() / FFT_SIZE
        var power = 0.0
        var totalPower = 0.0
        for (bin in 1 until spectrum.size) {
            val binPower = spectrum[bin].toDouble() * spectrum[bin]
            totalPower += binPower
            if (bin * binHz in 30.0..190.0) power += binPower
        }
        val energy = sqrt(power) * 2.0 / window.size
        val dt = (previousMs?.let { nowMs - it } ?: 20L).coerceIn(1L, 250L)
        previousMs = nowMs
        if (!armed) peak = maxOf(peak, energy)
        if (energy < maxOf(NOISE_FLOOR, peak * 0.65)) armed = true
        // A sharp treble attack leaks a little energy into bass in a short
        // window. Require a meaningful bass share before accepting the onset.
        val onset = armed && power > totalPower * 0.12 && energy > NOISE_FLOOR && energy > average * 1.8 &&
            (lastBeatMs?.let { nowMs - it >= MIN_BEAT_MS } ?: true)
        if (onset) {
            lastBeatMs = nowMs
            peak = energy
            armed = false
        }
        average += (energy - average) * (1.0 - exp(-dt / 180.0))
        return onset
    }

    companion object {
        private const val FFT_SIZE = 512
        private const val NOISE_FLOOR = 0.0015
        private const val MIN_BEAT_MS = 180L
    }
}
