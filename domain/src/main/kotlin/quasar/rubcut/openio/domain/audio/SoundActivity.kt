package quasar.rubcut.openio.domain.audio

/** Tracks real output signal independently of player state and display fading. */
class SoundActivity(private val noiseFloor: Double = 0.001) {
    private var lastSoundAt: Long? = null
    private var lastObservedAt: Long? = null
    private var lastRms = 0.0

    @Synchronized
    fun observe(rms: Double, atMs: Long) {
        if (!rms.isFinite() || rms < 0 || atMs < (lastObservedAt ?: Long.MIN_VALUE)) return
        lastObservedAt = atMs
        lastRms = rms
        if (rms > noiseFloor) lastSoundAt = atMs
    }

    @Synchronized
    fun isActive(nowMs: Long, silenceMs: Long): Boolean =
        lastSoundAt?.let { nowMs - it < silenceMs } ?: false

    @Synchronized
    fun silenceForMs(nowMs: Long): Long? = lastSoundAt?.let { (nowMs - it).coerceAtLeast(0) }

    @Synchronized
    fun rms(nowMs: Long): Double = if (nowMs - (lastObservedAt ?: Long.MIN_VALUE / 2) <= 500) lastRms else 0.0

    @Synchronized
    fun reset() {
        lastSoundAt = null
        lastObservedAt = null
        lastRms = 0.0
    }
}
