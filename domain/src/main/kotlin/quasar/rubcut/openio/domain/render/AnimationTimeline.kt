package quasar.rubcut.openio.domain.render

/** A bounded, reversible part of a GIF, followed by a hold on its final frame. */
class AnimationTimeline(
    val animation: GifAnimation,
    fromFrame: Int,
    toFrame: Int = fromFrame,
    holdMs: Long = 1_600,
) {
    init { require(!animation.isEmpty) }

    val fromFrame: Int = fromFrame.coerceIn(animation.frames.indices)
    val toFrame: Int = toFrame.coerceIn(animation.frames.indices)
    private val direction = if (this.toFrame >= this.fromFrame) 1 else -1
    private val steps = kotlin.math.abs(this.toFrame - this.fromFrame)
    val transitionMs: Long = (0 until steps).sumOf {
        animation.frames[this.fromFrame + it * direction].delayMs.coerceAtLeast(1).toLong()
    }
    val durationMs: Long = transitionMs + holdMs.coerceAtLeast(1)

    fun frameIndexAt(elapsedMs: Long): Int {
        var remaining = elapsedMs.coerceAtLeast(0)
        for (step in 0 until steps) {
            val index = fromFrame + step * direction
            val delay = animation.frames[index].delayMs.coerceAtLeast(1)
            if (remaining < delay) return index
            remaining -= delay
        }
        return toFrame
    }

    fun isFinished(elapsedMs: Long): Boolean = elapsedMs >= durationMs
}

/** The full stock volume roll is indexed by percent, not by its ten digits. */
object VolumeTimeline {
    enum class Kind { FRAME, TRANSITION, PULSE }

    data class Plan(val kind: Kind, val fromFrame: Int, val toFrame: Int, val level: Int)

    fun frameIndex(frameCount: Int, percent: Int): Int {
        require(frameCount > 0)
        return (frameCount.toLong() * percent.coerceIn(0, 100) / 100).toInt().coerceAtMost(frameCount - 1)
    }

    fun level(percent: Int): Int = ((percent.coerceIn(0, 100) + 5) / 10).coerceAtMost(10)

    fun plan(frameCount: Int, previousPercent: Int?, percent: Int, rotary: Boolean): Plan {
        val target = frameIndex(frameCount, percent)
        val previous = previousPercent?.takeIf { it in 0..100 }
        val kind = when {
            rotary || previous == null -> Kind.FRAME
            level(previous) == level(percent) -> Kind.PULSE
            else -> Kind.TRANSITION
        }
        return Plan(kind, previous?.let { frameIndex(frameCount, it) } ?: target, target, level(percent))
    }
}
