package quasar.rubcut.openio.data.audio

import android.media.audiofx.Visualizer
import android.os.SystemClock
import android.util.Log
import quasar.rubcut.openio.domain.model.AudioChunk
import quasar.rubcut.openio.domain.audio.Pcm8Signal
import quasar.rubcut.openio.domain.audio.WaveformResampler
import quasar.rubcut.openio.domain.port.AudioCapture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Playback capture through the platform Visualizer effect.
 *
 * The firmware ships `/vendor/lib/soundfx/libvisualizer.so`, so Android can
 * tap the final audio mix inside AudioFlinger. That is exactly the signal a
 * visualiser wants: music, video and Alice are all included, while the
 * microphone stays free and nothing opens an ALSA PCM directly.
 *
 * This replaces both earlier backends. `tinycap2` on `pcmC0D0c` bypassed the
 * vendor HAL and shared the TDM-A clock with playback: any hard stop left the
 * clock disabled and wedged playback DMA until a reboot. `AudioRecord` had
 * the same non-issue-free policy path and additionally competed with Alice
 * for the microphone.
 *
 * Waveforms are polled on one worker and all native calls share the lifecycle
 * lock. Android 9's native callback thread can outlive release() and access a
 * destroyed mutex, so setDataCaptureListener is deliberately not used.
 */
class VisualizerAudioSource(
    private val onChunk: (AudioChunk) -> Unit,
    private val targetRate: Int = 16_000,
    private val onLevel: (Double, Long) -> Unit = { _, _ -> },
) : AudioCapture {
    private val lifecycle = Any()

    @Volatile
    private var running = false

    @Volatile
    private var lastChunkAt = 0L

    private var effect: Visualizer? = null
    private var resampler: WaveformResampler? = null

    private val captureWorker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "quasar-waveform").apply { isDaemon = true }
    }
    private var captureTask: ScheduledFuture<*>? = null

    private var callbacks = 0

    @Volatile
    private var lastRecoveryAt = 0L

    @Volatile
    var captureRate = targetRate
        private set

    @Volatile
    var lastError: String? = null
        private set

    val isRunning: Boolean
        get() = running && effect != null

    @Volatile var sessionId = 0
        private set
    val source get() = if (sessionId == 0) "visualizer-mix" else "visualizer-bluetooth"

    override fun start() = start(0)

    fun start(session: Int): Boolean = synchronized(lifecycle) {
        if (isRunning && sessionId == session) return true
        shutdownLocked()
        sessionId = session
        lastError = null

        val created = try {
            // Session 0 attaches to the global output mix on this platform.
            Visualizer(session)
        } catch (e: Exception) {
            lastError = "Visualizer: ${e.message}"
            Log.e(TAG, lastError ?: "visualizer create failed", e)
            return false
        }
        val maxSize = Visualizer.getCaptureSizeRange().last()
        val requested = Integer.highestOneBit(minOf(DEFAULT_CAPTURE_SIZE, maxSize))
        try {
            check(created.setCaptureSize(requested) == Visualizer.SUCCESS) { "capture size rejected" }
            // Android's default NORMALIZED mode also boosts every short block
            // to full height. The renderer needs the actual playback level.
            check(created.setScalingMode(Visualizer.SCALING_MODE_AS_PLAYED) == Visualizer.SUCCESS) {
                "fixed waveform scale rejected"
            }
        } catch (e: Exception) {
            lastError = "capture setup: ${e.message}"
            runCatching { created.release() }
            return false
        }
        captureRate = normalizeRate(created.samplingRate).takeIf { it > 0 } ?: DEFAULT_MIX_RATE

        try {
            running = true
            effect = created
            val enableStatus = created.setEnabled(true)
            check(enableStatus == Visualizer.SUCCESS) { "enable failed: $enableStatus" }
            val waveform = ByteArray(requested)
            captureTask = captureWorker.scheduleAtFixedRate(
                { poll(created, waveform) }, 0, CAPTURE_INTERVAL_MS, TimeUnit.MILLISECONDS,
            )
        } catch (e: Exception) {
            running = false
            effect = null
            lastError = "start: ${e.message}"
            runCatching { created.release() }
            Log.e(TAG, lastError ?: "visualizer start failed", e)
            return false
        }

        lastChunkAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "Visualizer started: mix=${captureRate}Hz capture=$requested -> ${targetRate}Hz")
        return true
    }

    private fun poll(created: Visualizer, waveform: ByteArray) = synchronized(lifecycle) {
        if (!running || effect !== created) return
        try {
            val status = created.getWaveForm(waveform)
            if (status != Visualizer.SUCCESS) {
                lastError = "waveform: $status"
                Log.w(TAG, "Visualizer read failed: $status")
                shutdownLocked()
                return
            }
            callbacks++
            emit(waveform, captureRate)
            onLevel(Pcm8Signal.rms(waveform), SystemClock.elapsedRealtime())
        } catch (error: Exception) {
            lastError = "waveform: ${error.message}"
            Log.w(TAG, "Visualizer read failed", error)
            shutdownLocked()
        }
    }

    /** A dead AudioFlinger effect can remain enabled forever without another callback. */
    fun recoverIfStalled(playbackActive: Boolean): Boolean = synchronized(lifecycle) {
        val now = SystemClock.elapsedRealtime()
        if (!playbackActive || (isRunning && now - lastChunkAt < STALL_TIMEOUT_MS) ||
            now - lastRecoveryAt < STALL_TIMEOUT_MS) return false
        lastRecoveryAt = now
        Log.w(TAG, "No output samples for ${now - lastChunkAt} ms during playback; recreating Visualizer")
        shutdownLocked()
        start(sessionId)
    }

    /** Visualizer reports rates in milliHertz (44100000 = 44.1 kHz). */
    private fun normalizeRate(raw: Int): Int = if (raw > 1000) raw / 1000 else raw

    /** Called on the waveform worker while holding the lifecycle lock. */
    private fun emit(waveform: ByteArray, samplingRate: Int) {
        val rate = samplingRate.coerceAtLeast(1)
        val count = maxOf(1, (waveform.size.toLong() * targetRate / rate).toInt())
        val input = ShortArray(waveform.size) { i ->
            // Visualizer waveforms are unsigned 8-bit PCM centred on 128.
            (((waveform[i].toInt() and 0xFF) - 128) shl 8).toShort()
        }
        val sampler = resampler?.takeIf { it.sourceSize == input.size && it.targetSize == count }
            ?: WaveformResampler(input.size, count).also { resampler = it }
        val filtered = sampler.resample(input)
        val out = ShortArray(count) { i ->
            filtered[i].toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        val now = SystemClock.elapsedRealtime()
        lastChunkAt = now
        onChunk(AudioChunk(samples = out, sampleRate = targetRate, timestampMs = now))
    }

    override fun stop() = synchronized(lifecycle) {
        shutdownLocked()
        sessionId = 0
    }

    private fun shutdownLocked() {
        running = false
        captureTask?.cancel(false)
        captureTask = null
        val active = effect
        effect = null
        if (active != null) {
            runCatching { active.enabled = false }
            runCatching { active.release() }
        }
    }

    companion object {
        private const val TAG = "QuasarVisualizer"

        /** 1024 samples per callback at 48 kHz is ~21 ms, or ~47 updates/s. */
        private const val DEFAULT_CAPTURE_SIZE = 1024

        private const val DEFAULT_MIX_RATE = 48_000

        private const val STALL_TIMEOUT_MS = 5_000L

        private const val CAPTURE_INTERVAL_MS = 20L
    }
}
