package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.audio.SoundActivity

class SoundActivityTest {
    @Test fun briefSoundsNeverStartTheVisualizerEvenDuringTheSilenceHold() {
        val signal = SoundActivity()
        for (at in 0L..900L step 100) {
            signal.observe(.2, at)
            assertFalse(signal.isActive(at, 1000, 1000))
        }
        signal.observe(0.0, 950)
        assertFalse(signal.isActive(1100, 1000, 1000))
        assertEquals(0L, signal.soundForMs(1100))
    }

    @Test fun sustainedSoundQualifiesThenUsesAnIndependentSilenceTimeout() {
        val signal = SoundActivity()
        for (at in 0L..1000L step 100) signal.observe(.2, at)
        assertTrue(signal.isActive(1000, 2300, 1000))
        assertEquals(1000L, signal.soundForMs(1000))
        signal.observe(0.0, 1100)
        assertTrue(signal.isActive(3299, 2300, 1000))
        assertFalse(signal.isActive(3300, 2300, 1000))
    }

    @Test fun separateShortSoundsDoNotAccumulateIntoOneLongSound() {
        val signal = SoundActivity()
        for (at in 0L..800L step 100) signal.observe(.2, at)
        signal.observe(0.0, 900)
        for (at in 1000L..1800L step 100) signal.observe(.2, at)
        assertFalse(signal.isActive(1800, 1000, 1000))
        signal.observe(.2, 1900)
        signal.observe(.2, 2000)
        assertTrue(signal.isActive(2000, 1000, 1000))
    }

    @Test fun missingCallbacksCannotQualifySoundAndANewSessionWaitsAgain() {
        val signal = SoundActivity()
        signal.observe(.2, 0)
        assertFalse(signal.isActive(1000, 5000, 1000))
        for (at in 2000L..3000L step 100) signal.observe(.2, at)
        assertTrue(signal.isActive(3000, 1000, 1000))
        signal.observe(.2, 5000)
        assertFalse(signal.isActive(5000, 1000, 1000))
        signal.reset()
        assertFalse(signal.isActive(5000, 1000, 1000))
    }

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
