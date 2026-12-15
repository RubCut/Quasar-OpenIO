package quasar.rubcut.openio.service

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackStateTest {
    @Test fun pausedPlayerDoesNotEnablePlayback() {
        assertEquals(MediaState.PAUSED, PlaybackState.resolve(false, false, true))
        assertEquals(MediaState.STOPPED, PlaybackState.resolve(false, false, false))
    }

    @Test fun actualOutputCountsEvenWhenPlayerReflectionIsUnavailable() {
        assertEquals(MediaState.PLAYING, PlaybackState.resolve(true, false, true))
        assertEquals(MediaState.PLAYING, PlaybackState.resolve(false, true, true))
    }

    @Test fun pausedSessionOverridesAnAudioTrackKeptAliveByThePlayer() {
        assertEquals(MediaState.PAUSED, PlaybackState.resolve(true, true, true, listOf(MediaState.PAUSED)))
        assertEquals(MediaState.STOPPED, PlaybackState.resolve(true, false, true, listOf(MediaState.STOPPED)))
        assertEquals(MediaState.PLAYING, PlaybackState.resolve(false, false, true, listOf(MediaState.PLAYING)))
        assertEquals(MediaState.PLAYING, PlaybackState.resolve(true, true, true, listOf(MediaState.PAUSED, MediaState.PLAYING)))
    }
}
