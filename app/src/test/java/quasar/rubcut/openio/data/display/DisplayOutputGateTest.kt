package quasar.rubcut.openio.data.display

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DisplayOutputGateTest {
    @Test fun handoffDrainsWritersAndBlocksEveryPublishUntilReturn() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val acknowledged = CountDownLatch(1)
        var starts = 0
        val gate = DisplayOutputGate({ starts++; true }, { stopped.countDown() })
        assertTrue(gate.start())
        gate.enabled = true
        val writer = thread { gate.write { entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)); true } }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val handoff = thread { assertTrue(gate.suspend()); acknowledged.countDown() }
        assertFalse(stopped.await(50, TimeUnit.MILLISECONDS))
        assertFalse(acknowledged.await(50, TimeUnit.MILLISECONDS))
        finish.countDown()
        writer.join(5000)
        handoff.join(5000)
        assertFalse(writer.isAlive)
        assertFalse(handoff.isAlive)
        assertEquals(0L, acknowledged.count)
        repeat(10) { assertFalse(gate.write { error("a screen or ring write escaped") }) }
        assertTrue(gate.start()) // runtime maintenance cannot bypass suspension
        assertEquals(1, starts)
        assertTrue(gate.resume())
        assertEquals(2, starts)
        assertTrue(gate.write { true })
    }

    @Test fun failedReopenKeepsOutputsSuspendedAndCanRetry() {
        var available = true
        val gate = DisplayOutputGate({ available }, {})
        assertTrue(gate.start())
        gate.enabled = true
        assertTrue(gate.suspend())
        available = false
        assertFalse(gate.resume())
        assertTrue(gate.suspended)
        assertFalse(gate.write { error("failed reopen must stay closed") })
        available = true
        assertTrue(gate.resume())
        assertTrue(gate.write { true })
        gate.stop()
        assertFalse(gate.suspended)
        assertFalse(gate.write { true })
    }
}
