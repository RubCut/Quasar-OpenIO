package quasar.rubcut.openio.service

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class DisplayLeaseTest {
    private class Watch(val alive: Boolean = true) : DisplayLease.OwnerWatch {
        var links = 0
        var unlinks = 0
        override fun link(): Boolean { links++; return alive }
        override fun unlink() { unlinks++ }
    }

    @Test fun deathDuringRevocationRestoresAsSoonAsWriterLockIsFree() {
        var available = false
        val watch = Watch()
        val lease = DisplayLease({ 0 }, { true }, { available })
        assertTrue(lease.acquire("app", "token", true, watch = watch).ok)
        lease.requestRevocation("web_return")
        assertEquals("restore_failed", lease.ownerDied(watch)!!.reason)
        assertTrue(lease.session!!.restoring)
        assertFalse(lease.acquire("other", "two").ok)
        available = true
        assertEquals("owner_died", lease.expire()!!.session!!.revokeReason)
        assertNull(lease.session)
        assertEquals(1, watch.unlinks)
        assertNull(lease.ownerDied(watch))
    }

    @Test fun lateDeathAndDuplicateAcquireCannotReplaceOrRevokeNewRegistration() {
        val lease = DisplayLease({ 0 }, { true }, { true })
        val first = Watch()
        val second = Watch()
        lease.acquire("app", "token", true, watch = first)
        assertEquals("already_acquired", lease.acquire("app", "token", true, watch = second).reason)
        assertEquals(0, second.links)
        assertTrue(lease.release("app", "token").ok)
        assertEquals(1, first.unlinks)
        assertTrue(lease.acquire("app", "token", true, watch = second).ok)
        assertNull(lease.ownerDied(first))
        assertTrue(lease.ownerDied(second)!!.ok)
        assertEquals(1, second.unlinks)
    }

    @Test fun noLeakOnDeadOwnerFailedSuspendCancelOrTimeout() {
        var now = 0L
        var suspends = 0
        val lease = DisplayLease({ now }, { ++suspends > 1 }, { true })
        assertEquals("owner_died", lease.acquire("app", "a", watch = Watch(false)).reason)
        assertEquals(0, suspends)
        val watches = List(3) { Watch() }
        assertFalse(lease.acquire("app", "b", watch = watches[0]).ok)
        assertTrue(lease.acquire("app", "c", watch = watches[1]).ok)
        lease.cancel()
        assertTrue(lease.acquire("app", "d", watch = watches[2]).ok)
        now = DisplayLease.TIMEOUT_MS
        assertEquals("expired", lease.expire()!!.reason)
        assertTrue(watches.all { it.links == 1 && it.unlinks == 1 })
    }

    @Test fun retainingTheLastFrameIsOptInForOneHandoffOnly() {
        val retained = mutableListOf<Boolean>()
        val lease = DisplayLease({ 0 }, { retained.add(it) }, { true })
        assertTrue(lease.acquire("gemini", "a", true, keepScreen = true).ok)
        assertFalse(lease.acquire("web", "b").ok)
        assertTrue(lease.acquire("gemini", "a").ok)
        assertTrue(lease.release("gemini", "a").ok)
        assertTrue(lease.acquire("web", "b").ok)
        assertEquals(listOf(true, false), retained)
    }

    @Test fun bothOutputsReturnAtFiveMinutesAndDuplicateRequestsCannotExtendDeadline() {
        var now = 100L
        var suspended = false
        var resumes = 0
        val lease = DisplayLease({ now }, { suspended = true; true }, { suspended = false; resumes++; true })
        val first = lease.acquire("app", "token")
        assertTrue(first.ok)
        assertTrue(suspended)
        now += 200_000
        assertEquals(first.session, lease.acquire("app", "token").session)
        assertFalse(lease.acquire("other", "other-token").ok)
        assertFalse(lease.release("app", "old-token").ok)
        now = first.session!!.expiresAtMs - 1
        assertNull(lease.expire())
        assertTrue(suspended)
        now++
        assertFalse(lease.acquire("app", "token").ok)
        assertEquals("expired", lease.expire()!!.reason)
        assertFalse(suspended)
        assertNull(lease.session)
        assertEquals(1, resumes)
        assertNull(lease.expire())
    }

    @Test fun oldReturnCannotCloseNextSessionAndFailedRestoreIsRetried() {
        var now = 0L
        var restoreOk = true
        val lease = DisplayLease({ now }, { true }, { restoreOk })
        assertTrue(lease.acquire("app", "one").ok)
        assertTrue(lease.release("app", "one").ok)
        assertTrue(lease.acquire("app", "two").ok)
        assertFalse(lease.release("app", "one").ok)
        restoreOk = false
        now = DisplayLease.TIMEOUT_MS
        assertFalse(lease.expire()!!.ok)
        assertNotNull(lease.session)
        restoreOk = true
        assertTrue(lease.expire()!!.ok)
        assertNull(lease.session)
    }

    @Test fun revocationKeepsOutputsSuspendedUntilTheOwnerClosesItsWriter() {
        var writerOpen = false
        var resumed = false
        val lease = DisplayLease({ 0 }, { true }, {
            assertFalse("owner writer must close before OpenIO resumes", writerOpen)
            resumed = true
            true
        })
        assertTrue(lease.acquire("app", "token", acknowledgeRevoke = true).ok)
        writerOpen = true
        assertEquals("revocation_requested", lease.requestRevocation("web_return").reason)
        assertEquals("web_return", lease.requestRevocation("controller_changed").session!!.revokeReason)
        assertFalse(lease.acquire("app", "token").ok)
        assertFalse(lease.release("app", "wrong").ok)
        assertNull(lease.expire())
        assertFalse(resumed)
        assertNotNull(lease.session)

        writerOpen = false
        assertTrue(lease.release("app", "token").ok)
        assertTrue(resumed)
        assertNull(lease.session)
    }

    @Test fun lostRevokeWaitsForFullDeadlineAndDoesNotAffectNextWebSession() {
        var now = 0L
        var resumes = 0
        val lease = DisplayLease({ now }, { true }, { resumes++; true })
        lease.acquire("app", "token", acknowledgeRevoke = true)
        lease.requestRevocation("web_return")
        now = DisplayLease.TIMEOUT_MS - 1
        assertNull(lease.expire())
        assertEquals(0, resumes)
        now++
        assertEquals("expired", lease.expire()!!.reason)
        lease.acquire("web-panel", "web")
        assertFalse(lease.release("app", "token").ok)
        assertEquals("released", lease.requestRevocation("web_return").reason)
        assertEquals(2, resumes)
    }

    @Test fun failedReopenAfterCloseAckRetriesWithoutASecondAck() {
        var available = false
        val lease = DisplayLease({ 0 }, { true }, { available })
        lease.acquire("app", "token", acknowledgeRevoke = true)
        lease.requestRevocation("web_return")
        assertFalse(lease.release("app", "token").ok)
        assertFalse(lease.acquire("app", "token").ok)
        available = true
        assertEquals("web_return", lease.expire()!!.session!!.revokeReason)
        assertNull(lease.session)
    }

    @Test fun failedHandoffCannotCreateLeaseAndCancellationNeedsNoHardwareRestore() {
        var suspendOk = false
        val lease = DisplayLease({ 0 }, { suspendOk }, { error("cancel must not reopen outputs") })
        assertFalse(lease.acquire("app", "one").ok)
        assertNull(lease.session)
        suspendOk = true
        assertTrue(lease.acquire("app", "one").ok)
        assertEquals("one", lease.cancel()!!.token)
        assertNull(lease.session)
        assertNull(lease.expire())
    }

    @Test fun racingClientsGetOnlyOneGrant() {
        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val results = java.util.Collections.synchronizedList(mutableListOf<DisplayLease.Result>())
        val lease = DisplayLease({ 0 }, { true }, { true })
        val clients = (1..2).map { i -> thread {
            ready.countDown()
            check(go.await(5, TimeUnit.SECONDS))
            results.add(lease.acquire("app$i", "token$i"))
        } }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        go.countDown()
        clients.forEach { it.join(5000); assertFalse(it.isAlive) }
        assertEquals(1, results.count { it.ok })
        assertEquals(1, results.count { it.reason == "busy" })
    }

    @Test fun publicInputBoundsRejectMalformedCapabilities() {
        assertTrue(DisplayLease.validToken("a1234567890-token"))
        assertTrue(DisplayLease.validOwner("com.example.panel"))
        assertFalse(DisplayLease.validToken("short"))
        assertFalse(DisplayLease.validToken("x".repeat(129)))
        assertFalse(DisplayLease.validToken("x".repeat(16) + "\n"))
        assertFalse(DisplayLease.validOwner(""))
        assertFalse(DisplayLease.validOwner("com example"))
    }

    @Test fun statusCannotMixOldOutputFlagWithCompletedTimeout() {
        var now = 0L
        var outputStarted = false
        val reopening = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val readStarted = CountDownLatch(1)
        val readDone = CountDownLatch(1)
        val lease = DisplayLease({ now }, { true }, {
            reopening.countDown()
            check(proceed.await(5, TimeUnit.SECONDS))
            outputStarted = true
            true
        })
        lease.acquire("app", "token")
        now = DisplayLease.TIMEOUT_MS
        val timeout = thread { lease.expire() }
        assertTrue(reopening.await(5, TimeUnit.SECONDS))
        var snapshot: Pair<Boolean, Boolean>? = null
        val reader = thread {
            readStarted.countDown()
            snapshot = lease.snapshot { held -> (held != null) to outputStarted }
            readDone.countDown()
        }
        try {
            assertTrue(readStarted.await(5, TimeUnit.SECONDS))
            assertFalse(readDone.await(50, TimeUnit.MILLISECONDS))
        } finally { proceed.countDown() }
        timeout.join(5000)
        reader.join(5000)
        assertEquals(false to true, snapshot)
    }
}
