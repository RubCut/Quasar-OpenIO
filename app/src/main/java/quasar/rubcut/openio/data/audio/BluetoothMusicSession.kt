package quasar.rubcut.openio.data.audio

import quasar.rubcut.openio.data.root.RootShell

/** Android 9 rejects a global Visualizer on the duplicating A2DP output. */
internal class BluetoothMusicSession {
    private val shell = RootShell(1_500)
    private var nextCheck = 0L
    private var session = 0

    fun select(bluetoothOutput: Boolean, now: Long): Int {
        if (!bluetoothOutput) {
            session = 0
            nextCheck = 0
        } else if (now >= nextCheck) {
            val result = shell.run("dumpsys media.audio_flinger | grep -E '^Output thread|^Record thread|^  Output device:|^ +[^ ]+ +([0-9]+ +)?yes +[0-9]+ +[0-9]+ A ' ")
            if (result.ok) session = parse(result.output) ?: 0
            nextCheck = now + if (session == 0) 600 else 1_500
        }
        return session
    }

    companion object {
        // T Name Active Client Session S Flags Format Mask SRate ST ... (ST 3 = MUSIC).
        private val music = Regex("""^\s*(?:\S+\s+)?\d+\s+yes\s+\d+\s+(\d+)\s+A\s+(?:\S+\s+){4}3\s+""")

        fun parse(dump: String): Int? {
            var mixer = false
            var a2dp = false
            for (line in dump.lineSequence()) {
                when {
                    line.startsWith("Output thread") || line.startsWith("Record thread") -> {
                        mixer = line.startsWith("Output thread") && line.contains("(MIXER)")
                        a2dp = false
                    }
                    line.startsWith("  Output device:") -> a2dp = line.contains("AUDIO_DEVICE_OUT_BLUETOOTH_A2DP")
                    mixer && a2dp -> music.find(line)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
                }
            }
            return null
        }
    }
}
