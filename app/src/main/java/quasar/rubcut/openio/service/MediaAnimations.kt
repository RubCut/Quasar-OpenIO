package quasar.rubcut.openio.service

import android.content.SharedPreferences
import android.util.Log
import quasar.rubcut.openio.data.anim.AnimationStore
import quasar.rubcut.openio.domain.QuasarEngine
import java.util.concurrent.Executor

/**
 * The stock-io behaviour the app never had: short overlay animations that
 * react to media state transitions. When music starts, pauses or stops, a
 * bundled clip from the original io (`media/25x16_Resume.gif`,
 * `media/25x16_Pause.gif`, …) plays once over whatever the panel currently
 * shows and then disappears. Every event is individually configurable or
 * switchable off; the stock resume/pause pair is enabled by default and an
 * explicitly saved opt-out is preserved.
 *
 * State transitions come directly from [PlaybackMonitor]. Clips are decoded
 * before display acquisition, independently of root and capture operations.
 */
class MediaAnimations(
    private val engine: QuasarEngine,
    private val animations: AnimationStore,
    private val prefs: SharedPreferences,
    private val worker: Executor,
    private val emitEvent: (String, (org.json.JSONObject) -> Unit) -> Unit,
) {
    private val player = MediaAnimationPlayer(
        loadConfig(),
        load = { id ->
            runCatching { animations.load(id) }
                .onFailure { Log.w(TAG, "media animation $id: ${it.message}") }.getOrNull()
        },
        show = { animation -> engine.playOverlayAnimation(animation, loop = false) },
        onPlayed = { state, id ->
            emitEvent("media_anim") {
                it.put("state", state.name.lowercase())
                it.put("id", id)
            }
        },
    )

    val config: MediaAnimationPlayer.Config get() = player.config

    fun setMasterEnabled(enabled: Boolean) {
        player.setActive(enabled)
    }

    fun updateConfig(enabled: Boolean? = null, play: String? = null, pause: String? = null, stop: String? = null) {
        val next = MediaAnimationPlayer.Config(
            enabled = enabled ?: config.enabled,
            play = play?.takeIf { it.isNotBlank() } ?: (play ?: config.play),
            pause = pause?.takeIf { it.isNotBlank() } ?: (pause ?: config.pause),
            stop = stop?.takeIf { it.isNotBlank() } ?: (stop ?: config.stop),
        )
        player.configure(next)
        prefs.edit()
            .putBoolean(KEY_ENABLED, next.enabled)
            .putString(KEY_PLAY, next.play)
            .putString(KEY_PAUSE, next.pause)
            .putString(KEY_STOP, next.stop)
            .apply()
        worker.execute { prepare() }
    }

    private fun loadConfig(): MediaAnimationPlayer.Config = MediaAnimationPlayer.Config(
        enabled = prefs.getBoolean(KEY_ENABLED, true),
        play = prefs.getString(KEY_PLAY, DEFAULT_PLAY),
        pause = prefs.getString(KEY_PAUSE, DEFAULT_PAUSE),
        stop = prefs.getString(KEY_STOP, null),
    )

    fun prepare() = player.prepare()

    /** Service serializes this call with its automatic mode transition. */
    fun onPlaybackState(state: MediaState) = player.onState(state)

    fun toJson(): String {
        val value = org.json.JSONObject()
            .put("enabled", config.enabled)
            .put("play", config.play ?: org.json.JSONObject.NULL)
            .put("pause", config.pause ?: org.json.JSONObject.NULL)
            .put("stop", config.stop ?: org.json.JSONObject.NULL)
        return value.toString()
    }

    companion object {
        private const val TAG = "QuasarMediaAnim"
        private const val KEY_ENABLED = "media_anim_enabled"
        private const val KEY_PLAY = "media_anim_play"
        private const val KEY_PAUSE = "media_anim_pause"
        private const val KEY_STOP = "media_anim_stop"

        /** Stock io clips that correspond to resume / pause transitions. */
        const val DEFAULT_PLAY = "media/25x16_Resume.gif"
        const val DEFAULT_PAUSE = "media/25x16_Pause.gif"

    }
}
