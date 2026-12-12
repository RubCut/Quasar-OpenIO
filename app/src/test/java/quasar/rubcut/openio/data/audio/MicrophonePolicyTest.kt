package quasar.rubcut.openio.data.audio

import org.junit.Assert.*
import org.junit.Test

class MicrophonePolicyTest {
    private fun dump(active: Int, device: String = "80000004") = """
        - Available input devices:
          - type: AUDIO_DEVICE_IN_BUILTIN_MIC
        HW Modules dump:
          - type: AUDIO_DEVICE_IN_REMOTE_VOICE
        Outputs dump:
        Inputs dump:
        - Input 142 dump:
         Devices $device
         Audio Sessions:
           Audio session 1:
           - owner uid: 10039
           - input source: 1
           - active count: $active
        Streams dump:
    """.trimIndent()

    @Test fun activeFrozenSdkCaptureBlocksAcquisition() {
        val policy = MicrophonePolicy.inspect(dump(1))
        assertTrue(policy.readable)
        assertTrue(policy.builtInAvailable)
        assertEquals(listOf(MicrophonePolicy.Capture(10039, 1)), policy.captures)
    }

    @Test fun inactiveOpenInputIsNotReportedAsActive() {
        assertTrue(MicrophonePolicy.inspect(dump(0)).captures.isEmpty())
    }

    @Test fun remoteVoiceDoesNotCountAsBuiltInCapture() {
        assertTrue(MicrophonePolicy.inspect(dump(1, "88000000")).captures.isEmpty())
    }

    @Test fun incompleteOrPermissionDeniedDumpCannotAuthorizeAcquisition() {
        assertFalse(MicrophonePolicy.inspect("Permission Denial").readable)
        assertFalse(MicrophonePolicy.inspect("Inputs dump:").readable)
        assertFalse(MicrophonePolicy.inspect(dump(1).substringBefore("Streams dump:")).readable)
    }

    @Test fun unsupportedCaptureFormatFailsClosed() {
        assertFalse(MicrophonePolicy.inspect(dump(1).replace("active count: 1", "active: 1")).readable)
        assertFalse(MicrophonePolicy.inspect(dump(1).replace("Devices 80000004", "Device: unknown")).readable)
    }
}
