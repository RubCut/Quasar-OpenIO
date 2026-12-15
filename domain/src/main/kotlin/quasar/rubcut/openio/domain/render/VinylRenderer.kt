package quasar.rubcut.openio.domain.render

import quasar.rubcut.openio.domain.audio.BassBeatDetector
import quasar.rubcut.openio.domain.model.ScreenFrame
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** A rotating record with a brief camera zoom on actual bass attacks. */
class VinylRenderer {
    data class State(
        val measuring: Boolean,
        val bpm: Double?,
        val rpm: Double,
        val zoom: Double,
        val angle: Double,
        val beats: Int,
    )

    private val detector = BassBeatDetector()
    private val initialBeats = mutableListOf<Long>()
    private var startedMs = 0L
    private var previousMs = 0L
    private var lastBeatMs: Long? = null
    private var measuring = true
    private var bpm: Double? = null
    private var angle = 0.0
    private var beats = 0

    @Synchronized fun reset(nowMs: Long) {
        detector.reset()
        initialBeats.clear()
        startedMs = nowMs
        previousMs = nowMs
        lastBeatMs = null
        measuring = true
        bpm = null
        angle = 0.0
        beats = 0
    }

    @Synchronized fun observe(samples: ShortArray, sampleRate: Int, nowMs: Long) {
        advance(nowMs)
        if (!detector.observe(samples, sampleRate, nowMs)) return
        beats++
        if (measuring) initialBeats.add(nowMs) else lastBeatMs = nowMs
    }

    @Synchronized fun state(nowMs: Long): State {
        advance(nowMs)
        val duration = minOf(220.0, bpm?.let { 60_000.0 / it * 0.65 } ?: 220.0)
        val age = lastBeatMs?.let { (nowMs - it).coerceAtLeast(0L).toDouble() } ?: duration
        val kick = if (measuring) 0.0 else (1.0 - age / duration).coerceIn(0.0, 1.0).pow(3)
        return State(measuring, bpm, rpm(), 1.0 + 0.24 * kick, angle, beats)
    }

    @Synchronized fun render(nowMs: Long): ScreenFrame {
        val motion = state(nowMs)
        val frame = ScreenFrame()
        val radius = 6.15 * motion.zoom
        val c = cos(motion.angle)
        val s = sin(motion.angle)
        // Four subpixels keep the circular edge and rotating label readable
        // on the 25x16 matrix without changing output brightness.
        for (y in 0 until frame.height) for (x in 0 until frame.width) {
            var light = 0.0
            for (sy in 0..1) for (sx in 0..1) {
                val dx = (x + (sx + 0.5) / 2.0 - frame.width / 2.0) / radius
                val dy = (y + (sy + 0.5) / 2.0 - frame.height / 2.0) / radius
                val r = hypot(dx, dy)
                if (r > 1.0) continue
                val rx = dx * c + dy * s
                val ry = -dx * s + dy * c
                light += when {
                    r < 0.075 -> 0.0 // spindle hole
                    r < 0.32 -> if (rx > 0.02 && abs(ry) < 0.09) 0.24 else 0.92
                    r > 0.91 -> 0.82 // rim
                    else -> {
                        val grooves = 0.13 + 0.13 * (0.5 + 0.5 * cos(r * 65.0))
                        // Two unequal rotating reflections make direction and
                        // speed visible even on the monochrome record surface.
                        val reflection = if (abs(ry - rx * 0.28) < 0.12 && rx > 0.15) 0.44
                            else if (abs(rx + 0.35) < 0.08 && ry < -0.15) 0.22 else 0.0
                        grooves + reflection
                    }
                }
            }
            val gray = (light * 255.0 / 4.0).roundToInt().coerceIn(0, 255)
            frame.set(x, y, gray * 0x010101)
        }
        return frame
    }

    private fun advance(nowMs: Long) {
        val end = startedMs + MEASUREMENT_MS
        // Integrate the two speeds separately when a late frame crosses the
        // measurement boundary. The first second always uses the normal RPM.
        if (nowMs > previousMs) {
            val normalMs = (minOf(nowMs, end) - previousMs).coerceAtLeast(0L)
            angle += normalMs * NORMAL_RPM * 2.0 * PI / 60_000.0
            finishMeasurement(nowMs)
            val tempoMs = (nowMs - maxOf(previousMs, end)).coerceAtLeast(0L)
            angle = (angle + tempoMs * rpm() * 2.0 * PI / 60_000.0) % (2.0 * PI)
            previousMs = nowMs
        }
    }

    private fun finishMeasurement(nowMs: Long) {
        if (!measuring || nowMs - startedMs < MEASUREMENT_MS) return
        measuring = false
        bpm = when {
            initialBeats.size >= 2 -> {
                // Using the complete span averages the 20 ms capture timing
                // error instead of choosing just one quantized interval.
                val interval = (initialBeats.last() - initialBeats.first()).toDouble() / (initialBeats.size - 1)
                (60_000.0 / interval).coerceIn(40.0, 300.0)
            }
            initialBeats.size == 1 -> 60.0 // one bass attack in the one-second window
            else -> null // no observed beat: keep the normal rotation
        }
    }

    private fun rpm(): Double = if (measuring) NORMAL_RPM else bpm?.let { NORMAL_RPM * it / 120.0 } ?: NORMAL_RPM

    companion object {
        const val MEASUREMENT_MS = 1_000L
        const val NORMAL_RPM = 100.0 / 3.0
    }
}
