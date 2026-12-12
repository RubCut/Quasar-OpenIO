package quasar.rubcut.openio.data.audio

/** Read-only parsing of Android 9 AudioPolicy's actual inputs, not stale AudioService history. */
object MicrophonePolicy {
    data class Capture(val uid: Int, val source: Int)
    data class Snapshot(val readable: Boolean, val builtInAvailable: Boolean, val captures: List<Capture>)

    fun inspect(dump: String): Snapshot {
        var readable = dump.contains("Inputs dump:") && dump.contains("Available input devices:") &&
            dump.contains("HW Modules dump:") && dump.contains("Streams dump:")
        val available = dump.substringAfter("Available input devices:", "")
            .substringBefore("HW Modules dump:")
        val inputs = dump.substringAfter("Inputs dump:", "").substringBefore("Streams dump:")
        val captures = mutableListOf<Capture>()
        val blocks = inputs.split(Regex("(?m)^\\s*- Input "))
        if (blocks.first().isNotBlank()) readable = false
        for (input in blocks.drop(1)) {
            // 0x80000004 is AUDIO_DEVICE_IN_BUILTIN_MIC (unsigned dump without 0x).
            if (!Regex("(?m)^\\s*Devices (?:0x)?[0-9a-fA-F]+\\s*$").containsMatchIn(input)) {
                readable = false
                continue
            }
            if (!Regex("(?m)^\\s*Devices (?:0x)?80000004\\s*$").containsMatchIn(input)) continue
            for (session in input.split("Audio session ").drop(1)) {
                val uid = Regex("owner uid:\\s*(\\d+)").find(session)?.groupValues?.get(1)?.toIntOrNull()
                val source = Regex("input source:\\s*(\\d+)").find(session)?.groupValues?.get(1)?.toIntOrNull()
                val active = Regex("active count:\\s*(\\d+)").find(session)?.groupValues?.get(1)?.toIntOrNull()
                if (uid == null || source == null || active == null) readable = false
                else if (active > 0) captures += Capture(uid, source)
            }
        }
        return Snapshot(readable, available.contains("AUDIO_DEVICE_IN_BUILTIN_MIC"), captures)
    }
}
