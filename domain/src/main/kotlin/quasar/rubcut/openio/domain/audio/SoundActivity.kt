package quasar.rubcut.openio.domain.audio

/** Tracks real output signal independently of player state and display fading. */
class SoundActivity(private val noiseFloor: Double = 0.001) {
    private var lastSoundAt: Long? = null
    private var lastObservedAt: Long? = null
    private var lastRms = 0.0
    private var soundStartedAt: Long? = null
    private var active = false
    private var holdMs = 1000L

    @Synchronized
    fun observe(rms: Double, atMs: Long) {
        if (!rms.isFinite() || rms < 0 || atMs < (lastObservedAt ?: Long.MIN_VALUE)) return
        val fresh = lastObservedAt?.let { atMs - it <= 500 } ?: false
        if (active && lastSoundAt?.let { atMs - it >= holdMs } != false) active = false
        if (rms > noiseFloor) {
            if (soundStartedAt == null || !fresh) soundStartedAt = atMs
            lastSoundAt = atMs
        } else {
            soundStartedAt = null
        }
        lastObservedAt = atMs
        lastRms = rms
    }

    @Synchronized
    fun isActive(nowMs: Long, silenceMs: Long, startMs: Long = 0): Boolean {
        holdMs = silenceMs
        val lastSound = lastSoundAt ?: return false
        if (nowMs - lastSound >= silenceMs) {
            active = false
            return false
        }
        if (startMs == 0L) return true
        val start = soundStartedAt
        // Qualification uses received samples, never elapsed wall time after
        // a lone callback. Quiet samples or a capture gap restart the wait.
        if (!active && start != null && nowMs - lastSound <= 500 && lastSound - start >= startMs) active = true
        return active
    }

    @Synchronized
    fun soundForMs(nowMs: Long): Long = soundStartedAt?.let {
        if (nowMs - (lastObservedAt ?: nowMs) <= 500) ((lastSoundAt ?: it) - it).coerceAtLeast(0) else 0
    } ?: 0

    @Synchronized
    fun silenceForMs(nowMs: Long): Long? = lastSoundAt?.let { (nowMs - it).coerceAtLeast(0) }

    @Synchronized
    fun rms(nowMs: Long): Double = if (nowMs - (lastObservedAt ?: Long.MIN_VALUE / 2) <= 500) lastRms else 0.0

    @Synchronized
    fun reset() {
        lastSoundAt = null
        lastObservedAt = null
        lastRms = 0.0
        soundStartedAt = null
        active = false
    }
}
