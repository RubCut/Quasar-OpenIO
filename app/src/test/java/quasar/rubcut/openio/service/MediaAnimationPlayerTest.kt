package quasar.rubcut.openio.service

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.render.GifAnimation
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class MediaAnimationPlayerTest {
    private val clip = GifAnimation(25, 16, listOf(GifAnimation.Frame(IntArray(400) { 0xFFFFFF }, 20)), false)
    private val defaults = MediaAnimationPlayer.Config(true, "resume", "pause", null)

    @Test fun initialStateAndRepeatedPollsDoNotPlayButEachTransitionUsesPreparedClipImmediately() {
        val loaded = mutableListOf<String>()
        val played = mutableListOf<String>()
        val player = MediaAnimationPlayer(defaults, { loaded.add(it); clip }, {}, { _, id -> played.add(id) })
        player.prepare()
        assertEquals(listOf("resume", "pause"), loaded)
        player.setActive(true)
        repeat(10) { player.onState(MediaState.PAUSED) }
        assertTrue(played.isEmpty())
        repeat(10) { player.onState(MediaState.PLAYING) }
        assertEquals(listOf("resume"), played)
        player.onState(MediaState.PAUSED)
        player.onState(MediaState.PLAYING)
        player.onState(MediaState.PAUSED)
        player.onState(MediaState.STOPPED)
        player.onState(MediaState.PAUSED)
        assertEquals(listOf("resume", "pause", "resume", "pause"), played)
        assertEquals(2, loaded.size) // decode never happens on the event path
    }

    @Test fun disabledOrStockOwnershipTracksStateWithoutReplayingEventsWhenEnabledAgain() {
        val played = mutableListOf<String>()
        val player = MediaAnimationPlayer(defaults, { clip }, {}, { _, id -> played.add(id) })
        player.prepare()
        player.onState(MediaState.PAUSED)
        player.onState(MediaState.PLAYING)
        player.setActive(true)
        player.onState(MediaState.PLAYING)
        assertTrue(played.isEmpty())
        player.configure(defaults.copy(enabled = false))
        player.onState(MediaState.PAUSED)
        player.configure(defaults)
        player.onState(MediaState.PAUSED)
        assertTrue(played.isEmpty())
        player.onState(MediaState.PLAYING)
        assertEquals(listOf("resume"), played)
    }

    @Test fun anObsoleteSlowDecodeCannotReplaceNewClipsOrReplayAnOldTransition() {
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val played = mutableListOf<String>()
        val player = MediaAnimationPlayer(defaults, {
            if (it == "resume") {
                loading.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            clip
        }, {}, { _, id -> played.add(id) })
        player.setActive(true)
        player.onState(MediaState.PAUSED)
        val oldLoader = thread { player.prepare() }
        try {
            assertTrue(loading.await(5, TimeUnit.SECONDS))
            player.configure(defaults.copy(play = "new-resume", pause = "new-pause"))
            player.prepare()
        } finally { release.countDown(); oldLoader.join(5000) }
        assertFalse(oldLoader.isAlive)
        player.onState(MediaState.PLAYING)
        assertEquals(listOf("new-resume"), played)
        player.onState(MediaState.PAUSED)
        assertEquals(listOf("new-resume", "new-pause"), played)
    }

    @Test fun missingClipsAndExplicitlyEmptyStopDoNotLeaveQueuedAnimations() {
        val played = mutableListOf<String>()
        val player = MediaAnimationPlayer(defaults.copy(play = "missing", stop = ""), { if (it == "missing") null else clip }, {}, { _, id -> played.add(id) })
        player.prepare()
        player.setActive(true)
        player.onState(MediaState.PAUSED)
        player.onState(MediaState.PLAYING)
        assertTrue(played.isEmpty())
        player.onState(MediaState.PAUSED)
        player.onState(MediaState.STOPPED)
        assertEquals(listOf("pause"), played)
    }
}
