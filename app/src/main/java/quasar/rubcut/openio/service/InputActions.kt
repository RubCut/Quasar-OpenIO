package quasar.rubcut.openio.service

import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import quasar.rubcut.openio.data.anim.AnimationStore
import quasar.rubcut.openio.data.input.InputMapper
import quasar.rubcut.openio.data.input.AliceLauncher
import quasar.rubcut.openio.data.input.AliceTarget
import quasar.rubcut.openio.data.audio.SystemVolume
import quasar.rubcut.openio.domain.QuasarEngine
import quasar.rubcut.openio.domain.model.InputEvent
import quasar.rubcut.openio.domain.model.InputKey
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.render.VolumeTimeline

/**
 * Hardware-key actions: the rotary volume encoder on the station, the on-device
 * buttons and the remote keys. Every [InputKey] can be bound to an action;
 * bindings live in the `quasar_settings` prefs as a JSON object
 * (`{"ALICE":"alice","REMOTE_PLAY_PAUSE":"play_pause", ...}`); a key missing
 * from the object uses its default.
 *
 * Volume actions change the system media volume once through [SystemVolume] and reproduce the stock io
 * feedback: the exact position of `whole_volume.gif`, with pulse clips inside
 * one displayed level, plus a temporary arc on an enabled ring.
 */
class InputActions(
    private val prefs: SharedPreferences,
    private val host: Host,
    private val volume: SystemVolume,
) {
    interface Host {
        val engine: QuasarEngine
        val animations: AnimationStore
        val rootAvailable: Boolean
        val ringColorRgb: Int
        fun execSu(command: String, timeoutMs: Long = 5_000): Boolean
        fun setMode(mode: String): Boolean
        fun runScript(key: String): Boolean

        /** Called for the alice action; returns true when io.sdk was frozen. */
        fun onAliceActivated(): Boolean
        fun persistScreenEnabled(enabled: Boolean)
        fun persistRingEnabled(enabled: Boolean)
        fun emitEvent(name: String, body: (JSONObject) -> Unit)
    }

    data class Binding(val key: InputKey, val title: String, val device: String, val action: String)

    /** Seeds the baseline without showing feedback, e.g. after acquiring display ownership. */
    fun initializeVolume() {
        volume.noteSource("system")
        volume.refresh()
    }

    fun noteVolumeSource(source: String) {
        volume.noteSource(source)
    }

    fun onSystemVolumeChanged(change: SystemVolume.Change) {
        val percent = change.percent
        val previous = change.previousPercent
        val source = change.source
        showVolumeFeedback(source, percent - (previous ?: percent), percent, previous)
    }

    fun onVolumeEvent(change: SystemVolume.Change) {
        host.emitEvent("volume_changed") {
            it.put("source", if (change.source == "event2") "rotary" else change.source)
            it.put("volume", change.percent / 100.0)
        }
    }

    /** Physical switch state only: remote speaker mute must never reach this hook. */
    fun onMicrophoneMuteChanged(muted: Boolean, animate: Boolean = true) {
        if (host.engine.microphoneMuted == muted) return
        host.engine.setMicrophoneMuted(
            muted,
            animation = if (animate) host.animations.microphoneAnimation(muted) else null,
            pattern = if (animate && muted) host.animations.microphoneMuteRing else null,
        )
        host.emitEvent("microphone_mute_changed") {
            it.put("muted", muted)
            it.put("animated", animate)
        }
    }

    fun bindings(): List<Binding> {
        val stored = parseBindings(prefs.getString(KEY_BINDINGS, null))
        return keysInOrder.map { key ->
            Binding(
                key = key,
                title = keyTitles[key] ?: key.name,
                device = keyDevices[key] ?: "",
                action = stored[key] ?: defaultBinding(key),
            )
        }
    }

    @Synchronized
    fun setBinding(key: InputKey, action: String): Boolean {
        return saveBinding(key, action, null)
    }

    @Synchronized
    fun setAliceTarget(target: AliceTarget): Boolean = if (target.type == "none") {
        saveBinding(InputKey.ALICE, ACTION_NONE, null)
    } else saveBinding(InputKey.ALICE, ACTION_LAUNCH, target)

    @Synchronized
    fun aliceTarget(): AliceTarget? {
        val binding = parseBindings(prefs.getString(KEY_BINDINGS, null))[InputKey.ALICE]
        if (binding != ACTION_LAUNCH) return null
        return runCatching { AliceLauncher.read(JSONObject(prefs.getString(KEY_ALICE_TARGET, "").orEmpty())) }.getOrNull()
    }

    private fun saveBinding(key: InputKey, action: String, target: AliceTarget?): Boolean {
        val stored = parseBindings(prefs.getString(KEY_BINDINGS, null)).toMutableMap()
        val valid = target != null || action == ACTION_NONE || knownActions.containsKey(action) ||
            action.startsWith("$ACTION_SCRIPT:") || action.startsWith("$ACTION_ANIM:")
        if (!valid) return false
        val normalized = action.takeIf { it != defaultBinding(key) }
        if (normalized == null) stored.remove(key) else stored[key] = normalized
        val editor = prefs.edit()
        if (stored.isEmpty()) editor.remove(KEY_BINDINGS)
        else editor.putString(KEY_BINDINGS, JSONObject(stored.mapKeys { it.key.name }).toString())
        if (key == InputKey.ALICE) {
            if (target == null) editor.remove(KEY_ALICE_TARGET)
            else editor.putString(KEY_ALICE_TARGET, AliceLauncher.json(target).toString())
        }
        return editor.commit()
    }

    @Synchronized
    fun resetBindings() {
        prefs.edit().remove(KEY_BINDINGS).remove(KEY_ALICE_TARGET).apply()
    }

    /** Dispatches one mapped input event to its bound action. */
    fun onKey(event: InputEvent) {
        if (onVolumeKey(event)) return
        if (event.device == "event0" && event.type == InputMapper.EV_SW && event.code == 14 && event.value in 0..1) {
            onMicrophoneMuteChanged(event.value == 1)
            return
        }
        val action = parseBindings(prefs.getString(KEY_BINDINGS, null))[event.key]
            ?: defaultBinding(event.key)
        if (action == defaultBinding(event.key) && action in setOf(ACTION_PLAY_PAUSE, ACTION_NEXT, ACTION_PREVIOUS)) return
        if (action == ACTION_NONE || action == ACTION_MUTE) return
        if ((action == ACTION_VOLUME_UP || action == ACTION_VOLUME_DOWN) &&
            !prefs.getBoolean(KEY_VOLUME_ENABLED, true)
        ) {
            return
        }
        try {
            apply(event, action)
        } catch (e: Exception) {
            Log.w(TAG, "action $action failed: ${e.message}")
        }
    }

    /** Fast ingress: no Binder reads, rendering, root commands or setup-worker queue. */
    fun onVolumeKey(event: InputEvent): Boolean {
        if (event.key != InputKey.VOLUME_UP && event.key != InputKey.VOLUME_DOWN) return false
        volume.noteSource(event.device)
        val action = parseBindings(prefs.getString(KEY_BINDINGS, null))[event.key] ?: defaultBinding(event.key)
        val direction = volumeDirection(event, action, prefs.getBoolean(KEY_VOLUME_ENABLED, true)) ?: return false
        if (direction != 0) {
            changeVolume(event, direction)
        }
        return true
    }

    /** Feedback now expires on the engine's frame clock; retained for service compatibility. */
    fun tick() = Unit

    private fun apply(event: InputEvent, action: String) {
        when {
            action == ACTION_VOLUME_UP -> changeVolume(event, +1)
            action == ACTION_VOLUME_DOWN -> changeVolume(event, -1)
            action == ACTION_PLAY_PAUSE -> mediaKey(85)
            action == ACTION_NEXT -> mediaKey(87)
            action == ACTION_PREVIOUS -> mediaKey(88)
            action == ACTION_STOP_MEDIA -> mediaKey(86)
            action == ACTION_ALICE -> activateAlice()
            action == ACTION_TOGGLE_SCREEN -> toggleScreen()
            action == ACTION_TOGGLE_RING -> toggleRing()
            action == ACTION_CLOCK -> host.setMode("clock")
            action == ACTION_VISUALIZER -> host.setMode("oscilloscope")
            action == ACTION_ANIMATION -> host.setMode("animation")
            action.startsWith("$ACTION_SCRIPT:") -> host.runScript(action.removePrefix("$ACTION_SCRIPT:"))
            action.startsWith("$ACTION_ANIM:") -> playClip(action.removePrefix("$ACTION_ANIM:"))
        }
    }

    // ------------------------------------------------------------------ volume

    /** Levels added per detent click (1..5), user-configurable. */
    private fun volumeStep(): Int = prefs.getInt(KEY_VOLUME_STEP, 1).coerceIn(1, 5)

    private fun changeVolume(event: InputEvent, direction: Int) {
        volume.adjust(volumeDelta(event, direction, volumeStep()), event.device)
    }

    /** Exact stock volume position on screen; ring feedback respects the mode's switch. */
    private fun showVolumeFeedback(device: String, delta: Int, percent: Int, previousPercent: Int?) {
        if (!prefs.getBoolean(KEY_VOLUME_ANIM, true)) return
        if (percent < 0) return
        val engine = host.engine
        val animation = host.animations.volumeTimeline ?: return
        val plan = VolumeTimeline.plan(animation.frames.size, previousPercent, percent, device == "event2")
        val dir = if (delta >= 0) "up" else "down"
        val pulse = if (plan.kind == VolumeTimeline.Kind.PULSE) {
            host.animations.volumePulse(dir, plan.level)
        } else null
        runCatching {
            val lit = ((percent * RingFrame.DEFAULT_SIZE + 50) / 100).coerceIn(0, RingFrame.DEFAULT_SIZE)
            val color = host.ringColorRgb
            val ring = if (prefs.getBoolean(KEY_VOLUME_ENABLED, true)) {
                RingFrame().apply { for (i in 0 until lit) pixels[i] = color }
            } else null
            engine.showVolumeFeedback(animation, percent, previousPercent, device == "event2", pulse, ring, device)
        }
    }

    private fun mediaKey(keyCode: Int) {
        if (!host.rootAvailable) return
        host.execSu("input keyevent $keyCode")
    }

    // ------------------------------------------------------------------- alice

    private fun activateAlice() {
        // Returns true only when io.sdk was frozen and had to be woken up; in
        // that case the system never saw the physical button, so we inject a
        // VOICE_ASSIST keyevent. When io.sdk is alive it handles the button
        // natively and injecting would double-trigger the assistant.
        val woke = host.onAliceActivated()
        if (woke && host.rootAvailable) {
            host.execSu("input keyevent 219") // KEYCODE_VOICE_ASSIST
        }
        host.emitEvent("alice_activated") {
            it.put("ok", true)
            it.put("woke_sdk", woke)
        }
    }

    private fun toggleScreen() {
        val enabled = !host.engine.screenEnabled
        host.engine.setScreenEnabled(enabled)
        host.persistScreenEnabled(enabled)
        host.emitEvent("screen_enabled") { it.put("enabled", enabled) }
    }

    private fun toggleRing() {
        val enabled = !host.engine.ringEnabled
        host.engine.setRingEnabled(enabled)
        host.persistRingEnabled(enabled)
        host.emitEvent("ring_enabled") { it.put("enabled", enabled) }
    }

    private fun playClip(id: String) {
        val animation = host.animations.load(id) ?: return
        host.engine.playOverlayAnimation(animation, loop = false)
    }

    // ------------------------------------------------------------------- json

    fun bindingsJson(): String {
        val array = JSONArray()
        for (binding in bindings()) {
            array.put(
                JSONObject()
                    .put("key", binding.key.name)
                    .put("title", binding.title)
                    .put("device", binding.device)
                    .put("action", binding.action),
            )
        }
        val actions = JSONArray()
        for ((id, title) in actionList()) {
            actions.put(JSONObject().put("id", id).put("title", title))
        }
        return JSONObject()
            .put("ok", true)
            .put("bindings", array)
            .put("actions", actions)
            .toString()
    }

    /** Static action catalogue; dynamic script:/anim: entries are appended by the service. */
    fun actionList(): List<Pair<String, String>> = listOf(
        ACTION_NONE to "Ничего",
        ACTION_VOLUME_UP to "Громкость +",
        ACTION_VOLUME_DOWN to "Громкость −",
        ACTION_PLAY_PAUSE to "Play / Pause",
        ACTION_NEXT to "Следующий трек",
        ACTION_PREVIOUS to "Предыдущий трек",
        ACTION_STOP_MEDIA to "Остановить воспроизведение",
        ACTION_ALICE to "Алиса",
        ACTION_MUTE to "Событие мьюта (только журнал)",
        ACTION_TOGGLE_SCREEN to "Экран вкл/выкл",
        ACTION_TOGGLE_RING to "Кольцо вкл/выкл",
        ACTION_CLOCK to "Показать часы",
        ACTION_VISUALIZER to "Показать визуализатор",
        ACTION_ANIMATION to "Показать анимацию",
    )

    companion object {
        private const val TAG = "QuasarInputActions"
        private const val KEY_BINDINGS = "input_bindings"
        private const val KEY_ALICE_TARGET = "alice_target"
        private const val ACTION_LAUNCH = "launch"
        private const val KEY_VOLUME_ENABLED = "ring_volume_enabled"
        private const val KEY_VOLUME_ANIM = "ring_volume_anim"
        private const val KEY_VOLUME_STEP = "ring_volume_step"

        internal fun volumeDelta(event: InputEvent, direction: Int, step: Int): Int {
            val count = if (event.type == InputMapper.EV_REL) kotlin.math.abs(event.value.toLong()) else 1L
            return (count * direction * step.coerceIn(1, 5)).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        }

        /** Null dispatches a non-volume remap normally; zero means observe only. */
        internal fun volumeDirection(event: InputEvent, action: String, enabled: Boolean): Int? = when {
            action != ACTION_VOLUME_UP && action != ACTION_VOLUME_DOWN -> null
            event.device != "event2" || !enabled -> 0
            action == ACTION_VOLUME_UP -> 1
            else -> -1
        }

        const val ACTION_NONE = "none"
        const val ACTION_VOLUME_UP = "volume_up"
        const val ACTION_VOLUME_DOWN = "volume_down"
        const val ACTION_PLAY_PAUSE = "play_pause"
        const val ACTION_NEXT = "next"
        const val ACTION_PREVIOUS = "previous"
        const val ACTION_STOP_MEDIA = "stop_media"
        const val ACTION_ALICE = "alice"
        const val ACTION_MUTE = "mute"
        const val ACTION_TOGGLE_SCREEN = "toggle_screen"
        const val ACTION_TOGGLE_RING = "toggle_ring"
        const val ACTION_CLOCK = "clock"
        const val ACTION_VISUALIZER = "visualizer"
        const val ACTION_ANIMATION = "animation"
        const val ACTION_SCRIPT = "script"
        const val ACTION_ANIM = "anim"

        val knownActions: Map<String, String> = mapOf(
            ACTION_VOLUME_UP to "Громкость +",
            ACTION_VOLUME_DOWN to "Громкость −",
            ACTION_PLAY_PAUSE to "Play / Pause",
            ACTION_NEXT to "Следующий трек",
            ACTION_PREVIOUS to "Предыдущий трек",
            ACTION_STOP_MEDIA to "Остановить воспроизведение",
            ACTION_ALICE to "Алиса",
            ACTION_MUTE to "Событие мьюта (только журнал)",
            ACTION_TOGGLE_SCREEN to "Экран вкл/выкл",
            ACTION_TOGGLE_RING to "Кольцо вкл/выкл",
            ACTION_CLOCK to "Показать часы",
            ACTION_VISUALIZER to "Показать визуализатор",
            ACTION_ANIMATION to "Показать анимацию",
        )

        /** Stable display order, matching the physical devices. */
        private val keysInOrder = listOf(
            InputKey.ALICE,
            InputKey.MUTE,
            InputKey.VOLUME_UP,
            InputKey.VOLUME_DOWN,
            InputKey.REMOTE_PLAY_PAUSE,
            InputKey.REMOTE_NEXT,
            InputKey.REMOTE_PREVIOUS,
            InputKey.REMOTE_POWER,
            InputKey.REMOTE_HOME,
            InputKey.REMOTE_BACK,
            InputKey.REMOTE_OK,
            InputKey.REMOTE_UP,
            InputKey.REMOTE_DOWN,
            InputKey.REMOTE_LEFT,
            InputKey.REMOTE_RIGHT,
            InputKey.HEADPHONES,
        )

        private val keyTitles = mapOf(
            InputKey.ALICE to "Кнопка Алисы",
            InputKey.MUTE to "Переключатель мьюта",
            InputKey.VOLUME_UP to "Кольцо · вращение вверх",
            InputKey.VOLUME_DOWN to "Кольцо · вращение вниз",
            InputKey.REMOTE_PLAY_PAUSE to "Пульт · Play/Pause",
            InputKey.REMOTE_NEXT to "Пульт · следующий трек",
            InputKey.REMOTE_PREVIOUS to "Пульт · предыдущий трек",
            InputKey.REMOTE_POWER to "Пульт · питание",
            InputKey.REMOTE_HOME to "Пульт · домой",
            InputKey.REMOTE_BACK to "Пульт · назад",
            InputKey.REMOTE_OK to "Пульт · OK",
            InputKey.REMOTE_UP to "Пульт · вверх",
            InputKey.REMOTE_DOWN to "Пульт · вниз",
            InputKey.REMOTE_LEFT to "Пульт · влево",
            InputKey.REMOTE_RIGHT to "Пульт · вправо",
            InputKey.HEADPHONES to "Разъём наушников",
        )

        private val keyDevices = mapOf(
            InputKey.ALICE to "станция",
            InputKey.MUTE to "станция",
            InputKey.VOLUME_UP to "энкодер громкости",
            InputKey.VOLUME_DOWN to "энкодер громкости",
            InputKey.REMOTE_PLAY_PAUSE to "пульт",
            InputKey.REMOTE_NEXT to "пульт",
            InputKey.REMOTE_PREVIOUS to "пульт",
            InputKey.REMOTE_POWER to "пульт",
            InputKey.REMOTE_HOME to "пульт",
            InputKey.REMOTE_BACK to "пульт",
            InputKey.REMOTE_OK to "пульт",
            InputKey.REMOTE_UP to "пульт",
            InputKey.REMOTE_DOWN to "пульт",
            InputKey.REMOTE_LEFT to "пульт",
            InputKey.REMOTE_RIGHT to "пульт",
            InputKey.HEADPHONES to "станция",
        )

        fun defaultBinding(key: InputKey): String = when (key) {
            InputKey.ALICE -> ACTION_NONE
            InputKey.VOLUME_UP -> ACTION_VOLUME_UP
            InputKey.VOLUME_DOWN -> ACTION_VOLUME_DOWN
            InputKey.MUTE -> ACTION_MUTE
            InputKey.REMOTE_PLAY_PAUSE -> ACTION_PLAY_PAUSE
            InputKey.REMOTE_NEXT -> ACTION_NEXT
            InputKey.REMOTE_PREVIOUS -> ACTION_PREVIOUS
            else -> ACTION_NONE
        }

        private fun parseBindings(raw: String?): Map<InputKey, String> {
            val out = mutableMapOf<InputKey, String>()
            if (raw.isNullOrBlank()) return out
            val json = runCatching { JSONObject(raw) }.getOrNull() ?: return out
            for (key in keysInOrder) {
                val value = json.optString(key.name, "").takeIf { it.isNotBlank() } ?: continue
                out[key] = value
            }
            return out
        }
    }
}
