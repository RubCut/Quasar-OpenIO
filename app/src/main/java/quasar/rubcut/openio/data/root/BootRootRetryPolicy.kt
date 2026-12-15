package quasar.rubcut.openio.data.root

/**
 * KernelSU Next can publish its su binary after this service has already
 * started on a cold boot. Retry only a probe that could not even spawn su:
 * a command that did start must never be replayed in the background, because
 * KernelSU may be waiting for an interactive user decision.
 */
internal object BootRootRetryPolicy {
    const val WINDOW_MS = 180_000L

    fun shouldAttempt(
        nowMs: Long,
        startedAtMs: Long,
        rootAvailable: Boolean,
        spawnFailed: Boolean,
        setupFinished: Boolean,
        pendingStop: Boolean,
        serviceRunning: Boolean,
    ): Boolean = serviceRunning &&
        !pendingStop &&
        setupFinished &&
        !rootAvailable &&
        spawnFailed &&
        nowMs - startedAtMs in 0..WINDOW_MS
}
