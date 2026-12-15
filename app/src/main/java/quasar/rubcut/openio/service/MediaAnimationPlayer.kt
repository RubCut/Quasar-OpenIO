package quasar.rubcut.openio.service

import quasar.rubcut.openio.domain.render.GifAnimation

/** Prepared clips react once to real transitions, never to initial state. */
class MediaAnimationPlayer(
    initialConfig: Config,
    private val load: (String) -> GifAnimation?,
    private val show: (GifAnimation) -> Unit,
    private val onPlayed: (MediaState, String) -> Unit,
) {
    data class Config(val enabled: Boolean, val play: String?, val pause: String?, val stop: String?) {
        fun clip(state: MediaState): String? = when (state) {
            MediaState.PLAYING -> play
            MediaState.PAUSED -> pause
            MediaState.STOPPED -> stop
        }?.takeIf { it.isNotBlank() }
    }

    private val lock = Any()
    @Volatile var config = initialConfig
        private set
    private var active = false
    private var previous: MediaState? = null
    private var prepared = emptyMap<String, GifAnimation>()

    fun configure(next: Config) = synchronized(lock) { config = next }

    fun setActive(enabled: Boolean) = synchronized(lock) { active = enabled }

    /** Called only on a loading worker, before opening the display at startup. */
    fun prepare() {
        val snapshot = config
        val ids = listOfNotNull(snapshot.play, snapshot.pause, snapshot.stop).filter { it.isNotBlank() }.distinct()
        val loaded = ids.mapNotNull { id -> load(id)?.takeUnless { it.isEmpty }?.let { id to it } }.toMap()
        synchronized(lock) {
            // A slow obsolete decode must never replace a newer configuration.
            if (config == snapshot) prepared = loaded
        }
    }

    fun onState(state: MediaState): Unit = synchronized(lock) {
        val from = previous
        previous = state
        if (from == null || from == state || !active || !config.enabled) return
        if (state == MediaState.PAUSED && from != MediaState.PLAYING) return
        val id = config.clip(state) ?: return
        val animation = prepared[id] ?: return
        // No queued playback: rapid pause/resume can only show the current clip.
        show(animation)
        onPlayed(state, id)
    }
}
