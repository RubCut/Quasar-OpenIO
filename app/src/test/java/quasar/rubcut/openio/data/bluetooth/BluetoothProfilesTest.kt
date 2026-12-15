package quasar.rubcut.openio.data.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothProfilesTest {
    private val initial = BluetoothSettings(AudioRole.RECEIVER, "Кухня", "В наушники")
    private val radio = Radio()
    private val profiles = BluetoothProfiles(radio)

    @Test fun realDumpRequiresMatchingNativeServiceAndSdpRecord() {
        val dump = """
              state: ON
            Profile: A2dpService
            A2DP Source State: Enabled
            A2DP Sink State: Disabled
              SDP A2DP source handle: 65540
              SDP A2DP sink handle: 0
        """.trimIndent()
        assertEquals(ProfileState.SENDER, ProfileState.parse(dump))
        assertEquals(ProfileState.UNKNOWN, ProfileState.parse(dump.replace("65540", "0")))
        assertEquals(ProfileState.UNKNOWN, ProfileState.parse(dump.replace("A2dpService", "A2dpSinkService")))
        assertEquals(ProfileState.UNKNOWN, ProfileState.parse(dump.replace("Disabled", "Enabled")))
        assertEquals(ProfileState.UNKNOWN, ProfileState.parse(""))
        val idle = dump.replace("Profile: A2dpService", "").replace("Enabled", "Disabled").replace("65540", "0")
        assertEquals(ProfileState.IDLE, ProfileState.parse(idle))
        assertEquals(ProfileState.RECEIVER, ProfileState.parse(idle.replace("Sink State: Disabled", "Sink State: Enabled")
            .replace("sink handle: 0", "sink handle: 65541") + "\nProfile: A2dpSinkService"))
    }

    @Test fun inactiveNameDoesNotTouchTheRadioAndIsAppliedOnSwitch() {
        val updated = initial.updated(null, null, "  Зал 🎵  ")
        profiles.apply(radio.state, updated) {}
        assertTrue(radio.actions.isEmpty())
        profiles.apply(radio.state, updated.updated("sender", null, null)) {}
        assertEquals(listOf("prepare", "receiver off", "sender control", "sender on", "Зал 🎵"), radio.actions)
        profiles.apply(radio.state, updated) {}
        assertEquals("Кухня", radio.name())
        assertEquals(ProfileState.RECEIVER, radio.state)
        assertEquals(AudioRole.RECEIVER, radio.control)
    }

    @Test fun remoteControlAndAudioLinkAreDifferentProfiles() {
        val idle = "Profile: AvrcpTargetService:\nProfile: AvrcpControllerService\n" +
            "  StateMachine: name=AvrcpControllerSM state=Connected\n    Stream started: false\n"
        val stock = ProfileSnapshot.parse(idle)
        assertEquals(AudioRole.entries.toSet(), stock.controls)
        assertTrue(stock.copy(state = ProfileState.RECEIVER).ready)
        assertTrue(!stock.copy(state = ProfileState.SENDER).ready)
        assertTrue(!stock.connected && !stock.streaming)
        val playing = ProfileSnapshot.parse(idle + "  StateMachine: name=A2dpSinkStateMachine state=Connected\n    Stream started: true")
        assertTrue(playing.connected && playing.streaming)
        val pending = ProfileSnapshot.parse(idle + "  StateMachine: name=A2dpStateMachine state=Disconnecting")
        assertTrue(pending.transitioning && !pending.connected)
    }

    @Test fun restoresMissingControlBeforeAcceptingSameRole() {
        radio.control = null
        profiles.apply(radio.state, initial) { assertTrue(radio.snapshot.ready) }
        assertEquals(listOf("receiver off", "receiver control", "receiver on"), radio.actions)
    }

    @Test fun losingControlDuringStartRollsBackWithoutSaving() {
        radio.loseSenderControl = true
        assertThrows(IllegalStateException::class.java) {
            profiles.apply(radio.state, initial.copy(role = AudioRole.SENDER)) { throw AssertionError() }
        }
        assertEquals(ProfileState.RECEIVER, radio.state)
        assertTrue(radio.snapshot.ready)
        assertEquals(initial.activeName, radio.name())
    }

    @Test fun rejectsInvalidNamesBeforeSwitchingAndCountsUtf8Bytes() {
        for (text in listOf(" ", "abc\n", "x\u0000x", "я".repeat(125), "\ud800")) {
            assertThrows(IllegalArgumentException::class.java) { initial.updated("sender", null, text) }
        }
        assertEquals("я".repeat(124), initial.updated(null, null, "я".repeat(124)).sender)
        assertThrows(IllegalArgumentException::class.java) { initial.updated("bad", null, null) }
    }

    @Test fun failedStartRestartsPreviousProfileWithoutSaving() {
        radio.failStart = true
        assertThrows(IllegalStateException::class.java) {
            profiles.apply(radio.state, initial.copy(role = AudioRole.SENDER)) { throw AssertionError() }
        }
        assertEquals(ProfileState.RECEIVER, radio.state)
        assertEquals(AudioRole.RECEIVER, radio.control)
        assertEquals("Кухня", radio.name())
    }

    @Test fun rejectedNameRollsBackProfileAndAdapterName() {
        radio.ignoreRename = true
        assertThrows(IllegalStateException::class.java) {
            profiles.apply(radio.state, initial.copy(role = AudioRole.SENDER)) { throw AssertionError() }
        }
        assertEquals(ProfileState.RECEIVER, radio.state)
        assertEquals("Кухня", radio.name())
    }

    @Test fun failedSaveRevertsBothChanges() {
        assertThrows(IllegalStateException::class.java) {
            profiles.apply(radio.state, initial.copy(role = AudioRole.SENDER)) { error("write failed") }
        }
        assertEquals(ProfileState.RECEIVER, radio.state)
        assertEquals("Кухня", radio.name())
    }

    @Test fun interruptedSwitchRecoversFromIdleButDoesNotGuessFromMissingDump() {
        assertThrows(IllegalStateException::class.java) { profiles.apply(ProfileState.UNKNOWN, initial) {} }
        assertTrue(radio.actions.isEmpty())
        radio.state = ProfileState.IDLE
        profiles.apply(radio.state, initial) {}
        assertEquals(listOf("receiver control", "receiver on"), radio.actions)
    }

    private class Radio : BluetoothBackend {
        var state = ProfileState.RECEIVER
        var control: AudioRole? = AudioRole.RECEIVER
        override val snapshot get() = ProfileSnapshot(state, setOfNotNull(control), false, false)
        var loseSenderControl = false
        var failStart = false
        var ignoreRename = false
        private var localName = "Кухня"
        val actions = mutableListOf<String>()
        override fun profile() = state
        override fun name() = localName
        override fun rename(value: String) {
            actions.add(value)
            if (!ignoreRename) localName = value
        }
        override fun prepareSender() { actions.add("prepare") }
        override fun selectControl(role: AudioRole) {
            assertEquals(ProfileState.IDLE, state)
            control = role
            actions.add("${role.id} control")
        }
        override fun setRunning(role: AudioRole, running: Boolean) {
            actions.add("${role.id} ${if (running) "on" else "off"}")
            if (running) {
                assertEquals(role, control)
                assertEquals(ProfileState.IDLE, state)
                if (failStart && role == AudioRole.SENDER) error("sender unavailable")
                state = ProfileState.entries.single { it.role == role }
                if (loseSenderControl && role == AudioRole.SENDER) control = null
            } else {
                assertEquals(state.role, role)
                state = ProfileState.IDLE
            }
        }
        override fun awaitProfile(expected: ProfileState) = assertEquals(expected, state)
    }
}
