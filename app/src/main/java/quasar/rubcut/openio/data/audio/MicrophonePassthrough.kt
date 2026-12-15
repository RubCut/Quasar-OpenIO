package quasar.rubcut.openio.data.audio

/**
 * A microphone setting is a request, distinct from a successfully installed route.
 * Call on the service worker after acquiring/releasing OpenIO and during maintenance.
 * Playback capture is independent of this controller.
 */
class MicrophonePassthrough(
    private val preferences: Preferences,
    private val backend: Backend,
) {
    interface Preferences {
        fun enabled(): Boolean
        /** Synchronous persistence: a failed save must not change the live route. */
        fun saveEnabled(enabled: Boolean): Boolean
    }

    interface Backend {
        /** Only the Android gate and its ownership journal; no route/root work. */
        fun mirrorHardwareMute(muted: Boolean?): Result
        /** Update the hardware gate; unmute must only clear mute owned by this backend. */
        fun hardwareMute(muted: Boolean?): Result
        /** Must fail without killing io or taking an already active physical input. */
        fun start(muted: Boolean): Result
        fun setMuted(muted: Boolean): Result
        fun stop(): Result
        fun running(): Boolean
        fun systemMuted(): Boolean?
    }

    data class Result(val ok: Boolean, val message: String = "")

    data class Status(
        val enabled: Boolean,
        val active: Boolean = false,
        val hardwareMuted: Boolean? = null,
        val systemMuted: Boolean? = null,
        val state: String = "disabled",
        val error: String? = null,
    ) {
        /** Unknown hardware state closes the gate just like a pressed mute switch. */
        val muted: Boolean get() = hardwareMuted != false || systemMuted != false
    }

    @Volatile private var current = preferences.enabled().let {
        Status(enabled = it, state = if (it) "pending" else "disabled")
    }

    fun status(): Status {
        val observed = current
        return if (observed.active && !backend.running()) {
            observed.copy(active = false, state = "error", error = observed.error ?: "Системный вход микрофона потерян")
        } else observed
    }

    /** Independent of route reconciliation, which can be waiting for root. */
    fun mirrorHardwareMute(openIoActive: Boolean, hardwareMuted: Boolean?): Result =
        if (openIoActive || hardwareMuted == false) backend.mirrorHardwareMute(hardwareMuted) else Result(true)

    @Synchronized
    fun setEnabled(enabled: Boolean, openIoActive: Boolean, hardwareMuted: Boolean?): Boolean {
        if (!preferences.saveEnabled(enabled)) {
            current = current.copy(error = "Не удалось сохранить настройку микрофона")
            return false
        }
        return apply(openIoActive, hardwareMuted)
    }

    /** Reconciles the persisted request; errors keep that request for a later retry. */
    @Synchronized
    fun apply(openIoActive: Boolean, hardwareMuted: Boolean?): Boolean {
        val enabled = preferences.enabled()
        // Stock must not acquire a mute, but a released switch can clear our journaled mute.
        val muteResult = if (openIoActive || hardwareMuted == false) backend.hardwareMute(hardwareMuted) else Result(true)
        val systemMuted = backend.systemMuted()
        if (!enabled || !openIoActive || hardwareMuted == null || !muteResult.ok) {
            val stopped = backend.stop()
            current = Status(
                enabled = enabled,
                active = backend.running(),
                hardwareMuted = hardwareMuted,
                systemMuted = systemMuted,
                state = when {
                    !stopped.ok -> "error"
                    !muteResult.ok -> "error"
                    !enabled -> "disabled"
                    !openIoActive -> "stock"
                    else -> "mute_unknown"
                },
                error = when {
                    !stopped.ok -> stopped.message
                    !muteResult.ok -> muteResult.message
                    enabled && openIoActive && hardwareMuted == null ->
                        "Неизвестно положение аппаратного выключателя микрофона"
                    else -> null
                },
            )
            return stopped.ok && muteResult.ok && (!enabled || !openIoActive || hardwareMuted != null)
        }
        val mute = hardwareMuted || systemMuted != false
        val result = if (backend.running()) backend.setMuted(mute) else backend.start(mute)
        if (!result.ok) backend.stop()
        val active = backend.running()
        current = Status(
            enabled = true,
            active = active,
            hardwareMuted = hardwareMuted,
            systemMuted = systemMuted,
            state = if (!result.ok || !active) "error" else if (mute) "muted" else "active",
            error = if (result.ok && active) null else result.message.ifBlank { "Вход микрофона недоступен" },
        )
        return result.ok && active
    }

    /** Stops the route before stock io resumes. The saved preference survives. */
    @Synchronized
    fun release(): Boolean {
        val result = backend.stop()
        current = current.copy(
            enabled = preferences.enabled(),
            active = backend.running(),
            state = if (result.ok) "stopped" else "error",
            error = result.message.takeIf { !result.ok },
        )
        return result.ok
    }
}
