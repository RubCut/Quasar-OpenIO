package quasar.rubcut.openio.data.bluetooth

internal enum class AudioRole(val id: String, val service: String, val control: String) {
    RECEIVER("receiver", "a2dpsink.A2dpSinkService", "avrcpcontroller.AvrcpControllerService"),
    SENDER("sender", "a2dp.A2dpService", "avrcp.AvrcpTargetService");

    companion object {
        fun parse(value: String): AudioRole = entries.find { it.id == value }
            ?: throw IllegalArgumentException("Выберите режим приёмника или отправителя")
    }
}

internal data class ProfileSnapshot(
    val state: ProfileState,
    val controls: Set<AudioRole>,
    val connected: Boolean,
    val streaming: Boolean,
    val transitioning: Boolean = false,
) {
    // The stock receiver starts both AVRCP services. Keep that configuration
    // until the first role change. A sender must have only the target service.
    val ready get() = when (state) {
        ProfileState.RECEIVER -> AudioRole.RECEIVER in controls
        ProfileState.SENDER -> controls == setOf(AudioRole.SENDER)
        else -> false
    }

    companion object {
        fun parse(dump: String): ProfileSnapshot {
            val state = ProfileState.parse(dump)
            val lines = dump.lineSequence().map { it.trim().removeSuffix(":") }.toSet()
            val controls = AudioRole.entries.filterTo(mutableSetOf()) {
                "Profile: ${it.control.substringAfterLast('.')}" in lines
            }
            val links = lines.filter { it.startsWith("StateMachine: name=A2dp") }.map { it.substringAfter(" state=") }
            return ProfileSnapshot(state, controls, "Connected" in links, "Stream started: true" in lines,
                links.any { it != "Connected" && it != "Disconnected" })
        }
    }
}

internal data class BluetoothSettings(val role: AudioRole, val receiver: String, val sender: String) {
    val activeName: String get() = if (role == AudioRole.RECEIVER) receiver else sender

    fun updated(mode: String?, receiverName: String?, senderName: String?) = BluetoothSettings(
        mode?.let(AudioRole::parse) ?: role,
        receiverName?.let(::validateName) ?: receiver,
        senderName?.let(::validateName) ?: sender,
    )

    private fun validateName(input: String): String {
        val name = input.trim()
        require(name.isNotEmpty() && input.none { it.isISOControl() } &&
            name.toByteArray().size <= 248 && name.toByteArray().toString(Charsets.UTF_8) == name) {
            "Введите имя Bluetooth без управляющих символов, от 1 до 248 байт UTF-8"
        }
        return name
    }
}

/** A missing dump or a partially started profile must never count as a successful switch. */
internal enum class ProfileState(val role: AudioRole?) {
    RECEIVER(AudioRole.RECEIVER), SENDER(AudioRole.SENDER), IDLE(null), UNKNOWN(null);

    companion object {
        fun parse(dump: String): ProfileState {
            val lines = dump.lineSequence().map { it.trim() }.toSet()
            if ("state: ON" !in lines) return UNKNOWN
            fun matches(profile: String, service: String, enabled: Boolean): Boolean {
                val state = if (enabled) "Enabled" else "Disabled"
                val prefix = "SDP A2DP ${profile.lowercase()} handle: "
                val handle = lines.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)?.toIntOrNull()
                    ?: return false
                return ("Profile: $service" in lines) == enabled && "A2DP $profile State: $state" in lines &&
                    (if (enabled) handle > 0 else handle == 0)
            }
            val sourceOff = matches("Source", "A2dpService", false)
            val sinkOff = matches("Sink", "A2dpSinkService", false)
            return when {
                sourceOff && sinkOff -> IDLE
                sourceOff && matches("Sink", "A2dpSinkService", true) -> RECEIVER
                sinkOff && matches("Source", "A2dpService", true) -> SENDER
                else -> UNKNOWN
            }
        }
    }
}

internal interface BluetoothBackend {
    val snapshot: ProfileSnapshot
    fun profile(): ProfileState
    fun name(): String
    fun rename(value: String)
    fun prepareSender()
    fun selectControl(role: AudioRole)
    fun setRunning(role: AudioRole, running: Boolean)
    fun awaitProfile(expected: ProfileState)
}

/** Only one A2DP endpoint may own the native stack. HID and GATT must stay connected. */
internal class BluetoothProfiles(private val backend: BluetoothBackend) {
    fun apply(before: ProfileState, next: BluetoothSettings, save: () -> Unit) {
        check(before != ProfileState.UNKNOWN) { "Не удалось определить состояние профилей Bluetooth" }
        val oldName = backend.name()
        try {
            switch(before, next.role)
            if (backend.name() != next.activeName) backend.rename(next.activeName)
            check(backend.profile().role == next.role && backend.snapshot.ready && backend.name() == next.activeName) {
                "Станция не подтвердила режим или имя Bluetooth"
            }
            save()
        } catch (failure: Exception) {
            val recovered = runCatching {
                switch(backend.profile(), before.role ?: AudioRole.RECEIVER)
                if (backend.name() != oldName) backend.rename(oldName)
            }
            if (recovered.isFailure) throw IllegalStateException("Не удалось восстановить режим Bluetooth. Повторите переключение", failure)
            throw failure
        }
    }

    private fun switch(current: ProfileState, target: AudioRole) {
        if (current.role == target && backend.snapshot.ready) return
        check(current != ProfileState.UNKNOWN) { "Состояние Bluetooth неизвестно" }
        if (target == AudioRole.SENDER) backend.prepareSender()
        current.role?.let {
            backend.setRunning(it, false)
            backend.awaitProfile(ProfileState.IDLE)
        }
        // Starting a fifth profile calls Android 9's onBluetoothReady again and
        // loses the connected remote's counters. Select AVRCP while A2DP is idle.
        backend.selectControl(target)
        backend.setRunning(target, true)
        backend.awaitProfile(if (target == AudioRole.SENDER) ProfileState.SENDER else ProfileState.RECEIVER)
    }
}
