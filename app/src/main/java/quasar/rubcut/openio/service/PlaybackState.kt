package quasar.rubcut.openio.service

/** Registered players describe presence; only a started output describes playback. */
object PlaybackState {
    fun resolve(
        musicActive: Boolean,
        startedOutput: Boolean,
        playerPresent: Boolean,
        sessions: List<MediaState> = emptyList(),
    ): MediaState = when {
        MediaState.PLAYING in sessions -> MediaState.PLAYING
        sessions.isNotEmpty() -> if (MediaState.PAUSED in sessions) MediaState.PAUSED else MediaState.STOPPED
        musicActive || startedOutput -> MediaState.PLAYING
        playerPresent -> MediaState.PAUSED
        else -> MediaState.STOPPED
    }
}
