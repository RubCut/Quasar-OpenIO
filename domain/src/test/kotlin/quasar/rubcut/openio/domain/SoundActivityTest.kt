package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.audio.SoundActivity

class SoundActivityTest {
    @Test fun startsOnSoundAndWaitsForOneContinuousSilenceWindow() {
        val signal = SoundActivity()
        assertFalse(signal.isActive(0, 1000))
        signal.observe(.2, 0)
        assertTrue(signal.isActive(0, 1000))
        signal.observe(0.0, 500)
        assertTrue(signal.isActive(999, 1000))
        assertFalse(signal.isActive(1000, 1000))
    }

    @Test fun aNewSoundRestartsTheSilenceCountdown() {
        val signal = SoundActivity()
        signal.observe(.3, 0)
        signal.observe(0.0, 700)
        signal.observe(.01, 900)
        signal.observe(0.0, 1000)
        assertTrue(signal.isActive(1500, 1000))
        assertTrue(signal.isActive(1899, 1000))
        assertFalse(signal.isActive(1900, 1000))
    }

    @Test fun timeoutCanBeChangedWithoutWaitingForAnotherSound() {
        val signal = SoundActivity()
        signal.observe(.1, 100)
        assertFalse(signal.isActive(1600, 1000))
        assertTrue(signal.isActive(1600, 2000))
        assertEquals(1500L, signal.silenceForMs(1600))
    }

    @Test fun noiseAndInvalidSamplesDoNotKeepTheVisualizerAlive() {
        val signal = SoundActivity()
        for (level in listOf(0.0, .0001, .001, Double.NaN, Double.POSITIVE_INFINITY, -1.0)) signal.observe(level, 0)
        assertFalse(signal.isActive(0, 1000))
        signal.observe(.1, 100)
        signal.observe(.2, 50) // Late callbacks cannot extend or move history back.
        assertEquals(1000L, signal.silenceForMs(1100))
        assertFalse(signal.isActive(1100, 1000))
    }

    @Test fun missingCallbacksExpireAndResetDropsTheOldSession() {
        val signal = SoundActivity()
        signal.observe(.1, 0)
        assertEquals(.1, signal.rms(100), .00001)
        assertEquals(0.0, signal.rms(501), .00001)
        assertFalse(signal.isActive(2000, 1000))
        signal.reset()
        assertNull(signal.silenceForMs(2000))
        assertFalse(signal.isActive(2000, 60000))
    }
}
