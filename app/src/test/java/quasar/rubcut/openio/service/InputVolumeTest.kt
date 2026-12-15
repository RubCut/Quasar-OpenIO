package quasar.rubcut.openio.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import quasar.rubcut.openio.domain.model.InputEvent
import quasar.rubcut.openio.domain.model.InputKey

class InputVolumeTest {
    private fun event(type: Int, value: Int) = InputEvent(InputKey.VOLUME_DOWN, "event2", type, 7, value, 0)

    @Test fun relativeDetentsAreNotTruncatedAndRemappingControlsDirection() {
        assertEquals(-12, InputActions.volumeDelta(event(2, -12), -1, 1))
        assertEquals(12, InputActions.volumeDelta(event(2, -12), 1, 1))
        assertEquals(-15, InputActions.volumeDelta(event(2, -3), -1, 5))
        assertEquals(0, InputActions.volumeDelta(event(2, 0), 1, 1))
    }

    @Test fun keyRepeatValueDoesNotDoubleTheDetentAndArithmeticCannotReverseDirection() {
        assertEquals(1, InputActions.volumeDelta(event(1, 2), 1, 1))
        assertEquals(-1, InputActions.volumeDelta(event(1, 2), -1, 1))
        assertEquals(Int.MAX_VALUE, InputActions.volumeDelta(event(2, Int.MIN_VALUE), 1, 5))
        assertEquals(Int.MIN_VALUE, InputActions.volumeDelta(event(2, Int.MIN_VALUE), -1, 5))
    }

    @Test fun actualKeyDetentsFromTwentyPlusFifteenMinusSevenEndAtTwentyEight() {
        var level = 20
        repeat(15) {
            val up = InputEvent(InputKey.VOLUME_UP, "event2", 1, 104, 1, 0)
            level += InputActions.volumeDelta(up, 1, 1)
        }
        repeat(7) {
            val down = InputEvent(InputKey.VOLUME_DOWN, "event2", 1, 109, 1, 0)
            level += InputActions.volumeDelta(down, -1, 1)
        }
        assertEquals(28, level)
    }

    @Test fun volumeEnabledControlsOnlyLocalWritesAndRemoteRemapsStillDispatch() {
        val remote = event(1, 1).copy(device = "event4")
        assertEquals(0, InputActions.volumeDirection(remote, InputActions.ACTION_VOLUME_UP, true))
        assertEquals(0, InputActions.volumeDirection(remote, InputActions.ACTION_VOLUME_UP, false))
        assertNull(InputActions.volumeDirection(remote, "script:custom", true))
        assertNull(InputActions.volumeDirection(remote, InputActions.ACTION_TOGGLE_SCREEN, false))
        assertEquals(0, InputActions.volumeDirection(event(1, 1), InputActions.ACTION_VOLUME_UP, false))
        assertEquals(1, InputActions.volumeDirection(event(1, 1), InputActions.ACTION_VOLUME_UP, true))
        assertEquals(-1, InputActions.volumeDirection(event(1, 1), InputActions.ACTION_VOLUME_DOWN, true))
    }
}
