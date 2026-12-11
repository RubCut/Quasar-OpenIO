package quasar.rubcut.openio.data.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import kotlin.math.roundToInt

/** One volume source for the web panel, the rotary encoder and the remote. */
class SystemVolume(private val context: Context, private val onChange: (Int) -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var registered = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) == AudioManager.STREAM_MUSIC) {
                onChange(percent())
            }
        }
    }

    fun level(): Int = audio?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
    fun max(): Int = audio?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
    fun normalized(): Float = if (max() > 0) level().toFloat() / max() else 0f
    fun percent(): Int = (normalized() * 100).roundToInt()

    fun setNormalized(value: Float): Boolean {
        if (!value.isFinite() || value !in 0f..1f) return false
        val manager = audio ?: return false
        val maximum = max()
        if (maximum <= 0) return false
        val target = (value * maximum).roundToInt()
        return runCatching {
            manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            level() == target
        }.getOrDefault(false)
    }

    fun start() {
        if (registered) return
        context.registerReceiver(receiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"))
        registered = true
    }

    fun stop() {
        if (registered) context.unregisterReceiver(receiver)
        registered = false
    }
}
