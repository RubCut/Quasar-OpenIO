package quasar.rubcut.openio.domain

import org.junit.Assert.*
import org.junit.Test
import quasar.rubcut.openio.domain.model.QuasarMode
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput
import quasar.rubcut.openio.domain.render.AnimationTimeline
import quasar.rubcut.openio.domain.render.GifAnimation
import quasar.rubcut.openio.domain.render.VolumeTimeline

class VolumeTimelineTest {
    private class Output : ScreenOutput, RingOutput {
        var screen = ScreenFrame()
        var ring = RingFrame()
        var screenWrites = 0
        override fun drawScreen(frame: ScreenFrame): Boolean { screen = frame.copy(); screenWrites++; return true }
        override fun drawRing(frame: RingFrame): Boolean { ring = frame.copy(); return true }
    }

    private fun animation(count: Int = 200, delayMs: Int = 20) = GifAnimation(25, 16,
        List(count) { index -> GifAnimation.Frame(IntArray(400) { index + 1 }, delayMs) }, false)

    @Test fun percentSelectsProportionalSourceFrameIncludingEndpoints() {
        assertEquals(32, VolumeTimeline.frameIndex(200, 16))
        assertEquals(80, VolumeTimeline.frameIndex(500, 16))
        assertEquals(0, VolumeTimeline.frameIndex(200, 0))
        assertEquals(199, VolumeTimeline.frameIndex(200, 100))
        assertEquals(0, VolumeTimeline.frameIndex(1, 100))
        assertEquals(199, VolumeTimeline.frameIndex(200, 150))
    }

    @Test fun onlyRemoteCrossingDisplayedLevelsRolls() {
        assertEquals(VolumeTimeline.Kind.FRAME, VolumeTimeline.plan(200, 10, 20, rotary = true).kind)
        assertEquals(VolumeTimeline.Kind.TRANSITION, VolumeTimeline.plan(200, 10, 20, rotary = false).kind)
        assertEquals(VolumeTimeline.Kind.TRANSITION, VolumeTimeline.plan(200, 16, 14, rotary = false).kind)
        assertEquals(VolumeTimeline.Kind.PULSE, VolumeTimeline.plan(200, 16, 19, rotary = false).kind)
        assertEquals(VolumeTimeline.Kind.FRAME, VolumeTimeline.plan(200, null, 16, rotary = false).kind)
    }

    @Test fun forwardAndReverseTimelinesUseEachSourceFramesDelayThenHold() {
        val gif = GifAnimation(1, 1, listOf(10, 30, 20, 40).map { GifAnimation.Frame(intArrayOf(1), it) }, false)
        val forward = AnimationTimeline(gif, 0, 3, holdMs = 100)
        assertEquals(60L, forward.transitionMs)
        assertEquals(0, forward.frameIndexAt(9))
        assertEquals(1, forward.frameIndexAt(10))
        assertEquals(2, forward.frameIndexAt(40))
        assertEquals(3, forward.frameIndexAt(60))
        assertFalse(forward.isFinished(159))
        assertTrue(forward.isFinished(160))
        val reverse = AnimationTimeline(gif, 3, 0, holdMs = 100)
        assertEquals(90L, reverse.transitionMs)
        assertEquals(3, reverse.frameIndexAt(39))
        assertEquals(2, reverse.frameIndexAt(40))
        assertEquals(1, reverse.frameIndexAt(60))
        assertEquals(0, reverse.frameIndexAt(90))
    }

    @Test fun rotarySeeksImmediatelyAndHoldsWithoutPlayingNextFrame() {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        val gif = animation()
        engine.showVolumeFeedback(gif, 16, 10, rotary = true, source = "rotary")
        assertEquals(32, engine.volumeFeedbackFrameIndex)
        assertEquals("rotary", engine.volumeFeedbackSource)
        assertTrue(out.screen.pixels.all { it == 33 })
        now = 900_000_000
        engine.frameTick()
        assertTrue(out.screen.pixels.all { it == 33 })
        engine.showVolumeFeedback(gif, 5, 16, rotary = true)
        assertTrue(out.screen.pixels.all { it == 11 })
    }

    @Test fun remoteRollsBetweenExactPercentFramesInBothDirections() {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        val gif = animation()
        engine.showVolumeFeedback(gif, 20, 10)
        assertEquals(20, engine.volumeFeedbackFrameIndex)
        now = 200_000_000
        engine.frameTick()
        assertEquals(30, engine.volumeFeedbackFrameIndex)
        now = 400_000_000
        engine.frameTick()
        assertEquals(40, engine.volumeFeedbackFrameIndex)
        engine.showVolumeFeedback(gif, 10, 20)
        now += 200_000_000
        engine.frameTick()
        assertEquals(30, engine.volumeFeedbackFrameIndex)
        now += 200_000_000
        engine.frameTick()
        assertEquals(20, engine.volumeFeedbackFrameIndex)
    }

    @Test fun repeatedRemotePressContinuesFromTheVisibleFrame() {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        val gif = animation()
        engine.showVolumeFeedback(gif, 20, 10)
        now = 100_000_000
        engine.frameTick()
        assertEquals(25, engine.volumeFeedbackFrameIndex)
        engine.showVolumeFeedback(gif, 30, 20)
        assertEquals(25, engine.volumeFeedbackFrameIndex)
        now += 700_000_000
        engine.frameTick()
        assertEquals(60, engine.volumeFeedbackFrameIndex)
    }

    @Test fun sameRemoteLevelUsesUnmodifiedPulseAndRestoresCustomScreenAndRing() {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        engine.drawCustomFrame(ScreenFrame().clear(0x102030))
        engine.drawCustomRing(RingFrame().clear(0x204060))
        val pulse = GifAnimation(25, 16, listOf(0x808080, 0x404040).map { color -> GifAnimation.Frame(IntArray(400) { color }, 50) }, false)
        engine.showVolumeFeedback(animation(), 19, 16, pulse = pulse, ringFrame = RingFrame().clear(0xFFFFFF))
        assertTrue(out.screen.pixels.all { it == 0x808080 })
        assertTrue(out.ring.pixels.all { it == 0xFFFFFF })
        now = 50_000_000
        engine.frameTick()
        assertTrue(out.screen.pixels.all { it == 0x404040 })
        out.screenWrites = 0
        now = 100_000_000
        engine.frameTick()
        assertFalse(engine.overlayVisible)
        assertEquals(1, out.screenWrites)
        assertTrue(out.screen.pixels.all { it == 0x102030 })
        assertTrue(out.ring.pixels.all { it == 0xFFFFFF })
        now = 1_600_000_000
        engine.frameTick()
        assertTrue(out.ring.pixels.all { it == 0x204060 })
    }

    @Test fun volumePreservesIndependentBrightnessAndDisabledModeRing() {
        var now = 0L
        val out = Output()
        val engine = QuasarEngine(out, out, nanoTime = { now })
        val gif = GifAnimation(25, 16, listOf(GifAnimation.Frame(IntArray(400) { 0xFFFFFF }, 20)), false)
        engine.setScreenBrightness(25)
        engine.setRingBrightness(50)
        engine.setModeRingEnabled(QuasarMode.CLOCK, false)
        engine.showVolumeFeedback(gif, 16, rotary = true, ringFrame = RingFrame().clear(0xFFFFFF))
        assertTrue(out.screen.pixels.all { it == 0x404040 })
        assertTrue(out.ring.pixels.all { it == 0 })
        engine.setModeRingEnabled(QuasarMode.CLOCK, true)
        assertTrue(out.ring.pixels.all { it == 0x808080 })
        engine.setRingBrightness(25)
        assertTrue(out.ring.pixels.all { it == 0x404040 })
        assertTrue(out.screen.pixels.all { it == 0x404040 })
        now = 1_600_000_000
        engine.frameTick()
        assertNull(engine.volumeFeedbackFrameIndex)
        assertNull(engine.volumeFeedbackSource)
        assertEquals(25, engine.screenBrightness)
        assertEquals(25, engine.ringBrightness)
    }
}
