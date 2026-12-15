package quasar.rubcut.openio.data.root

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootRootRetryPolicyTest {
    private fun attempt(
        nowMs: Long = 10_000L,
        rootAvailable: Boolean = false,
        spawnFailed: Boolean = true,
        setupFinished: Boolean = true,
        pendingStop: Boolean = false,
        serviceRunning: Boolean = true,
    ) = BootRootRetryPolicy.shouldAttempt(
        nowMs = nowMs,
        startedAtMs = 0L,
        rootAvailable = rootAvailable,
        spawnFailed = spawnFailed,
        setupFinished = setupFinished,
        pendingStop = pendingStop,
        serviceRunning = serviceRunning,
    )

    @Test fun waitsForTheInitialSetupToFinish() {
        assertFalse(attempt(setupFinished = false))
        assertTrue(attempt(setupFinished = true))
    }

    @Test fun onlyASpawnFailureIsSafelyRetryable() {
        assertTrue(attempt(spawnFailed = true))
        assertFalse("a started su may be waiting for a KernelSU decision", attempt(spawnFailed = false))
    }

    @Test fun stopsAfterRootIsAvailable() {
        assertFalse(attempt(rootAvailable = true))
    }

    @Test fun retriesOnlyDuringTheBootWindow() {
        assertTrue(attempt(nowMs = BootRootRetryPolicy.WINDOW_MS))
        assertFalse(attempt(nowMs = BootRootRetryPolicy.WINDOW_MS + 1))
    }

    @Test fun neverRunsAfterAStopOrOutsideTheServiceLifetime() {
        assertFalse(attempt(pendingStop = true))
        assertFalse(attempt(serviceRunning = false))
    }
}
