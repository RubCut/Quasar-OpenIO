package quasar.rubcut.openio.data.root

import org.junit.Assert.*
import org.junit.Test

class GuardProcessTest {
    @Test fun onlyLiveProcessWithSameStartTimeCanReplaceFullProbe() {
        val status = "STANDALONE guard=1 owner=245 watch=444:6470830"
        val identity = checkNotNull(GuardProcess.fromStatus(status, 245))
        fun stat(state: String, start: Long) = "444 (name with ) spaces) $state " + "0 ".repeat(18) + "$start 0 0"
        assertTrue(identity.matches(stat("S", 6470830)))
        assertFalse(identity.matches(stat("R", 6470831)))
        assertFalse(identity.matches(stat("Z", 6470830)))
        assertFalse(identity.matches(stat("T", 6470830)))
        assertFalse(identity.matches("444 (short) S"))
        assertNull(GuardProcess.fromStatus(status, 24))
        assertNull(GuardProcess.fromStatus("STANDALONE guard=1 owner=245", 245))
        assertNull(GuardProcess.fromStatus("RELEASED guard=0 pid=0 owner=245 watch=444:6470830", 245))
    }
}
