package quasar.rubcut.openio.data.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureRetryTest {
    @Test fun transientFailuresRecoverQuicklyAndNewSessionStartsImmediately() {
        val retry = CaptureRetry()
        var now = 1_000L
        for (delay in listOf(250L, 500L, 1_000L, 2_000L, 2_000L)) {
            retry.failed(now)
            assertEquals(now + delay, retry.nextAtMs)
            now = retry.nextAtMs
        }
        retry.reset()
        assertEquals(0L, retry.nextAtMs)
        retry.failed(now)
        assertEquals(now + 250L, retry.nextAtMs)
    }
}
