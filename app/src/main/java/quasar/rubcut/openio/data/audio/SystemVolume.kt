package quasar.rubcut.openio.data.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** One volume source for the web panel, the rotary encoder and the remote. */
class SystemVolume(
    private val context: Context,
    private val onChange: (Change) -> Unit,
    private val onEvent: (Change) -> Unit,
) {
    data class Change(val previousPercent: Int?, val percent: Int, val source: String)

    private val audio = context.getSystemService(AudioManager::class.java)
    private val writer = Executors.newSingleThreadExecutor { Thread(it, "openio-volume").apply { isDaemon = true } }
    private val feedbackWorker = Executors.newSingleThreadExecutor { Thread(it, "openio-volume-feedback").apply { isDaemon = true } }
    private val eventWorker = Executors.newSingleThreadExecutor { Thread(it, "openio-volume-events").apply { isDaemon = true } }
    private val events = LatestVolumeChange<Change>(eventWorker) {
        runCatching { onEvent(it) }.onFailure { error -> Log.w("OpenIOVolume", "Volume event failed", error) }
    }
    @Volatile private var source = "system"
    @Volatile private var sourceAt = 0L
    private val control = VolumeControl(
        initial = readLevel(), executor = writer, feedbackExecutor = feedbackWorker, read = ::readLevel,
        write = { value ->
            val started = SystemClock.elapsedRealtime()
            checkNotNull(audio).setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
            val elapsed = SystemClock.elapsedRealtime() - started
            if (elapsed >= 50) Log.i("OpenIOVolume", "Media volume write level=$value took ${elapsed}ms")
        },
        onPreview = { change ->
            val latest = Change(change.previous?.percent, change.current.percent, change.source)
            val started = SystemClock.elapsedRealtime()
            onChange(latest)
            val elapsed = SystemClock.elapsedRealtime() - started
            if (elapsed >= 50) Log.i("OpenIOVolume", "Volume feedback level=${change.current.value} took ${elapsed}ms")
        },
        onChange = { change -> events.post(Change(change.previous?.percent, change.current.percent, change.source)) },
        onError = { Log.w("OpenIOVolume", "Media volume update failed", it) },
    )
    private var registered = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) == AudioManager.STREAM_MUSIC) {
                // This is only an invalidation signal. The consumer reads the
                // current value when its serialized work actually runs; carrying
                // a snapshot here lets queued broadcasts replay stale levels.
                val current = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1).takeIf { it >= 0 }
                val previous = intent.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1).takeIf { it >= 0 }
                control.observe(recentSource(), current, previous)
            }
        }
    }

    private fun readLevel(): VolumeControl.Level? = runCatching {
        val maximum = max()
        val value = level()
        if (maximum > 0 && value in 0..maximum) VolumeControl.Level(value, maximum) else null
    }.getOrNull()

    fun noteSource(source: String) {
        this.source = source
        sourceAt = SystemClock.elapsedRealtime()
    }

    private fun recentSource(): String = source.takeIf { SystemClock.elapsedRealtime() - sourceAt <= 750L } ?: "system"

    fun adjust(delta: Int, source: String): Boolean {
        noteSource(source)
        return control.adjust(delta, source)
    }

    fun refresh() = control.observe("system", silent = true)

    fun level(): Int = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
    fun max(): Int = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
    fun normalized(): Float = if (max() > 0) level().toFloat() / max() else 0f
    fun percent(): Int = (normalized() * 100).roundToInt()

    fun setNormalized(value: Float): Boolean {
        if (!value.isFinite() || value !in 0f..1f) return false
        if (audio == null) return false
        val maximum = max()
        if (maximum <= 0) return false
        val target = (value * maximum).roundToInt()
        noteSource("web")
        return control.set(target, "web")
    }

    fun start() {
        if (registered) return
        context.registerReceiver(receiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"))
        registered = true
    }

    fun stop() {
        if (registered) context.unregisterReceiver(receiver)
        registered = false
        control.close()
        events.close()
        writer.shutdownNow()
        feedbackWorker.shutdownNow()
        eventWorker.shutdownNow()
    }
}
