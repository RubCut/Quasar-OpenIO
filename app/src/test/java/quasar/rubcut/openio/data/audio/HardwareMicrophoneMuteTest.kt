package quasar.rubcut.openio.data.audio

import org.junit.Assert.*
import org.junit.Test

class HardwareMicrophoneMuteTest {
    private class Device(var state: Boolean? = false) : HardwareMicrophoneMute.Device {
        var writes = 0
        var writable = true
        override fun muted() = state
        override fun setMuted(muted: Boolean) {
            writes++
            if (writable) state = muted
        }
    }

    private class Ownership(var state: Boolean = false) : HardwareMicrophoneMute.Ownership {
        var writable = true
        override fun owned() = state
        override fun saveOwned(owned: Boolean): Boolean {
            if (writable) state = owned
            return writable
        }
    }

    @Test fun onlyTheMuteSetByThisControllerIsRemoved() {
        val device = Device()
        val ownership = Ownership()
        val mute = HardwareMicrophoneMute(device, ownership)
        assertTrue(mute.apply(true).ok)
        assertEquals(true, device.state)
        assertTrue(ownership.state)
        assertTrue(mute.apply(false).ok)
        assertEquals(false, device.state)
        assertFalse(ownership.state)
        assertEquals(2, device.writes)
    }

    @Test fun anExistingMuteBelongsToSomeoneElse() {
        val device = Device(true)
        val mute = HardwareMicrophoneMute(device, Ownership())
        assertTrue(mute.apply(true).ok)
        assertTrue(mute.apply(false).ok)
        assertEquals(true, device.state)
        assertEquals(0, device.writes)
    }

    @Test fun ownershipSurvivesAServiceRestart() {
        val device = Device()
        val ownership = Ownership()
        assertTrue(HardwareMicrophoneMute(device, ownership).apply(true).ok)
        assertTrue(HardwareMicrophoneMute(device, ownership).apply(false).ok)
        assertEquals(false, device.state)
    }

    @Test fun missingSwitchStateMutesInsteadOfUnmuting() {
        val device = Device()
        assertTrue(HardwareMicrophoneMute(device, Ownership()).apply(null).ok)
        assertEquals(true, device.state)
    }

    @Test fun rejectedSystemWriteCannotReportSuccess() {
        val device = Device().apply { writable = false }
        assertFalse(HardwareMicrophoneMute(device, Ownership()).apply(true).ok)
    }

    @Test fun failedJournalStillMutesButDoesNotAllowUnmute() {
        val device = Device()
        val ownership = Ownership().apply { writable = false }
        val mute = HardwareMicrophoneMute(device, ownership)
        assertFalse(mute.apply(true).ok)
        assertEquals(true, device.state)
        assertFalse(mute.apply(false).ok)
        assertEquals(true, device.state)
    }

    @Test fun unreadableSystemStateDoesNotAllowAnyUnmute() {
        val device = Device(null)
        assertFalse(HardwareMicrophoneMute(device, Ownership(true)).apply(false).ok)
        assertEquals(0, device.writes)
    }
}
