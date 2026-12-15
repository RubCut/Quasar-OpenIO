package quasar.rubcut.openio.data.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BluetoothMusicSessionTest {
    @Test fun limitsSessionSelectionToActiveMusicOnBluetoothMixer() {
        val output = "Output thread 0xe7, name AudioOut_35, tid 18817, type 0 (MIXER):\n" +
            "  Output device: 0x80 (AUDIO_DEVICE_OUT_BLUETOOTH_A2DP)\n"
        val track = "       1    yes  13541    3601 A  0x000 00000001 00000003  44100  3     0\n"
        val unrelated = output.replace("BLUETOOTH_A2DP", "SPEAKER") + track +
            output + track.replace("yes", "no") + track.replace("  3 ", "  1 ") +
            "Record thread 0xef\n" + track + output.replace("MIXER", "DUPLICATING") + track
        assertNull(BluetoothMusicSession.parse(unrelated))
        assertEquals(3601, BluetoothMusicSession.parse(unrelated + output + track))
    }
}
