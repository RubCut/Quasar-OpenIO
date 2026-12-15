package quasar.rubcut.openio.domain.audio

import kotlin.math.sqrt

/** RMS helper for unsigned 8-bit PCM waveforms, such as Android Visualizer output. */
object Pcm8Signal {
    private const val QUIET_DITHER_FLOOR = 0.012

    /** Removes the unsigned PCM midpoint/DC component and rejects quantization dither. */
    fun rms(waveform: ByteArray): Double {
        if (waveform.isEmpty()) return 0.0
        val mean = waveform.sumOf { (it.toInt() and 0xFF).toDouble() } / waveform.size
        val ac = sqrt(
            waveform.sumOf {
                val centered = (it.toInt() and 0xFF) - mean
                centered * centered
            } / waveform.size,
        ) / 128.0
        return if (ac > QUIET_DITHER_FLOOR) ac else 0.0
    }
}
