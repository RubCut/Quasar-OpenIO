package quasar.rubcut.openio.data.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicrophoneCapturePolicyTest {
    private fun status(enabled: Boolean, active: Boolean) = MicrophonePassthrough.Status(
        enabled = enabled,
        active = active,
    )

    @Test fun captureRequiresAnActuallyActiveRoute() {
        assertFalse(MicrophoneCapturePolicy.shouldCapture(true, true, status(true, false), false, true))
        assertFalse(MicrophoneCapturePolicy.shouldCapture(true, true, status(false, true), false, true))
        assertTrue(MicrophoneCapturePolicy.shouldCapture(true, true, status(true, true), false, true))
    }

    @Test fun ownershipMasterAndKnownUnmutedSwitchAreRequired() {
        val active = status(true, true)
        assertFalse(MicrophoneCapturePolicy.shouldCapture(false, true, active, false, true))
        assertFalse(MicrophoneCapturePolicy.shouldCapture(true, false, active, false, true))
        assertFalse(MicrophoneCapturePolicy.shouldCapture(true, true, active, true, true))
        assertFalse(MicrophoneCapturePolicy.shouldCapture(true, true, active, null, true))
    }

    @Test fun idleRouteDoesNotOccupyAnInputSlot() {
        assertFalse(MicrophoneCapturePolicy.shouldCapture(true, true, status(true, true), false))
    }
}
