package quasar.rubcut.openio.service

/** Narrow parser for Android 9's media-session dump; metadata is never retained. */
data class MediaSessionSnapshot(val states: List<MediaState>, val playingPackages: List<String>) {
    companion object {
        private fun state(code: Int): MediaState = when (code) {
            3, 4, 5 -> MediaState.PLAYING
            2, 6, 8, 9, 10, 11 -> MediaState.PAUSED
            else -> MediaState.STOPPED
        }

        /** Timestamp belongs to the device's monotonic clock, not pipe arrival. */
        fun parseObserver(line: String, nowMs: Long): Pair<MediaSessionSnapshot, Long>? {
            val fields = line.split('\t')
            if (fields.size != 4 || fields[0] != "OPENIO_MEDIA") return null
            val atMs = fields[1].toLongOrNull() ?: return null
            if (atMs > nowMs || nowMs - atMs > 2500) return null
            val codes = if (fields[2].isEmpty()) emptyList() else fields[2].split(',').map {
                it.toIntOrNull()?.takeIf { code -> code in 0..11 } ?: return null
            }
            val packages = if (fields[3].isEmpty()) emptyList() else fields[3].split(',')
            if (packages.any { it.isEmpty() || it.any { c -> !c.isLetterOrDigit() && c != '.' && c != '_' } }) return null
            return MediaSessionSnapshot(codes.map(::state), packages.distinct().sorted()) to atMs
        }

        fun parse(dump: String): MediaSessionSnapshot? {
            if (!dump.startsWith("MEDIA SESSION SERVICE")) return null
            val states = mutableListOf<MediaState>()
            val packages = linkedSetOf<String>()
            var currentPackage: String? = null
            var active = false
            for (raw in dump.lineSequence()) {
                val line = raw.trim()
                when {
                    line.startsWith("package=") -> {
                        currentPackage = line.removePrefix("package=")
                        active = false
                    }
                    line.startsWith("active=") -> active = line == "active=true"
                    active && currentPackage != null && line.startsWith("state=PlaybackState") -> {
                        val code = line.substringAfter("state=PlaybackState {state=", "")
                            .takeWhile { it in '0'..'9' }.toIntOrNull() ?: continue
                        val value = state(code)
                        states.add(value)
                        if (value == MediaState.PLAYING) packages.add(currentPackage)
                    }
                }
            }
            return MediaSessionSnapshot(states, packages.sorted())
        }
    }
}
