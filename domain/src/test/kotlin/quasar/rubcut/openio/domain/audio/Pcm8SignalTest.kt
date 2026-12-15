package quasar.rubcut.openio.domain.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Pcm8SignalTest {
    @Test fun silenceAndDcOffsetAreNotSound() {
        assertEquals(0.0, Pcm8Signal.rms(ByteArray(128) { 128.toByte() }), 0.0)
        assertEquals(0.0, Pcm8Signal.rms(ByteArray(128) { 160.toByte() }), 0.0)
        assertEquals(0.0, Pcm8Signal.rms(byteArrayOf()), 0.0)
    }

    @Test fun removesLowLevelQuantizationDither() {
        assertEquals(0.0, Pcm8Signal.rms(ByteArray(128) { (if (it % 2 == 0) 127 else 129).toByte() }), 0.0)
    }

    @Test fun reportsAlternatingSignalAmplitude() {
        val waveform = ByteArray(128) { (if (it % 2 == 0) 64 else 192).toByte() }
        assertTrue(Pcm8Signal.rms(waveform) > 0.49)
    }
}
