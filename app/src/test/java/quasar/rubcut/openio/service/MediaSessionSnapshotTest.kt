package quasar.rubcut.openio.service

import org.junit.Assert.*
import org.junit.Test

class MediaSessionSnapshotTest {
    private fun session(pkg: String, code: Int?, active: Boolean = true) = """
        $pkg session
          package=$pkg
          active=$active
          state=${code?.let { "PlaybackState {state=$it, position=67816, speed=0.0}" } ?: "null"}
    """.trimIndent()

    @Test fun pausedCastIsAuthoritativeAndNullBluetoothStateDoesNotCountAsPlaying() {
        val sample = MediaSessionSnapshot.parse("MEDIA SESSION SERVICE\n" + session("cast", 2) + "\n" + session("bluetooth", null))!!
        assertEquals(listOf(MediaState.PAUSED), sample.states)
        assertTrue(sample.playingPackages.isEmpty())
        assertEquals(MediaState.PAUSED, PlaybackState.resolve(true, true, true, sample.states))
    }

    @Test fun playingSessionIsRetainedAlongsidePausedOrInactiveSessions() {
        val sample = MediaSessionSnapshot.parse("MEDIA SESSION SERVICE\n" + session("cast", 2) + "\n" + session("music", 3) + "\n" + session("old", 3, false))!!
        assertEquals(listOf(MediaState.PAUSED, MediaState.PLAYING), sample.states)
        assertEquals(listOf("music"), sample.playingPackages)
    }

    @Test fun invalidRootResultIsRejectedAndNoSessionsAllowAudioFallback() {
        assertNull(MediaSessionSnapshot.parse("Permission Denial: can't dump"))
        val sample = MediaSessionSnapshot.parse("MEDIA SESSION SERVICE\nSessions Stack - have 0 sessions")!!
        assertTrue(sample.states.isEmpty())
        assertEquals(MediaState.PLAYING, PlaybackState.resolve(true, false, false, sample.states))
    }

    @Test fun observerEventsUseTheSamePauseAuthorityAndRejectStaleOrMalformedInput() {
        val parsed = MediaSessionSnapshot.parseObserver("OPENIO_MEDIA\t1000\t2,3\tcom.music", 1010)!!
        assertEquals(1000L, parsed.second)
        assertEquals(listOf(MediaState.PAUSED, MediaState.PLAYING), parsed.first.states)
        assertEquals(listOf("com.music"), parsed.first.playingPackages)
        val paused = MediaSessionSnapshot.parseObserver("OPENIO_MEDIA\t1100\t2\t", 1110)!!.first
        assertEquals(MediaState.PAUSED, PlaybackState.resolve(true, true, true, paused.states))
        assertTrue(MediaSessionSnapshot.parseObserver("OPENIO_MEDIA\t1200\t\t", 1200)!!.first.states.isEmpty())
        assertNull(MediaSessionSnapshot.parseObserver("OPENIO_MEDIA\t1000\t3\tx", 4000))
        assertNull(MediaSessionSnapshot.parseObserver("OPENIO_MEDIA\t2000\t3\tx", 1000))
        assertNull(MediaSessionSnapshot.parseObserver("OPENIO_MEDIA\t1000\tx\tx", 1000))
        assertNull(MediaSessionSnapshot.parseObserver("OPENIO_MEDIA\t1000\t99\tx", 1000))
        assertNull(MediaSessionSnapshot.parseObserver("OPENIO_MEDIA\t1000\t3\tx y", 1000))
        assertNull(MediaSessionSnapshot.parseObserver("OPENIO_MEDIA_ERROR SecurityException", 1000))
    }
}
