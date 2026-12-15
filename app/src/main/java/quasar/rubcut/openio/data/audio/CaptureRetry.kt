package quasar.rubcut.openio.data.audio

/** Retry transient output-effect failures without inheriting a previous session's delay. */
class CaptureRetry {
    var nextAtMs = 0L
        private set
    private var delayMs = 0L

    fun failed(nowMs: Long) {
        delayMs = if (delayMs == 0L) 250L else (delayMs * 2).coerceAtMost(2_000L)
        nextAtMs = nowMs + delayMs
    }

    fun reset() { nextAtMs = 0L; delayMs = 0L }
}
