package quasar.rubcut.openio.data.audio

/** Opening an idle recorder can exhaust the vendor's two input slots. */
internal object MicrophoneCapturePolicy {
    fun shouldCapture(
        ownsDisplay: Boolean,
        masterEnabled: Boolean,
        microphone: MicrophonePassthrough.Status,
        hardwareMuted: Boolean?,
        requested: Boolean = false,
    ): Boolean = requested && ownsDisplay && masterEnabled && microphone.enabled && microphone.active && hardwareMuted == false
}
