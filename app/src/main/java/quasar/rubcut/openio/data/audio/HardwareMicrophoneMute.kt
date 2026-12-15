package quasar.rubcut.openio.data.audio

/** Mirrors the hardware switch into Android's global mic gate, preserving a pre-existing mute. */
class HardwareMicrophoneMute(private val device: Device, private val ownership: Ownership) {
    interface Device {
        fun muted(): Boolean?
        fun setMuted(muted: Boolean)
    }

    interface Ownership {
        fun owned(): Boolean
        fun saveOwned(owned: Boolean): Boolean
    }

    private var owned = ownership.owned()

    /** Unknown hardware state is fail-closed. Release never unmutes a pressed switch. */
    @Synchronized
    fun apply(hardwareMuted: Boolean?): MicrophonePassthrough.Result {
        return try {
            val current = device.muted()
                ?: return failure("Не удалось прочитать системный mute микрофона")
            if (hardwareMuted != false) {
                if (!current) {
                    device.setMuted(true)
                    if (device.muted() != true) return failure("Android не включил mute микрофона")
                    owned = true
                }
                // Save after muting: a crash can leave the mic muted, never falsely claim ownership.
                if (owned && !ownership.owned() && !ownership.saveOwned(true)) {
                    return failure("Не удалось сохранить состояние mute микрофона")
                }
            } else if (owned) {
                // Clear the journal before unmuting, so a crash cannot undo a later external mute.
                if (!ownership.saveOwned(false)) {
                    return failure("Не удалось сохранить состояние mute микрофона")
                }
                if (current) {
                    device.setMuted(false)
                    if (device.muted() != false) return failure("Android не снял mute микрофона")
                }
                owned = false
            }
            MicrophonePassthrough.Result(true)
        } catch (error: Exception) {
            failure("Не удалось применить mute микрофона: ${error.message}")
        }
    }

    private fun failure(message: String) = MicrophonePassthrough.Result(false, message)
}
