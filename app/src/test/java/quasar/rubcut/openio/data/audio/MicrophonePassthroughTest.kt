package quasar.rubcut.openio.data.audio

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

class MicrophonePassthroughTest {
    private class Prefs(var wanted: Boolean = false, var writable: Boolean = true) : MicrophonePassthrough.Preferences {
        override fun enabled() = wanted
        override fun saveEnabled(enabled: Boolean): Boolean {
            if (writable) wanted = enabled
            return writable
        }
    }

    private class Bridge : MicrophonePassthrough.Backend {
        var alive = false
        var mute = false
        var starts = 0
        var canStart = true
        var canStop = true
        var canMute = true
        var canUpdateGate = true
        var system: Boolean? = false
        val hardwareMutes = mutableListOf<Boolean?>()
        var hardwareMuteHandler: ((Boolean?) -> MicrophonePassthrough.Result)? = null
        var setMutedHandler: ((Boolean) -> MicrophonePassthrough.Result)? = null
        override fun running() = alive
        override fun systemMuted() = system
        override fun mirrorHardwareMute(muted: Boolean?) = hardwareMute(muted)
        override fun hardwareMute(muted: Boolean?): MicrophonePassthrough.Result {
            hardwareMutes.add(muted)
            return hardwareMuteHandler?.invoke(muted) ?: MicrophonePassthrough.Result(canMute, "mute failed")
        }
        override fun start(muted: Boolean): MicrophonePassthrough.Result {
            starts++
            alive = canStart
            mute = muted
            return MicrophonePassthrough.Result(canStart, "input busy")
        }
        override fun setMuted(muted: Boolean): MicrophonePassthrough.Result {
            setMutedHandler?.let { return it(muted) }
            mute = muted
            return MicrophonePassthrough.Result(alive && canUpdateGate, "gate failed")
        }
        override fun stop(): MicrophonePassthrough.Result {
            if (canStop) alive = false
            return MicrophonePassthrough.Result(canStop, "close failed")
        }
    }

    private class MuteOwnership(var owned: Boolean = false, var writable: Boolean = true) : HardwareMicrophoneMute.Ownership {
        override fun owned() = owned
        override fun saveOwned(owned: Boolean): Boolean {
            if (writable) this.owned = owned
            return writable
        }
    }

    private fun bridgeWithHardwareMute(ownership: MuteOwnership): Bridge {
        val backend = Bridge()
        val hardware = HardwareMicrophoneMute(object : HardwareMicrophoneMute.Device {
            override fun muted() = backend.system
            override fun setMuted(muted: Boolean) { backend.system = muted }
        }, ownership)
        backend.hardwareMuteHandler = hardware::apply
        return backend
    }

    @Test fun savedRequestIsReappliedAfterServiceRestart() {
        val prefs = Prefs()
        val first = MicrophonePassthrough(prefs, Bridge())
        assertTrue(first.setEnabled(true, true, false))
        assertTrue(first.release())
        val backend = Bridge()
        val second = MicrophonePassthrough(prefs, backend)
        assertTrue(second.apply(true, false))
        assertTrue(second.status().enabled)
        assertTrue(second.status().active)
        assertEquals(1, backend.starts)
    }

    @Test fun hardwareGateDoesNotWaitForBlockedRouteAndStockPreservesOtherOwnersMute() {
        val backend = bridgeWithHardwareMute(MuteOwnership())
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(true, false))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        backend.setMutedHandler = { entered.countDown(); release.await(); MicrophonePassthrough.Result(true) }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val route = executor.submit<Boolean> { controller.apply(true, false) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(executor.submit<Boolean> { controller.mirrorHardwareMute(true, true).ok }.get(2, TimeUnit.SECONDS))
            assertEquals(true, backend.system)
            assertTrue(controller.mirrorHardwareMute(false, true).ok)
            assertEquals(true, backend.system)
            assertTrue(controller.mirrorHardwareMute(false, false).ok)
            assertEquals(false, backend.system)
            release.countDown()
            assertTrue(route.get(2, TimeUnit.SECONDS))
        } finally { release.countDown(); executor.shutdownNow() }
    }

    @Test fun watchdogLossImmediatelyClosesReportedRouteWithoutReapplying() {
        val prefs = Prefs(true)
        val backend = Bridge()
        val controller = MicrophonePassthrough(prefs, backend)
        assertTrue(controller.apply(true, false))
        backend.alive = false
        val lost = controller.status()
        assertFalse(lost.active)
        assertTrue(lost.enabled)
        assertEquals("error", lost.state)
        assertNotNull(lost.error)
        assertEquals(1, backend.starts)
        assertTrue(controller.setEnabled(false, true, false))
        assertEquals("disabled", controller.status().state)
        assertNull(controller.status().error)
    }

    @Test fun selectingStockReleasesRouteAndPreservesPreference() {
        val backend = Bridge()
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(true, false))
        assertTrue(controller.apply(false, false))
        assertFalse(backend.alive)
        assertTrue(controller.status().enabled)
        assertEquals("stock", controller.status().state)
        assertTrue(controller.apply(true, false))
        assertEquals(2, backend.starts)
    }

    @Test fun physicalUnmuteInStockClearsOurMuteEvenWithPassthroughDisabled() {
        val ownership = MuteOwnership()
        val backend = bridgeWithHardwareMute(ownership)
        val controller = MicrophonePassthrough(Prefs(), backend)
        assertTrue(controller.apply(true, true))
        assertTrue(ownership.owned)
        assertEquals(true, backend.system)
        assertTrue(controller.release())

        assertTrue(controller.apply(false, true))
        assertTrue(controller.apply(false, null))
        assertEquals(true, backend.system)
        assertEquals(listOf(true), backend.hardwareMutes)

        assertTrue(controller.apply(false, false))
        assertEquals(false, backend.system)
        assertFalse(ownership.owned)
        assertEquals(false, controller.status().systemMuted)
        assertFalse(controller.status().active)
        assertEquals(0, backend.starts)
    }

    @Test fun stockStartupClearsJournaledMuteWithoutOpeningTheSavedRoute() {
        val ownership = MuteOwnership(owned = true)
        val backend = bridgeWithHardwareMute(ownership).apply { system = true }
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(false, false))
        assertEquals(false, backend.system)
        assertFalse(ownership.owned)
        assertTrue(controller.status().enabled)
        assertEquals("stock", controller.status().state)
        assertTrue(controller.apply(false, false))
        assertFalse(controller.status().active)
        assertEquals(0, backend.starts)
    }

    @Test fun stockPollingPreservesPreexistingSystemMute() {
        val ownership = MuteOwnership()
        val backend = bridgeWithHardwareMute(ownership).apply { system = true }
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(false, false))
        assertTrue(controller.apply(false, false))
        assertEquals(true, backend.system)
        assertFalse(ownership.owned)
        assertEquals(true, controller.status().systemMuted)
        assertEquals(0, backend.starts)
    }

    @Test fun stockDoesNotAcquireMuteForPressedOrUnreadableHardware() {
        val ownership = MuteOwnership()
        val backend = bridgeWithHardwareMute(ownership)
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(false, true))
        assertTrue(controller.apply(false, null))
        assertEquals(false, backend.system)
        assertFalse(ownership.owned)
        assertTrue(backend.hardwareMutes.isEmpty())
        assertEquals(0, backend.starts)
    }

    @Test fun stockRetriesFailedOwnedUnmuteWithoutOpeningARoute() {
        val ownership = MuteOwnership(owned = true, writable = false)
        val backend = bridgeWithHardwareMute(ownership).apply { system = true }
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertFalse(controller.apply(false, false))
        assertEquals("error", controller.status().state)
        assertNotNull(controller.status().error)
        assertEquals(true, backend.system)
        assertTrue(ownership.owned)

        ownership.writable = true
        assertTrue(controller.apply(false, false))
        assertNull(controller.status().error)
        assertEquals(false, backend.system)
        assertFalse(ownership.owned)
        assertEquals(0, backend.starts)
    }

    @Test fun busyInputDoesNotTurnDesiredSettingIntoSuccessOrForgetIt() {
        val prefs = Prefs()
        val backend = Bridge().apply { canStart = false }
        val controller = MicrophonePassthrough(prefs, backend)
        assertFalse(controller.setEnabled(true, true, false))
        assertTrue(prefs.wanted)
        assertTrue(controller.status().enabled)
        assertFalse(controller.status().active)
        assertEquals("input busy", controller.status().error)
        backend.canStart = true
        assertTrue(controller.apply(true, false))
    }

    @Test fun hardwareMuteClosesGateWithoutRestartingOrOverridingSystemMute() {
        val backend = Bridge()
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(true, false))
        assertFalse(backend.mute)
        assertTrue(controller.apply(true, true))
        assertTrue(backend.mute)
        assertTrue(controller.status().muted)
        assertEquals(1, backend.starts)
        backend.system = true
        assertTrue(controller.apply(true, false))
        assertTrue(backend.mute)
        assertTrue(backend.system == true)
        backend.system = false
        assertTrue(controller.apply(true, false))
        assertFalse(backend.mute)
    }

    @Test fun unknownHardwareStateStopsCaptureUntilItCanBeRead() {
        val backend = Bridge()
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertFalse(controller.apply(true, null))
        assertEquals(0, backend.starts)
        assertEquals("mute_unknown", controller.status().state)
        assertTrue(controller.apply(true, false))
        assertFalse(controller.apply(true, null))
        assertFalse(backend.alive)
        assertTrue(controller.status().muted)
    }

    @Test fun unknownSystemMuteIsAlsoFailClosed() {
        val backend = Bridge().apply { system = null }
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(true, false))
        assertTrue(backend.mute)
        assertTrue(controller.status().muted)
    }

    @Test fun failedPersistenceLeavesLiveStateAlone() {
        val prefs = Prefs(true)
        val backend = Bridge()
        val controller = MicrophonePassthrough(prefs, backend)
        assertTrue(controller.apply(true, false))
        prefs.writable = false
        assertFalse(controller.setEnabled(false, true, false))
        assertTrue(backend.alive)
        assertTrue(prefs.wanted)
    }

    @Test fun failedReleaseMustNotReportThatTheMicIsFree() {
        val backend = Bridge()
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(true, false))
        backend.canStop = false
        assertFalse(controller.release())
        assertTrue(controller.status().active)
        assertEquals("error", controller.status().state)
        assertFalse(controller.apply(false, false))
        assertTrue(controller.status().active)
        assertEquals("close failed", controller.status().error)
        backend.canStop = true
        assertTrue(controller.apply(false, false))
        assertFalse(controller.status().active)
        assertTrue(controller.status().enabled)
        assertEquals(1, backend.starts)
    }

    @Test fun failedSystemMuteClosesAnExistingRoute() {
        val backend = Bridge()
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(true, false))
        backend.canMute = false
        assertFalse(controller.apply(true, true))
        assertFalse(controller.status().active)
        assertEquals("mute failed", controller.status().error)
    }

    @Test fun failedGateAndFailedCleanupStillReportTheRunningRoute() {
        val backend = Bridge()
        val controller = MicrophonePassthrough(Prefs(true), backend)
        assertTrue(controller.apply(true, false))
        backend.canUpdateGate = false
        backend.canStop = false
        assertFalse(controller.apply(true, true))
        assertTrue(controller.status().active)
        assertEquals("error", controller.status().state)
    }
}
