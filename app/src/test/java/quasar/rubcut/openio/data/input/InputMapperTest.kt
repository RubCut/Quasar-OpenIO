package quasar.rubcut.openio.data.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import quasar.rubcut.openio.domain.model.InputKey

class InputMapperTest {
    @Test fun onlyPhysicalAliceDownTriggersAButtonAction() {
        assertEquals(InputKey.ALICE, InputMapper.map("event0", 1, 582, 1))
        assertNull(InputMapper.map("event0", 1, 582, 2))
        assertNull(InputMapper.map("event0", 1, 582, 0))
        assertNull(InputMapper.map("event4", 1, 217, 1))
        assertEquals(InputKey.MUTE, InputMapper.map("event0", 5, 14, 1))
    }

    @Test fun rotaryPressAndHoldChangeVolumeButReleaseDoesNot() {
        for (value in 1..2) {
            assertEquals(InputKey.VOLUME_UP, InputMapper.map("event2", 1, 104, value))
            assertEquals(InputKey.VOLUME_DOWN, InputMapper.map("event2", 1, 109, value))
        }
        assertNull(InputMapper.map("event2", 1, 104, 0))
        assertNull(InputMapper.map("event2", 1, 109, 0))
    }

    @Test fun remoteVolumeHoldRepeatsButPlaybackHoldDoesNot() {
        assertEquals(InputKey.VOLUME_UP, InputMapper.map("event4", 1, 115, 2))
        assertEquals(InputKey.VOLUME_DOWN, InputMapper.map("event4", 1, 114, 2))
        assertEquals(InputKey.REMOTE_PLAY_PAUSE, InputMapper.map("event4", 1, 164, 1))
        assertNull(InputMapper.map("event4", 1, 164, 2))
        assertNull(InputMapper.map("event4", 1, 115, 0))
    }

    @Test fun relativeEncoderDirectionAndDeviceAreRespected() {
        assertEquals(InputKey.VOLUME_UP, InputMapper.map("event2", 2, 7, 3))
        assertEquals(InputKey.VOLUME_DOWN, InputMapper.map("event2", 2, 7, -3))
        assertNull(InputMapper.map("event2", 2, 7, 0))
        assertNull(InputMapper.map("event4", 2, 7, 3))
    }
}
