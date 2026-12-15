package quasar.rubcut.openio.data.audio

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.Executor
import quasar.rubcut.openio.domain.QuasarEngine
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput
import quasar.rubcut.openio.domain.render.GifAnimation
import quasar.rubcut.openio.domain.render.GifDecoder

class VolumeControlTest {
    @Test fun previewDoesNotWaitForTheSystemWriterAndFailureRestoresTheActualLevel() {
        val writer = Queue()
        val display = Queue()
        val previews = mutableListOf<VolumeControl.Change>()
        val confirmed = mutableListOf<VolumeControl.Change>()
        val errors = mutableListOf<Exception>()
        val control = VolumeControl(
            initial = VolumeControl.Level(5, 100), executor = writer, feedbackExecutor = display,
            read = { VolumeControl.Level(5, 100) }, write = { throw IllegalStateException("AudioService unavailable") },
            onChange = confirmed::add, onError = errors::add, onPreview = previews::add,
        )
        control.adjust(1, "event2")
        display.drain()
        assertEquals(6, previews.single().current.value)
        assertTrue(confirmed.isEmpty())
        writer.drain()
        display.drain()
        assertEquals(5, previews.last().current.value)
        assertTrue(confirmed.isEmpty())
        assertEquals(1, errors.size)
    }

    @Test fun slowSystemWriteKeepsLatestPreviewAndConfirmsOnlyAppliedLevels() {
        val writer = Queue()
        val display = Queue()
        val previews = mutableListOf<Int>()
        val confirmed = mutableListOf<Int>()
        lateinit var control: VolumeControl
        control = VolumeControl(
            initial = VolumeControl.Level(5, 100), executor = writer, feedbackExecutor = display,
            read = { VolumeControl.Level(5, 100) },
            write = { value ->
                if (value == 6) {
                    control.adjust(1, "event2")
                    control.adjust(-1, "event2")
                    control.adjust(-1, "event2")
                    display.drain()
                    assertEquals(listOf(6, 5), previews)
                    assertTrue(confirmed.isEmpty())
                }
            },
            onChange = { confirmed.add(it.current.value) }, onError = { throw it },
            onPreview = { previews.add(it.current.value) },
        )
        control.adjust(1, "event2")
        display.drain()
        writer.drain()
        display.drain()
        assertEquals(listOf(6, 5), previews)
        assertEquals(listOf(5), confirmed)
    }

    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    private class Fixture(initial: Int = 50) {
        val writer = Queue()
        val display = Queue()
        var system = initial
        var reads = 0
        val writes = mutableListOf<Int>()
        val changes = mutableListOf<VolumeControl.Change>()
        val errors = mutableListOf<Exception>()
        var duringWrite: (Int) -> Unit = {}
        var duringRead: () -> Unit = {}
        var nowMs = 0L
        var render: (VolumeControl.Change) -> Unit = {}
        val control = VolumeControl(
            VolumeControl.Level(initial, 100), writer, display,
            read = {
                reads++
                val captured = system
                duringRead()
                VolumeControl.Level(captured, 100)
            },
            write = { value ->
                writes.add(value)
                system = value
                duringWrite(value)
            },
            onChange = { changes.add(it); render(it) },
            onError = { errors.add(it) },
            nowMs = { nowMs },
        )
        fun settle() { writer.drain(); display.drain() }
    }

    @Test fun aFastBurstHasOnePendingWriteAndShowsOnlyItsFinalTarget() {
        val f = Fixture()
        repeat(200) { f.control.adjust(-1, "event2") }
        repeat(37) { f.control.adjust(1, "event2") }
        assertEquals(1, f.writer.tasks.size)
        f.settle()
        assertEquals(listOf(37), f.writes)
        assertEquals(listOf(37), f.changes.map { it.current.value })
        assertEquals(37, f.system)
        assertEquals(0, f.reads)
        assertTrue(f.writer.tasks.isEmpty())
        assertTrue(f.display.tasks.isEmpty())
    }

    @Test fun saturationIsAppliedPerDetentBeforeDirectionReversal() {
        val f = Fixture(98)
        repeat(10) { f.control.adjust(1, "event2") }
        repeat(7) { f.control.adjust(-1, "event2") }
        f.settle()
        assertEquals(93, f.system)
        assertEquals(listOf(93), f.writes)
    }

    @Test fun isolatedDetentsEachChangeTheSystemExactlyOnce() {
        val f = Fixture(15)
        listOf(1, 1, -1, -1, 1).forEach { delta ->
            f.control.adjust(delta, "event2")
            f.settle()
        }
        assertEquals(listOf(16, 17, 16, 15, 16), f.writes)
        assertEquals(listOf(16, 17, 16, 15, 16), f.changes.map { it.current.value })
        assertEquals(0, f.reads)
    }

    @Test fun detentsArrivingDuringABlockedWriteUseRequestedTargetAndDoNotPublishOldFrames() {
        val f = Fixture(40)
        f.duringWrite = {
            f.duringWrite = {}
            repeat(20) { f.control.adjust(1, "event2") }
            repeat(3) { f.control.adjust(-1, "event2") }
        }
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(41, 58), f.writes)
        assertEquals(listOf(58), f.changes.map { it.current.value })
        assertEquals(58, f.system)
    }

    @Test fun aContinuousSpinRendersCompletedWritesWhileTheNextWriteIsInFlight() {
        val f = Fixture(50)
        f.duringWrite = { value ->
            if (value < 53) f.control.adjust(1, "event2")
            if (value == 52) {
                f.display.drain()
                assertEquals(51, f.changes.last().current.value)
            }
        }
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(51, 52, 53), f.writes)
        assertEquals(listOf(51, 53), f.changes.map { it.current.value })
        assertEquals(53, f.system)
    }

    @Test fun delayedAndOutOfOrderOwnEchoesCannotResetTheNextDetentBaseline() {
        val f = Fixture(50)
        f.control.adjust(1, "event2")
        f.settle()
        f.control.adjust(1, "event2")
        f.settle()
        // Simulate delayed device reads at the time old notifications arrive.
        f.system = 0
        f.control.observe("event2", value = 52, previous = 51)
        f.control.observe("event2", value = 51, previous = 50)
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(51, 52, 53), f.writes)
        assertEquals(53, f.system)
        assertEquals(listOf(51, 52, 53), f.changes.map { it.current.value })
        assertEquals(0, f.reads)
    }

    @Test fun ownEchoCanArriveBeforeSetStreamVolumeReturns() {
        val f = Fixture()
        f.duringWrite = { value -> f.control.observe("event2", value, value - 1) }
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(51), f.writes)
        assertEquals(0, f.reads)
        assertEquals(51, f.changes.single().current.value)
    }

    @Test fun coalescedRepeatedAndOldEchoesNeverReadAStaleZero() {
        val f = Fixture(20)
        repeat(15) { f.control.adjust(1, "event2"); f.writer.drain() }
        repeat(7) { f.control.adjust(-1, "event2"); f.writer.drain() }
        f.system = 0 // A lagging read must not become the next detent baseline.
        repeat(4) {
            f.control.observe("event2", 28, 20) // Coalesced across a direction reversal.
            f.control.observe("event2", 35, 20)
            f.control.observe("event2", 21, 20) // Old notification delivered last.
            f.control.observe("system", 28, 28) // Repeated Android write of the same level.
        }
        f.settle()
        assertEquals(0, f.reads)
        assertEquals(listOf(28), f.changes.map { it.current.value })
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(29, f.system)
        assertEquals(29, f.changes.last().current.value)
    }

    @Test fun echoHistoryExpiresAndDoesNotHideALaterExternalChange() {
        val f = Fixture(50)
        f.control.adjust(1, "event2")
        f.settle()
        f.nowMs = 3_000
        f.system = 40
        f.control.observe("system", 40, 51)
        f.settle()
        assertEquals(1, f.reads)
        assertEquals(40, f.changes.last().current.value)
    }

    @Test fun anUnmatchedBroadcastCannotMakeAnUnrelatedStaleReadTheNextBaseline() {
        val f = Fixture(20)
        repeat(15) { f.control.adjust(1, "event2") }
        repeat(7) { f.control.adjust(-1, "event2") }
        f.settle()
        f.system = 0
        // Previous value was not retained (coalescing or another Android writer).
        repeat(3) {
            f.control.observe("system", 28, 7)
            f.settle()
        }
        assertEquals(listOf(28), f.changes.map { it.current.value })
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(29, f.system)
        assertEquals(listOf(28, 29), f.writes)
    }

    @Test fun duplicateSystemInvalidationCannotReplaceRotarySeekWithASlowTransition() {
        val f = Fixture(20)
        f.control.adjust(8, "event2")
        f.writer.drain()
        f.control.observe("system", 28, 7)
        f.settle()
        assertEquals("event2", f.changes.single().source)
        assertEquals(28, f.changes.single().current.value)
    }

    @Test fun anExplicitRemoteChangeWinsEvenWhenItMatchesAnEarlierLocalWrite() {
        val f = Fixture(50)
        f.control.adjust(1, "event2")
        f.settle()
        f.control.adjust(-1, "event2")
        f.settle()
        f.system = 51
        f.control.observe("event4", 51, 50)
        f.settle()
        assertEquals(1, f.reads)
        assertEquals("event4", f.changes.last().source)
        assertEquals(51, f.changes.last().current.value)
        assertEquals(listOf(51, 50), f.writes)
    }

    @Test fun aRemoteChangeIsObservedWithoutWritingAgainAndSeedsTheNextRotaryStep() {
        val f = Fixture()
        f.system = 45 // Android already handled the remote key.
        repeat(80) { f.control.observe("event4", value = 45, previous = 50) }
        assertEquals(1, f.writer.tasks.size)
        f.settle()
        assertTrue(f.writes.isEmpty())
        assertEquals(1, f.reads)
        assertEquals("event4", f.changes.single().source)
        assertEquals(45, f.changes.single().current.value)
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(46), f.writes)
    }

    @Test fun delayedRemoteNotificationsReadTheLatestRemoteLevelWithoutReplayingThePayload() {
        val f = Fixture(50)
        f.system = 42
        f.control.observe("event4", 42, 41)
        f.control.observe("event4", 41, 40)
        f.settle()
        assertEquals(42, f.changes.single().current.value)
        assertTrue(f.writes.isEmpty())
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(43), f.writes)
    }

    @Test fun aReadStartedBeforeNewInputCannotRollTheNewTargetBack() {
        val f = Fixture()
        f.duringRead = {
            f.duringRead = {}
            f.control.adjust(1, "event2")
            f.control.adjust(1, "event2")
        }
        f.control.observe("system")
        f.settle()
        assertEquals(listOf(52), f.writes)
        assertEquals(listOf(52), f.changes.map { it.current.value })
    }

    @Test fun anOldInvalidationCannotReadBackOverANewerTarget() {
        val f = Fixture()
        f.control.observe("system")
        f.control.adjust(1, "event2")
        // Device queries may still return the old volume after accepting a write.
        f.duringWrite = { f.system = 0 }
        f.settle()
        assertEquals(0, f.reads)
        assertEquals(listOf(51), f.changes.map { it.current.value })
        f.duringWrite = {}
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(51, 52), f.writes)
        assertEquals(52, f.system)
    }

    @Test fun anExternalClampOverridesTheRequestedLevelAndSeedsTheNextStep() {
        val f = Fixture(50)
        f.duringWrite = {
            f.duringWrite = {}
            f.system = 45
            f.control.observe("system", 45, 50)
        }
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(45), f.changes.map { it.current.value })
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(51, 46), f.writes)
        assertEquals(46, f.system)
    }

    @Test fun displayAcquisitionRefreshesTheBaselineWithoutAnOverlay() {
        val f = Fixture(50)
        f.system = 20
        f.control.observe("system", silent = true)
        f.settle()
        assertTrue(f.changes.isEmpty())
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(21), f.writes)
        assertEquals(20, f.changes.single().previous?.value)
    }

    @Test fun aWebSetReplacesQueuedRotaryWritesAndLaterDetentsUseIt() {
        val f = Fixture()
        repeat(80) { f.control.adjust(-1, "event2") }
        assertTrue(f.control.set(65, "web"))
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(listOf(65, 66), f.writes)
        assertEquals(66, f.system)
        assertEquals(listOf(66), f.changes.map { it.current.value })
    }

    @Test fun failedWritesDoNotInventFeedbackOrInjectFallbackKeys() {
        val f = Fixture()
        f.duringWrite = { f.system = 50; throw IllegalStateException("denied") }
        f.control.adjust(1, "event2")
        f.settle()
        assertEquals(50, f.system)
        assertTrue(f.changes.isEmpty())
        assertEquals(1, f.errors.size)
        assertEquals(listOf(51), f.writes)
    }

    private class Output : ScreenOutput, RingOutput {
        var screen = ScreenFrame()
        var ring = RingFrame()
        val frames = mutableListOf<Int>()
        override fun drawScreen(frame: ScreenFrame): Boolean {
            screen = frame.copy()
            frames.add(frame.pixels[0])
            return true
        }
        override fun drawRing(frame: RingFrame): Boolean { ring = frame.copy(); return true }
    }

    @Test fun slowDisplayNeverQueuesOldTargetsAndActualScreenAndRingHoldTheCommittedLevel() {
        val f = Fixture(20)
        val out = Output()
        var now = 0L
        val engine = QuasarEngine(out, out, nanoTime = { now })
        val gif = GifAnimation(25, 16, List(500) { index ->
            GifAnimation.Frame(IntArray(400) { index + 1 }, 20)
        }, false)
        f.render = { change ->
            val percent = change.current.percent
            val ring = RingFrame().apply {
                repeat((percent * RingFrame.DEFAULT_SIZE + 50) / 100) { pixels[it] = 0xFFFFFF }
            }
            engine.showVolumeFeedback(gif, percent, change.previous?.percent,
                rotary = change.source == "event2", ringFrame = ring, source = change.source)
        }
        // System writes complete while the display worker is blocked.
        repeat(15) { f.control.adjust(1, "event2"); f.writer.drain() }
        repeat(7) { f.control.adjust(-1, "event2"); f.writer.drain() }
        assertEquals(1, f.display.tasks.size)
        assertEquals(28, f.system)
        f.display.drain()
        assertEquals(listOf(28), f.changes.map { it.current.value })
        assertEquals(140, engine.volumeFeedbackFrameIndex)
        assertTrue(out.screen.pixels.all { it == 141 })
        assertEquals(7, out.ring.pixels.count { it != 0 })
        assertEquals(listOf(141), out.frames)
        now = 900_000_000L
        engine.frameTick()
        assertEquals(140, engine.volumeFeedbackFrameIndex)
        assertTrue(out.screen.pixels.all { it == 141 })
        now = 3_000_000_000L
        engine.frameTick()
        assertNull(engine.volumeFeedbackFrameIndex)
        assertEquals(28, f.system)
        assertEquals(28, f.writes.last())
        assertTrue(f.writer.tasks.isEmpty())
        assertTrue(f.display.tasks.isEmpty())
    }

    @Test fun shippedScreenScaleIsOneAtTenPercentFiveAtHalfAndTenOnlyAtMaximum() {
        val asset = listOf(File("app/src/main/assets/anim/whole_volume.gif"),
            File("src/main/assets/anim/whole_volume.gif"), File("../app/src/main/assets/anim/whole_volume.gif"))
            .first { it.isFile }
        val gif = GifDecoder.decode(asset.readBytes())!!
        assertEquals(500, gif.frames.size)
        assertEquals(25, gif.width)
        assertEquals(16, gif.height)
        val out = Output()
        val engine = QuasarEngine(out, out)
        // The reviewed artwork at frames 50/250/499 contains digits 1/5/10.
        for ((level, maximum, frame) in listOf(Triple(10, 100, 50), Triple(50, 100, 250),
            Triple(100, 100, 499), Triple(5, 50, 50), Triple(50, 50, 499))) {
            val percent = VolumeControl.Level(level, maximum).percent
            engine.showVolumeFeedback(gif, percent, rotary = true)
            assertEquals(frame, engine.volumeFeedbackFrameIndex)
            assertArrayEquals(gif.frames[frame].pixels, out.screen.pixels)
        }
    }

    @Test fun aSlowEventSubscriberCannotBlockSystemWritesOrTheScreen() {
        val f = Fixture(10)
        val eventWorker = Queue()
        val sent = mutableListOf<Int>()
        val events = LatestVolumeChange<VolumeControl.Change>(eventWorker) { sent.add(it.current.value) }
        f.render = events::post
        repeat(75) {
            f.control.adjust(1, "event2")
            f.settle()
        }
        assertEquals(85, f.system)
        assertEquals(85, f.changes.last().current.value)
        assertTrue(sent.isEmpty())
        assertEquals(1, eventWorker.tasks.size)
        eventWorker.drain()
        assertEquals(listOf(85), sent)
        events.close()
    }

    @Test fun stoppingDropsPendingWritesAndFeedback() {
        val f = Fixture()
        f.control.adjust(-1, "event2")
        f.control.close()
        f.settle()
        assertTrue(f.writes.isEmpty())
        assertTrue(f.changes.isEmpty())
        assertFalse(f.control.adjust(1, "event2"))
    }
}
