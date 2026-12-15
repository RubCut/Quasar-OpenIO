package quasar.rubcut.openio.domain.render

import quasar.rubcut.openio.domain.audio.WaveformResampler
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Minimal visualiser: one thin waveform trace on a pure black background, no
 * grid, no centre line, no labels.
 *
 * Like Furnace's main output scope, this shows a fixed 20 ms window at a
 * fixed vertical zoom, with band-limited resampling to the display width.
 * Quiet passages stay smaller instead of being normalised to full height.
 * Every pixel of the connected trace has the same colour and opacity.
 *
 * The sweep is free-running, like Furnace with its optional trigger off.
 *
 * With no signal the screen shows a straight horizontal line through the
 * centre instead of going completely black.
 */
class OscilloscopeRenderer(
    private val background: Int = 0x000000,
    private val waveColor: Int = 0xFFFFFF,
) {
    /** Last full-amplitude trace, kept so silence can fade it out smoothly. */
    private var lastValues: FloatArray? = null
    private var lastDrawMs = 0L
    private var resampler: WaveformResampler? = null

    /** Fade-out time after the signal disappears; 0 restores the instant line. */
    @Volatile
    var smoothMs: Int = 0
        private set

    /** True while the trace is still visibly fading after the last audio. */
    @Volatile
    var isDecaying: Boolean = false
        private set

    fun setSmoothMs(value: Int) {
        smoothMs = value.coerceIn(0, MAX_SMOOTH_MS)
        if (smoothMs == 0) reset()
    }

    /** Drops the retained trace, e.g. when the visualiser is re-entered. */
    fun reset() {
        lastValues = null
        isDecaying = false
    }

    fun render(
        samples: ShortArray,
        windowSamples: Int = DEFAULT_WINDOW,
        sensitivity: Float = 1f,
    ): ScreenFrame {
        val frame = ScreenFrame()
        frame.clear(background)
        val width = frame.width
        val height = frame.height
        val centerY = height / 2
        if (samples.isEmpty()) {
            drawStill(frame, centerY)
            return frame
        }

        val gain = sensitivity.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY)
        val n = if (windowSamples > 0) minOf(windowSamples, samples.size) else samples.size
        val offset = samples.size - n
        val amplitude = (height / 2 - 1).coerceAtLeast(1)

        var rawPeak = 0
        for (i in offset until samples.size) {
            val magnitude = abs(samples[i].toInt())
            if (magnitude > rawPeak) rawPeak = magnitude
        }
        // Silence (or the loopback's digital dither) fades the previous trace
        // instead of snapping to a straight line.
        if (rawPeak < SILENCE_PEAK) {
            drawStill(frame, centerY)
            return frame
        }

        val sampler = resampler?.takeIf { it.sourceSize == n && it.targetSize == width }
            ?: WaveformResampler(n, width).also { resampler = it }
        val values = sampler.resample(samples, offset)
        for (x in values.indices) values[x] = (values[x] * gain).coerceIn(-32768f, 32767f)
        drawValues(frame, values, centerY, amplitude)
        lastValues = values
        lastDrawMs = nowMs()
        isDecaying = false
        return frame
    }

    private fun drawStill(frame: ScreenFrame, centerY: Int) {
        val base = lastValues
        val fade = smoothMs
        if (base == null || fade <= 0) {
            lastValues = null
            isDecaying = false
            drawFlatLine(frame, centerY)
            return
        }
        val elapsed = nowMs() - lastDrawMs
        val factor = 1f - elapsed.toFloat() / fade
        if (factor <= 0.01f) {
            lastValues = null
            isDecaying = false
            drawFlatLine(frame, centerY)
            return
        }
        val amplitude = (frame.height / 2 - 1).coerceAtLeast(1)
        val values = FloatArray(base.size) { base[it] * factor }
        drawValues(frame, values, centerY, amplitude)
        isDecaying = true
    }

    private fun drawValues(frame: ScreenFrame, values: FloatArray, centerY: Int, amplitude: Int) {
        val height = frame.height
        var prevY = -1
        for (x in values.indices) {
            val value = values[x].coerceIn(-32768f, 32767f)
            val y = (centerY - (value * amplitude / 32768.0)).roundToInt().coerceIn(0, height - 1)
            if (prevY < 0) frame.set(x, y, waveColor)
            else drawSegment(frame, x - 1, prevY, x, y)
            prevY = y
        }
    }

    /** Rasterise the sloped segment across both columns, rather than a bar at its right edge. */
    private fun drawSegment(frame: ScreenFrame, x0: Int, y0: Int, x1: Int, y1: Int) {
        var x = x0
        var y = y0
        val dx = x1 - x0
        val dy = -abs(y1 - y0)
        val sy = if (y0 < y1) 1 else -1
        var error = dx + dy
        while (true) {
            frame.set(x, y, waveColor)
            if (x == x1 && y == y1) return
            val twiceError = 2 * error
            if (twiceError >= dy) { error += dy; x++ }
            if (twiceError <= dx) { error += dx; y += sy }
        }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    private fun drawFlatLine(frame: ScreenFrame, y: Int) {
        for (x in 0 until frame.width) frame.set(x, y, waveColor)
    }

    fun renderRing(samples: ShortArray, color: Int = 0xFFFFFF, sensitivity: Float = 1f): RingFrame {
        val ring = RingFrame()
        if (samples.isEmpty()) return ring
        var sum = 0.0
        for (s in samples) {
            val v = s.toDouble()
            sum += v * v
        }
        val rms = sqrt(sum / samples.size) / 32768.0 *
            sensitivity.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY) * RING_GAIN
        return renderRingRms(rms, ring.size, color)
    }

    fun renderRingRms(rms: Double, size: Int = RingFrame.DEFAULT_SIZE, color: Int = 0xFFFFFF): RingFrame {
        val ring = RingFrame(size)
        val level = (rms.coerceIn(0.0, 1.0) * size).roundToInt().coerceIn(0, size)
        if (level == 0) return ring
        for (i in 0 until level) {
            val fade = 1f - (i.toFloat() / size) * 0.55f
            ring.set(i, ColorUtil.scale(color, fade))
        }
        return ring
    }

    companion object {
        const val MIN_SENSITIVITY = 0.25f
        const val MAX_SENSITIVITY = 8f

        /** Furnace's default main-scope time base: 20 ms at 16 kHz. */
        const val DEFAULT_WINDOW = 320

        /** Peaks below this are treated as silence and draw a flat line. */
        private const val SILENCE_PEAK = 160f

        /** Longest configurable fade-out after the signal disappears. */
        const val MAX_SMOOTH_MS = 5_000

        /** The ring VU is driven by RMS, which is much lower than the peak. */
        private const val RING_GAIN = 8f
    }
}
