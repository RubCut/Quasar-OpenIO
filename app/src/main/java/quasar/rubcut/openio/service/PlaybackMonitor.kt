package quasar.rubcut.openio.service

import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import quasar.rubcut.openio.data.root.RootShell
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Coarse media playback state derived from the audio playback configurations. */
enum class MediaState { PLAYING, PAUSED, STOPPED }

/**
 * Detects whether any media app is actually playing.
 *
 * `AudioManager.isMusicActive()` alone misses some TV apps that use a remote
 * playback configuration, so this class also subscribes to
 * [AudioManager.AudioPlaybackCallback] and maps the playing client UIDs back to
 * package names. The original Yandex Music app shows up as
 * `com.yandex.tv.music` in [activePackages].
 *
 * Output is used only for the auto mode and the media-event animations; the
 * service never stops or pauses another app.
 */
class PlaybackMonitor(private val context: Context, private val receivingBluetooth: () -> Boolean = { false }) {
    private val audio: AudioManager? = context.getSystemService(AudioManager::class.java)
    // Notification-listener access did not persist on this firmware. Subscribe
    // through a read-only root helper; use dump sampling only as a fallback.
    private val sessionWorker = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "openio-media-state").apply { isDaemon = true }
    }
    private val sessionShell = RootShell(1_500L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private data class SessionSample(val snapshot: MediaSessionSnapshot, val atMs: Long)
    @Volatile private var sessionSample: SessionSample? = null
    private val sessionObserver = MediaSessionObserver(context) { snapshot, atMs ->
        sessionSample = SessionSample(snapshot, atMs)
        mainHandler.post { if (registered) audio?.let { update(it.activePlaybackConfigurations) } }
    }

    val sessionObserverActive: Boolean get() = sessionObserver.active

    val stateSource: String
        get() = when {
            receivingBluetooth() -> "bluetooth-sink"
            freshSessionSample()?.snapshot?.states?.isNotEmpty() == true -> "media-session"
            else -> "audio-output"
        }

    @Volatile
    var playing: Boolean = false
        private set

    @Volatile
    var activePackages: List<String> = emptyList()
        private set

    /** Packages that have a registered (possibly paused) playback configuration. */
    @Volatile
    var presentPackages: List<String> = emptyList()
        private set

    @Volatile
    var registered: Boolean = false
        private set

    /** Called on the main thread when the playing/not-playing state changes. */
    @Volatile
    var listener: ((Boolean) -> Unit)? = null

    /** Called on the main thread when the coarse media state changes. */
    @Volatile
    var stateListener: ((MediaState) -> Unit)? = null

    @Volatile
    var state: MediaState = MediaState.STOPPED
        private set

    private val callback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            update(configs)
        }
    }

    fun start(): Boolean {
        if (registered) return true
        val manager = audio ?: return false
        return runCatching {
            update(manager.activePlaybackConfigurations)
            manager.registerAudioPlaybackCallback(callback, Handler(Looper.getMainLooper()))
            registered = true
            sessionWorker.scheduleWithFixedDelay({
                runCatching {
                    sessionObserver.tick()
                    if (sessionObserver.active) return@runCatching
                    val result = sessionShell.run("dumpsys media_session")
                    if (result.ok && !sessionObserver.active) MediaSessionSnapshot.parse(result.output)?.let {
                        sessionSample = SessionSample(it, SystemClock.elapsedRealtime())
                        mainHandler.post { if (registered) update(manager.activePlaybackConfigurations) }
                    }
                }.onFailure { Log.w(TAG, "cannot read media sessions", it) }
            }, 0, 500, TimeUnit.MILLISECONDS)
            true
        }.onFailure { Log.w(TAG, "cannot register playback callback: ${it.message}") }
            .getOrDefault(false)
    }

    fun stop() {
        val manager = audio ?: return
        runCatching { manager.unregisterAudioPlaybackCallback(callback) }
        registered = false
        sessionObserver.close()
        sessionWorker.shutdownNow()
        sessionSample = null
    }

    /** Cheap, thread-safe probe used by the auto-mode scheduler. */
    fun isMusicPlaying(): Boolean {
        return currentState() == MediaState.PLAYING
    }

    /**
     * Media sessions distinguish pause from an AudioTrack retained by WebView.
     * Without an accessible session, started outputs/isMusicActive provide the
     * fallback; merely registered players never count as playback.
     */
    fun currentState(): MediaState {
        val manager = audio ?: return MediaState.STOPPED
        val configs = runCatching { manager.activePlaybackConfigurations }.getOrDefault(emptyList())
        val musicActive = runCatching { manager.isMusicActive }.getOrDefault(false)
        return PlaybackState.resolve(musicActive, configs.any(::isStarted), configs.isNotEmpty(), sessionStates())
    }

    private fun freshSessionSample(): SessionSample? = sessionSample?.takeIf {
        SystemClock.elapsedRealtime() - it.atMs <= 2_500L
    }

    // Computers can send A2DP without publishing a playing AVRCP media session.
    private fun sessionStates(): List<MediaState> = if (receivingBluetooth()) listOf(MediaState.PLAYING)
        else freshSessionSample()?.snapshot?.states.orEmpty()

    private fun update(configs: List<AudioPlaybackConfiguration>) {
        val started = configs.filter { isStarted(it) }
        val packages = LinkedHashSet<String>()
        packages.addAll(freshSessionSample()?.snapshot?.playingPackages.orEmpty())
        for (config in started) {
            val uid = clientUid(config)
            if (uid <= 0) continue
            val resolved = runCatching { context.packageManager.getNameForUid(uid) }.getOrNull()
            val name = resolved ?: continue
            if (name == context.packageName || name == "android") continue
            packages.add(name)
        }
        val present = LinkedHashSet<String>()
        for (config in configs) {
            val uid = clientUid(config)
            if (uid <= 0) continue
            val resolved = runCatching { context.packageManager.getNameForUid(uid) }.getOrNull() ?: continue
            if (resolved == context.packageName || resolved == "android") continue
            present.add(resolved)
        }
        val was = playing
        val wasState = state
        activePackages = packages.toList().sorted()
        presentPackages = present.toList().sorted()
        state = PlaybackState.resolve(
            runCatching { audio?.isMusicActive == true }.getOrDefault(false),
            started.isNotEmpty(), configs.isNotEmpty(), sessionStates(),
        )
        playing = state == MediaState.PLAYING
        if (was != playing) listener?.invoke(playing)
        if (wasState != state) stateListener?.invoke(state)
    }

    /**
     * `AudioPlaybackConfiguration.getPlayerState()` is marked hidden in the
     * public SDK, so it is read reflectively. If the platform blocks the call
     * the auto mode still falls back to `AudioManager.isMusicActive()`.
     */
    private fun isStarted(config: AudioPlaybackConfiguration): Boolean = runCatching {
        val method = config.javaClass.getMethod("getPlayerState")
        (method.invoke(config) as Int) == PLAYER_STATE_STARTED
    }.getOrDefault(false)

    private fun clientUid(config: AudioPlaybackConfiguration): Int = runCatching {
        val method = config.javaClass.getMethod("getClientUid")
        method.invoke(config) as Int
    }.getOrDefault(-1)

    companion object {
        private const val TAG = "QuasarPlayback"
        private const val PLAYER_STATE_STARTED = 2
    }
}
