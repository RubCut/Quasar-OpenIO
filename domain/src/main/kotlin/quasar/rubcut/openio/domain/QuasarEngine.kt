package quasar.rubcut.openio.domain

import quasar.rubcut.openio.domain.audio.BandPass
import quasar.rubcut.openio.domain.audio.PcmRingBuffer
import quasar.rubcut.openio.domain.audio.ScopeBand
import quasar.rubcut.openio.domain.led.LedPattern
import quasar.rubcut.openio.domain.model.AudioChunk
import quasar.rubcut.openio.domain.model.QuasarMode
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput
import quasar.rubcut.openio.domain.render.AnimationRenderer
import quasar.rubcut.openio.domain.render.AnimationTimeline
import quasar.rubcut.openio.domain.render.ClockRenderer
import quasar.rubcut.openio.domain.render.ClockSize
import quasar.rubcut.openio.domain.render.ColorUtil
import quasar.rubcut.openio.domain.render.GifAnimation
import quasar.rubcut.openio.domain.render.GifDecoder
import quasar.rubcut.openio.domain.render.OscilloscopeRenderer
import quasar.rubcut.openio.domain.render.SpectrogramStyle
import quasar.rubcut.openio.domain.render.SpectrogramRenderer
import quasar.rubcut.openio.domain.render.StockFrameSource
import quasar.rubcut.openio.domain.render.TestPatternRenderer
import quasar.rubcut.openio.domain.render.VolumeTimeline
import quasar.rubcut.openio.domain.render.VinylRenderer
import java.time.LocalTime

/**
 * Pure render/audio orchestration. It has no Android dependencies, which keeps
 * the frame logic testable on the JVM.
 */
class QuasarEngine(
    private val screen: ScreenOutput,
    private val ring: RingOutput,
    private val clockRenderer: ClockRenderer = ClockRenderer(),
    private val scopeRenderer: OscilloscopeRenderer = OscilloscopeRenderer(),
    private val testRenderer: TestPatternRenderer = TestPatternRenderer(),
    stockFrames: StockFrameSource? = null,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val pcm = PcmRingBuffer(8192)
    private val renderLock = Any()
    private val spectrogram = SpectrogramRenderer(stock = stockFrames, nanoTime = nanoTime)
    private val vinyl = VinylRenderer()
    @Volatile private var playbackActive = false

    val vinylState: VinylRenderer.State?
        get() = if (scopeStyle == SpectrogramStyle.VINYL) vinyl.state(nanoTime() / 1_000_000L) else null

    /** Also resets a manually selected record when playback resumes in place. */
    fun setPlaybackActive(active: Boolean) {
        synchronized(renderLock) {
            if (active && !playbackActive && scopeStyle == SpectrogramStyle.VINYL) {
                vinyl.reset(nanoTime() / 1_000_000L)
            }
            playbackActive = active
        }
    }

    @Volatile
    var mode: QuasarMode = QuasarMode.CLOCK
        private set

    /** Colour of the clock ring and the visualiser level ring. Colour is allowed here. */
    @Volatile
    var ringColor: Int = 0xFF66D9FF.toInt()
        private set

    /** Upper bound is the microphone chunk rate: 20 ms chunks => 50 fps. */
    @Volatile
    var scopeFps: Int = MAX_SCOPE_FPS
        private set

    @Volatile
    var scopeSensitivity: Float = 1f
        private set

    /** Each display mode owns its ring setting, including in auto mode. */
    @Volatile
    var clockRingEnabled: Boolean = true
        private set

    @Volatile
    var visualizerRingEnabled: Boolean = true
        private set

    @Volatile
    private var otherRingEnabled = true

    val ringEnabled: Boolean
        get() = when (mode) {
            QuasarMode.CLOCK, QuasarMode.AUTO -> clockRingEnabled
            QuasarMode.OSCILLOSCOPE -> visualizerRingEnabled
            QuasarMode.OFF -> false
            else -> otherRingEnabled
        }

    /**
     * When false the screen output is blanked (black frame) no matter what is
     * rendered: clock, visualiser, animations, overlays and custom frames are
     * all suppressed. The ring keeps running — it has its own [ringEnabled].
     */
    var screenEnabled: Boolean = true
        private set

    @Volatile
    var screenBrightness: Int = 100
        private set

    @Volatile
    var ringBrightness: Int = 100
        private set

    /** Stock clock glyph size. */
    @Volatile
    var clockSize: ClockSize = ClockSize.LARGE
        private set

    /** External ring frame that keeps priority over the generated one. */
    @Volatile
    private var ringOverride: RingFrame? = null

    @Volatile
    private var nextScopeMs = 0L

    /** Incremented for every captured block, so the scope only repaints fresh audio. */
    @Volatile
    private var pcmSeq = 0L

    @Volatile
    private var lastPcmMs = 0L

    /** Fade-out time of the waveform after audio stops. */
    @Volatile
    var scopeSmoothMs: Int = 1500
        private set

    private var renderedPcmSeq = -1L
    private var lastSilenceRenderMs = 0L
    private var fpsWindowStartMs = 0L
    private var fpsWindowFrames = 0

    /** Measured repaint rate of the visualiser over the last second. */
    @Volatile
    var scopeFpsActual: Int = 0
        private set

    private val animationRenderer = AnimationRenderer()

    /** All visualizers share the display slot. */
    @Volatile
    var scopeStyle: SpectrogramStyle = SpectrogramStyle.WAVE_TRACE
        private set

    val activeScopeStyle: SpectrogramStyle
        get() = synchronized(renderLock) { if (scopeStyle == SpectrogramStyle.RANDOM) spectrogram.activeStyle ?: scopeStyle else scopeStyle }

    /** Kept in the status API for older clients; always false. */
    @Volatile
    var ringSpectrum: Boolean = false
        private set

    @Volatile
    var animationColor: Int = 0xFFFFFF
        private set

    @Volatile
    private var idleAnimation: GifAnimation? = null

    /** Physical LED that logical index 0 is drawn on ("front side"). */
    @Volatile
    var ringOrigin: Int = 12
        private set

    /** Frequency window of the oscilloscope. */
    @Volatile
    var scopeBand: ScopeBand = ScopeBand.FULL
        private set

    private var bandPass: BandPass? = null

    /** `*.led` pattern currently driving the ring (pack-provided). */
    @Volatile
    private var ringPattern: LedPattern? = null
    private var ringPatternLoop = false
    private var ringPatternStartNs = 0L

    @Volatile
    private var overlayAnimation: GifAnimation? = null
    private var overlayLoop = false
    private var overlayStartNs = 0L

    private data class VolumeFeedback(
        val timeline: AnimationTimeline,
        val startNs: Long,
        val source: String,
    )

    private data class VolumeRingFeedback(val frame: RingFrame, val startNs: Long, val durationMs: Long)

    private data class MicrophoneFeedback(
        val animation: GifAnimation?,
        val pattern: LedPattern?,
        val startNs: Long,
    ) {
        val durationMs: Long = maxOf(animation?.let(GifDecoder::durationMs)?.toLong() ?: 0L, pattern?.totalMs ?: 0L)
    }

    private var volumeFeedback: VolumeFeedback? = null
    private var volumeRingFeedback: VolumeRingFeedback? = null
    private var microphoneFeedback: MicrophoneFeedback? = null

    /** Null until the service has read the physical SW_MUTE_DEVICE state. */
    @Volatile
    var microphoneMuted: Boolean? = null
        private set

    private var idleStartNs = 0L
    private var lastAnimationFrameIndex = -1
    private var lastAnimationKey = ""

    private var lastFrame = ScreenFrame()
    private var customFrame: ScreenFrame? = null
    private var lastRing = RingFrame()
    private var testStep = 0

    init {
        scopeRenderer.setSmoothMs(scopeSmoothMs)
    }

    fun setMode(newMode: QuasarMode): Unit = synchronized(renderLock) {
        if (newMode == QuasarMode.OSCILLOSCOPE && mode != newMode && scopeStyle == SpectrogramStyle.VINYL) {
            vinyl.reset(nanoTime() / 1_000_000L)
        }
        mode = newMode
        testStep = 0
        nextScopeMs = 0L
        ringOverride = null
        overlayAnimation = null
        volumeFeedback = null
        volumeRingFeedback = null
        idleStartNs = System.nanoTime()
        lastAnimationKey = ""
        if (newMode != QuasarMode.OSCILLOSCOPE) {
            // Start the next visualiser session from a clean trace.
            scopeRenderer.reset()
        }
        if (newMode == QuasarMode.CUSTOM) return
        if (newMode == QuasarMode.OFF) {
            lastFrame = ScreenFrame()
            lastRing = RingFrame()
            drawScreen(lastFrame)
            drawRing(lastRing)
            return
        }
        tick(LocalTime.now())
    }

    fun setClockSize(size: ClockSize) {
        clockSize = size
        if (mode == QuasarMode.CLOCK) tick(LocalTime.now())
    }

    /** Looping animation shown by [QuasarMode.ANIMATION]. */
    fun setIdleAnimation(animation: GifAnimation?) {
        idleAnimation = animation
        idleStartNs = System.nanoTime()
        lastAnimationKey = ""
        if (mode == QuasarMode.ANIMATION) frameTick()
    }

    fun setAnimationColor(rgb: Int) {
        animationColor = rgb and 0xFFFFFF
        lastAnimationKey = ""
        if (mode == QuasarMode.ANIMATION) frameTick()
    }

    /**
     * Plays a one-shot (or looping) animation on top of the current mode, for
     * example the stock volume or play/pause clips. The idle screen returns by
     * itself once a one-shot clip is finished.
     */
    fun playOverlayAnimation(animation: GifAnimation, loop: Boolean = false) {
        synchronized(renderLock) {
            overlayAnimation = animation
            overlayLoop = loop
            overlayStartNs = nanoTime()
            lastAnimationKey = ""
            frameTickLocked()
        }
    }

    fun stopOverlayAnimation() {
        synchronized(renderLock) {
            if (overlayAnimation != null || volumeFeedback != null || volumeRingFeedback != null) {
                overlayAnimation = null
                volumeFeedback = null
                volumeRingFeedback = null
                lastAnimationKey = ""
                if (!renderFeedbackLocked()) restoreAfterOverlayLocked()
            }
        }
    }

    val overlayVisible: Boolean
        get() = synchronized(renderLock) { overlayAnimation != null || volumeFeedback != null || microphoneFeedback != null }

    val volumeFeedbackFrameIndex: Int?
        get() = synchronized(renderLock) {
            volumeFeedback?.let { feedback ->
                val elapsed = elapsedMs(feedback.startNs)
                if (feedback.timeline.isFinished(elapsed)) null else feedback.timeline.frameIndexAt(elapsed)
            }
        }

    val volumeFeedbackSource: String?
        get() = synchronized(renderLock) { volumeFeedback?.takeUnless { it.timeline.isFinished(elapsedMs(it.startNs)) }?.source }

    /** Rotary seeks immediately; other sources roll only when the displayed digit changes. */
    fun showVolumeFeedback(
        animation: GifAnimation,
        percent: Int,
        previousPercent: Int? = null,
        rotary: Boolean = false,
        pulse: GifAnimation? = null,
        ringFrame: RingFrame? = null,
        source: String = "system",
    ): Unit {
        if (animation.isEmpty) return
        synchronized(renderLock) {
            val plan = VolumeTimeline.plan(animation.frames.size, previousPercent, percent, rotary)
            val current = volumeFeedback
            val timeline = when {
                plan.kind == VolumeTimeline.Kind.PULSE && pulse != null && !pulse.isEmpty ->
                    AnimationTimeline(pulse, 0, pulse.frames.lastIndex, pulse.frames.last().delayMs.toLong())
                plan.kind == VolumeTimeline.Kind.TRANSITION -> {
                    // A rapid second press starts at the frame actually on screen.
                    val from = current?.takeIf {
                        it.timeline.animation === animation && !it.timeline.isFinished(elapsedMs(it.startNs))
                    }?.let { it.timeline.frameIndexAt(elapsedMs(it.startNs)) } ?: plan.fromFrame
                    AnimationTimeline(animation, from, plan.toFrame)
                }
                else -> AnimationTimeline(animation, plan.toFrame)
            }
            val start = nanoTime()
            volumeFeedback = VolumeFeedback(timeline, start, source)
            volumeRingFeedback = ringFrame?.let { VolumeRingFeedback(it.copy(), start, maxOf(1_600L, timeline.durationMs)) }
            lastAnimationKey = ""
            frameTickLocked()
        }
    }

    fun clearVolumeFeedback(): Unit {
        synchronized(renderLock) {
            if (volumeFeedback == null && volumeRingFeedback == null) return
            volumeFeedback = null
            volumeRingFeedback = null
            lastAnimationKey = ""
            restoreAfterFeedbackLocked()
        }
    }

    /** Updates physical state; omitted artwork initializes it without playing a clip. */
    fun setMicrophoneMuted(muted: Boolean, animation: GifAnimation? = null, pattern: LedPattern? = null): Unit {
        synchronized(renderLock) {
            if (microphoneMuted == muted) return
            microphoneMuted = muted
            val hadFeedback = microphoneFeedback != null || volumeFeedback != null || volumeRingFeedback != null
            microphoneFeedback = if (animation != null || pattern != null) {
                MicrophoneFeedback(animation, pattern, nanoTime())
            } else null
            // Do not resume a stale volume digit when the microphone clip ends.
            volumeFeedback = null
            volumeRingFeedback = null
            lastAnimationKey = ""
            if (!renderFeedbackLocked() && hadFeedback) restoreAfterFeedbackLocked()
        }
    }

    val hasIdleAnimation: Boolean get() = idleAnimation != null

    fun setRingColor(rgb: Int) {
        ringColor = rgb and 0xFFFFFF
        if (mode == QuasarMode.CLOCK || mode == QuasarMode.OSCILLOSCOPE) {
            nextScopeMs = 0L
            if (mode == QuasarMode.CLOCK) {
                tick(LocalTime.now())
            } else {
                synchronized(renderLock) { renderScopeLocked() }
            }
        }
    }

    fun setScopeFps(fps: Int) {
        scopeFps = fps.coerceIn(1, MAX_SCOPE_FPS)
        nextScopeMs = 0L
        if (mode == QuasarMode.OSCILLOSCOPE) {
            synchronized(renderLock) { renderScopeLocked() }
        }
    }

    fun setScopeSensitivity(value: Float) {
        scopeSensitivity = value.coerceIn(OscilloscopeRenderer.MIN_SENSITIVITY, OscilloscopeRenderer.MAX_SENSITIVITY)
        nextScopeMs = 0L
        if (mode == QuasarMode.OSCILLOSCOPE) {
            synchronized(renderLock) { renderScopeLocked() }
        }
    }

    fun setRingSpectrum(enabled: Boolean) {
        // Spectrum presets were removed: the ring always shows the VU level.
        // The setter stays so old clients and saved settings keep working.
        ringSpectrum = false
        nextScopeMs = 0L
        if (mode == QuasarMode.OSCILLOSCOPE) synchronized(renderLock) { renderScopeLocked() }
    }

    fun setScopeSmooth(ms: Int) {
        scopeSmoothMs = ms.coerceIn(0, OscilloscopeRenderer.MAX_SMOOTH_MS)
        scopeRenderer.setSmoothMs(scopeSmoothMs)
        nextScopeMs = 0L
        if (mode == QuasarMode.OSCILLOSCOPE) {
            synchronized(renderLock) { renderScopeLocked() }
        }
    }

    fun setRingEnabled(enabled: Boolean) {
        clockRingEnabled = enabled
        visualizerRingEnabled = enabled
        otherRingEnabled = enabled
        refreshRingEnabled()
    }

    fun setModeRingEnabled(target: QuasarMode, enabled: Boolean): Boolean {
        when (target) {
            QuasarMode.CLOCK -> clockRingEnabled = enabled
            QuasarMode.OSCILLOSCOPE -> visualizerRingEnabled = enabled
            else -> return false
        }
        refreshRingEnabled()
        return true
    }

    private fun refreshRingEnabled() {
        nextScopeMs = 0L
        if (mode == QuasarMode.CLOCK) {
            tick(LocalTime.now())
        } else if (mode == QuasarMode.OSCILLOSCOPE) {
            synchronized(renderLock) { renderScopeLocked() }
        } else if (!ringEnabled) {
            synchronized(renderLock) {
                lastRing = RingFrame()
                drawRing(lastRing)
            }
        }
    }

    /** Blanks or restores the 25×16 screen output; the render mode is kept. */
    fun setScreenEnabled(enabled: Boolean) {
        screenEnabled = enabled
        nextScopeMs = 0L
        if (!enabled) {
            synchronized(renderLock) {
                lastFrame = ScreenFrame()
                drawScreen(lastFrame)
            }
            return
        }
        repaintNow()
    }

    /** Applies brightness at output, without altering the renderer's colours. */
    fun setScreenBrightness(percent: Int) {
        synchronized(renderLock) {
            screenBrightness = percent.coerceIn(0, 100)
            drawScreen(lastFrame)
        }
    }

    fun setRingBrightness(percent: Int) {
        synchronized(renderLock) {
            ringBrightness = percent.coerceIn(0, 100)
            drawRing(lastRing)
        }
    }

    /** Binds logical LED 0 (front marker) to physical LED [offset]. */
    fun setRingOrigin(offset: Int) {
        ringOrigin = ((offset % RingFrame.DEFAULT_SIZE) + RingFrame.DEFAULT_SIZE) % RingFrame.DEFAULT_SIZE
        repaintNow()
    }

    fun setScopeBand(band: ScopeBand) {
        scopeBand = band
        bandPass = null
        nextScopeMs = 0L
        if (mode == QuasarMode.OSCILLOSCOPE) {
            synchronized(renderLock) { renderScopeLocked() }
        }
    }

    /** Selects a visualizer without changing its shared FPS or sensitivity. */
    fun setScopeStyle(style: SpectrogramStyle) {
        synchronized(renderLock) {
            if (scopeStyle == style) return
            scopeStyle = style
            spectrogram.reset()
            if (style == SpectrogramStyle.VINYL) vinyl.reset(nanoTime() / 1_000_000L)
            nextScopeMs = 0L
            if (mode == QuasarMode.OSCILLOSCOPE) renderScopeLocked()
        }
    }

    /**
     * Drives the ring from a Yandex `*.led` pattern. Passing null returns the
     * ring to the mode's generated output.
     */
    fun setRingPattern(pattern: LedPattern?, loop: Boolean = true) {
        synchronized(renderLock) {
            ringPattern = pattern
            ringPatternLoop = loop
            ringPatternStartNs = System.nanoTime()
        }
        repaintNow()
    }

    /** One-shot pattern, e.g. the stock "listen"/"speak" reaction. */
    fun playRingPatternOnce(pattern: LedPattern) = setRingPattern(pattern, loop = false)

    fun clearRingPattern() = setRingPattern(null)

    val hasRingPattern: Boolean get() = ringPattern != null

    private fun repaintNow() {
        synchronized(renderLock) { if (renderFeedbackLocked()) return }
        when (mode) {
            QuasarMode.CLOCK -> tick(LocalTime.now())
            QuasarMode.OSCILLOSCOPE -> synchronized(renderLock) { renderScopeLocked() }
            QuasarMode.ANIMATION -> frameTick()
            else -> synchronized(renderLock) { ringTickLocked() }
        }
    }

    fun tick(now: LocalTime) {
        synchronized(renderLock) {
            if (overlayVisible) {
                frameTickLocked()
                return
            }
            when (mode) {
                QuasarMode.CLOCK -> renderClock(now)
                QuasarMode.AUTO -> renderClock(now)
                QuasarMode.ANIMATION -> renderIdleLocked()
                QuasarMode.TEST -> publish(testRenderer.render(), testRenderer.chaseRing(testStep++))
                QuasarMode.CUSTOM, QuasarMode.OFF -> Unit
                // The visualiser is driven by scopeTick() from a 10 ms timer.
                QuasarMode.OSCILLOSCOPE -> Unit
            }
        }
    }

    /**
     * Timer-driven refresh for everything that animates. The HAL may deliver
     * audio in blocks slower than the configured FPS, so the panel is repainted
     * from the ring buffer on a fixed cadence instead of waiting for the next
     * chunk; animations need the same cadence to hit their frame delays.
     */
    fun frameTick() {
        synchronized(renderLock) {
            frameTickLocked()
        }
    }

    private fun frameTickLocked() {
        volumeRingFeedback?.let {
            if (elapsedMs(it.startNs) >= it.durationMs) {
                volumeRingFeedback = null
                lastAnimationKey = ""
                restoreAfterFeedbackLocked()
                return
            }
        }
        if (renderFeedbackLocked()) return
        val overlay = overlayAnimation
        if (overlay != null) {
            val elapsed = (nanoTime() - overlayStartNs) / 1_000_000L
            if (!overlayLoop && elapsed >= GifDecoder.durationMs(overlay)) {
                overlayAnimation = null
                lastAnimationKey = ""
                restoreAfterOverlayLocked()
            } else {
                publishAnimation(overlay, elapsed, overlayLoop)
            }
            return
        }
        when (mode) {
            QuasarMode.OSCILLOSCOPE -> renderScopeIfDueLocked()
            QuasarMode.ANIMATION -> renderIdleLocked()
            QuasarMode.AUTO -> if (ringPattern != null) ringTickLocked() else renderClock(LocalTime.now())
            QuasarMode.CLOCK, QuasarMode.TEST ->
                if (ringPattern != null) ringTickLocked()
            else -> Unit
        }
    }

    private fun elapsedMs(startNs: Long): Long = ((nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0)

    /** Feedback has its own lifetime and never replaces a user ring pattern/override. */
    private fun renderFeedbackLocked(): Boolean {
        val microphone = microphoneFeedback
        if (microphone != null) {
            val elapsed = elapsedMs(microphone.startNs)
            if (elapsed < microphone.durationMs) {
                val frame = microphone.animation?.let { animationRenderer.render(it, elapsed, loop = false) } ?: lastFrame.copy()
                publish(frame, clockRenderer.renderRing(LocalTime.now().second, ringColor))
                return true
            }
            microphoneFeedback = null
            lastAnimationKey = ""
            restoreAfterFeedbackLocked()
            return true
        }
        val volume = volumeFeedback ?: return false
        val elapsed = elapsedMs(volume.startNs)
        if (volume.timeline.isFinished(elapsed)) {
            volumeFeedback = null
            lastAnimationKey = ""
            restoreAfterFeedbackLocked()
        } else {
            val frame = animationRenderer.renderFrame(volume.timeline.animation, volume.timeline.frameIndexAt(elapsed))
            publish(frame, clockRenderer.renderRing(LocalTime.now().second, ringColor))
        }
        return true
    }

    private fun restoreAfterFeedbackLocked(): Unit {
        if (overlayVisible) frameTickLocked() else restoreAfterOverlayLocked()
    }

    private fun feedbackRingFrameLocked(): RingFrame? {
        microphoneFeedback?.let { feedback ->
            val elapsed = elapsedMs(feedback.startNs)
            if (elapsed < feedback.durationMs) return feedback.pattern?.frameAt(elapsed)
        }
        volumeRingFeedback?.let { feedback ->
            if (elapsedMs(feedback.startNs) < feedback.durationMs) return feedback.frame
        }
        return null
    }

    /** Return directly to the selected renderer, without an idle-animation frame. */
    private fun restoreAfterOverlayLocked() {
        when (mode) {
            QuasarMode.CLOCK, QuasarMode.AUTO -> renderClock(LocalTime.now())
            QuasarMode.OSCILLOSCOPE -> renderScopeLocked()
            QuasarMode.ANIMATION -> renderIdleLocked()
            QuasarMode.TEST -> publish(testRenderer.render(), testRenderer.chaseRing(testStep++))
            QuasarMode.CUSTOM -> publish(customFrame?.copy() ?: ScreenFrame(), RingFrame())
            QuasarMode.OFF -> publish(ScreenFrame(), RingFrame())
        }
    }

    /** Advances a pack-provided ring pattern without touching the screen. */
    private fun ringTickLocked() {
        val frame = ringPatternFrameLocked()
        if (frame == null) {
            // A one-shot pattern just finished: put the mode's own ring back
            // instead of leaving the last frame frozen.
            if (mode == QuasarMode.CLOCK || mode == QuasarMode.AUTO) {
                renderClock(LocalTime.now())
            } else {
                publish(lastFrame.copy(), clockRenderer.renderRing(LocalTime.now().second, ringColor))
            }
            return
        }
        val out = if (ringEnabled) frame.rotated(ringOrigin) else RingFrame(frame.size)
        lastRing = out
        drawRing(out)
    }

    private fun ringPatternFrameLocked(): RingFrame? {
        val pattern = ringPattern ?: return null
        val elapsed = (System.nanoTime() - ringPatternStartNs) / 1_000_000L
        if (!ringPatternLoop && elapsed >= pattern.totalMs) {
            ringPattern = null
            return null
        }
        return pattern.frameAt(elapsed)
    }

    /**
     * Repaints the scope only when the capture delivered a new block. The old
     * implementation rendered from both the timer and the audio thread, so
     * duplicate frames alternated with fresh ones and the panel looked like it
     * was speeding up and slowing down.
     *
     * After playback stops the ring buffer still holds the last samples. They
     * are treated as stale and fed to the renderer as silence, which is what
     * starts the configured fade-out instead of freezing the last frame.
     */
    private fun renderScopeIfDirtyLocked(): Boolean {
        if (scopeStyle == SpectrogramStyle.VINYL) {
            // Rotation and the zoom return keep moving between capture blocks
            // and during silence; only new capture blocks feed beat detection.
            renderScopeLocked()
            return true
        }
        val nowMs = nanoTime() / 1_000_000L
        val seq = pcmSeq
        val stale = lastPcmMs == 0L || nowMs - lastPcmMs > PCM_STALE_MS
        if (seq != renderedPcmSeq) {
            renderedPcmSeq = seq
            if (stale) {
                renderScopeLocked(silent = true)
            } else {
                lastSilenceRenderMs = 0L
                renderScopeLocked()
            }
            return true
        }
        // A display tick between capture polls is not silence. Hold the last
        // trace until new samples arrive or capture really becomes stale.
        if (!stale) return false
        // While the trace fades, repaint at the visualiser cadence so the
        // decay is smooth rather than a once-a-second snap.
        if (if (scopeStyle == SpectrogramStyle.WAVE_TRACE) scopeRenderer.isDecaying else spectrogram.isDecaying) {
            renderScopeLocked(silent = true)
            return true
        }
        // No audio at all: refresh the flat trace once a second so a stopped
        // stream never leaves a stale waveform on the panel.
        if (nowMs - lastSilenceRenderMs >= SILENCE_REFRESH_MS) {
            lastSilenceRenderMs = nowMs
            renderScopeLocked(silent = true)
            return true
        }
        return false
    }

    /** Kept for callers that only need the visualiser cadence. */
    fun scopeTick() = frameTick()

    /** Called from the audio capture thread. */
    fun onAudioChunk(chunk: AudioChunk) {
        if (scopeStyle == SpectrogramStyle.VINYL && mode == QuasarMode.OSCILLOSCOPE) {
            vinyl.observe(chunk.samples, chunk.sampleRate, nanoTime() / 1_000_000L)
        }
        pcm.write(chunk.samples)
        pcmSeq++
        lastPcmMs = nanoTime() / 1_000_000L
        // Rendering happens on the timer thread (scopeTick) so the panel gets
        // a stable cadence and never two identical frames in a row.
    }

    fun drawCustomRgb(rgb888: ByteArray): Boolean {
        if (rgb888.size != ScreenFrame.RGB888_BYTES) return false
        val frame = ScreenFrame.fromRgb888(rgb888)
        return drawCustomFrame(frame)
    }

    fun drawCustomFrame(frame: ScreenFrame): Boolean {
        if (frame.width != ScreenFrame.DEFAULT_WIDTH || frame.height != ScreenFrame.DEFAULT_HEIGHT) return false
        synchronized(renderLock) {
            mode = QuasarMode.CUSTOM
            customFrame = frame.copy()
            lastFrame = frame.copy()
            if (!renderFeedbackLocked()) drawScreen(frame)
        }
        return true
    }

    fun snapshotFrame(): ScreenFrame = synchronized(renderLock) { screenOutputFrame(lastFrame) }

    fun drawCustomRingRgb(rgb888: ByteArray): Boolean {
        if (rgb888.size != RingFrame.RGB888_BYTES) return false
        return drawCustomRing(RingFrame.fromRgb888(rgb888))
    }

    fun drawCustomRing(ringFrame: RingFrame): Boolean {
        if (ringFrame.size != RingFrame.DEFAULT_SIZE) return false
        synchronized(renderLock) {
            val frame = if (ringEnabled) ringFrame.copy() else RingFrame(ringFrame.size)
            ringOverride = frame
            lastRing = frame.copy()
            drawRing(lastRing)
        }
        return true
    }

    /** Drops the externally supplied ring frame and lets the mode draw again. */
    fun clearRingOverride() {
        synchronized(renderLock) {
            ringOverride = null
            nextScopeMs = 0L
        }
    }

    fun snapshotRing(): RingFrame = synchronized(renderLock) { ringOutputFrame(lastRing) }

    fun repaintOutputs() = synchronized(renderLock) {
        drawScreen(lastFrame)
        drawRing(lastRing)
    }

    fun latestPcm(maxSamples: Int = 4096): ShortArray = pcm.snapshot(maxSamples)

    fun audioRms(): Double = pcm.rms(2048)

    fun clearAudio() = pcm.clear()

    private fun renderClock(now: LocalTime) {
        if (renderFeedbackLocked()) return
        val frame = clockRenderer.render(now.hour, now.minute, now.second, now.second % 2 == 0, clockSize)
        val ringFrame = clockRenderer.renderRing(now.second, ringColor)
        publish(frame, ringFrame)
    }

    private fun renderScopeLocked(silent: Boolean = false) {
        if (renderFeedbackLocked()) return
        val nowMs = nanoTime() / 1_000_000L
        fpsWindowFrames++
        if (fpsWindowStartMs == 0L) {
            fpsWindowStartMs = nowMs
        } else if (nowMs - fpsWindowStartMs >= 1_000L) {
            scopeFpsActual = (fpsWindowFrames * 1_000L / (nowMs - fpsWindowStartMs)).toInt()
            fpsWindowStartMs = nowMs
            fpsWindowFrames = 0
        }
        // Keep the same short history for the band filters and ring meter,
        // independent of the main scope's time base.
        val samples = if (silent) ShortArray(0) else pcm.snapshot(512)
        // A pack-provided ring pattern is an explicit user choice, so it wins
        // over the generated clock/VU ring while it is playing.
        val ringFrame = activeRingPatternLocked()
            ?: scopeRenderer.renderRing(samples, ringColor, scopeSensitivity)
        val frame = if (scopeStyle == SpectrogramStyle.VINYL) {
            vinyl.render(nowMs)
        } else if (scopeStyle == SpectrogramStyle.WAVE_TRACE) {
            val filtered = if (silent) samples else filterForBand(samples)
            val window = scopeBand.windowSamples(PCM_RATE)
            scopeRenderer.render(filtered, window, scopeSensitivity)
        } else {
            spectrogram.render(samples, scopeStyle, scopeSensitivity)
        }
        publish(frame, ringFrame)
    }

    private fun filterForBand(samples: ShortArray): ShortArray {
        val pass = bandPass ?: BandPass(PCM_RATE, scopeBand).also { bandPass = it }
        pass.reset()
        return pass.process(samples)
    }

    private fun renderIdleLocked() {
        if (renderFeedbackLocked()) return
        val animation = idleAnimation
        if (animation == null) {
            publish(ScreenFrame(), activeRingPatternLocked() ?: clockRenderer.renderRing(LocalTime.now().second, ringColor))
            return
        }
        val elapsed = (System.nanoTime() - idleStartNs) / 1_000_000L
        // The idle screen always loops: several stock clips have no NETSCAPE
        // loop block, and a frozen last frame looked like "animation stopped".
        publishAnimation(animation, elapsed, loop = true)
    }

    private fun publishAnimation(animation: GifAnimation, elapsedMs: Long, loop: Boolean) {
        val frameIndex = GifDecoder.frameIndexAt(animation, elapsedMs, loop)
        val key = "${System.identityHashCode(animation)}:$frameIndex:$animationColor:$loop"
        if (key == lastAnimationKey) return
        lastAnimationKey = key
        val frame = animationRenderer.render(animation, elapsedMs, animationColor, loop = loop)
        publish(frame, activeRingPatternLocked() ?: clockRenderer.renderRing(LocalTime.now().second, ringColor))
    }

    /** Rotates a running ring pattern into the physical orientation. */
    private fun activeRingPatternLocked(): RingFrame? {
        val frame = ringPatternFrameLocked() ?: return null
        return if (ringEnabled) frame.rotated(ringOrigin) else RingFrame(frame.size)
    }

    /** Reserve the next deadline only after a frame was rendered. Caller holds renderLock. */
    private fun renderScopeIfDueLocked() {
        // Monotonic clock: a wall-clock jump must not stall the visualiser.
        val now = nanoTime() / 1_000_000L
        val interval = 1000L / scopeFps.coerceIn(1, MAX_SCOPE_FPS)
        if (now < nextScopeMs) return
        // Capture and display have independent clocks. If PCM arrives just
        // after this tick, leave the deadline due so the next tick can draw it.
        // Consuming an empty slot discards otherwise timely capture blocks.
        if (!renderScopeIfDirtyLocked()) return
        // Keep a deadline: resetting it to a slightly late timer wakeup makes
        // the next on-time tick miss its slot, turning 50 fps into ~33 fps.
        // Skip an old deadline after a real stall; never replay a frame backlog.
        nextScopeMs = if (nextScopeMs == 0L || now - nextScopeMs >= interval) now + interval
            else nextScopeMs + interval
    }

    private fun publish(frame: ScreenFrame, ringFrame: RingFrame) {
        lastFrame = frame
        val override = ringOverride
        val pattern = if (override == null) ringPatternFrameLocked() else null
        val base = feedbackRingFrameLocked() ?: override ?: pattern ?: ringFrame
        lastRing = if (ringEnabled) base.rotated(ringOrigin) else RingFrame(base.size)
        drawScreen(frame)
        drawRing(lastRing)
    }

    // Keep raw frames intact so brightness changes never compound and can
    // restore a static frame immediately, including a paused volume overlay.
    private fun screenOutputFrame(frame: ScreenFrame): ScreenFrame = frame.copy().also { out ->
        val gain = if (screenEnabled && mode != QuasarMode.OFF) screenBrightness / 100f else 0f
        for (i in out.pixels.indices) out.pixels[i] = ColorUtil.scale(out.pixels[i], gain)
    }

    private fun ringOutputFrame(frame: RingFrame): RingFrame = frame.copy().also { out ->
        val gain = if (ringEnabled) ringBrightness / 100f else 0f
        for (i in out.pixels.indices) out.pixels[i] = ColorUtil.scale(out.pixels[i], gain)
    }

    private fun drawScreen(frame: ScreenFrame): Boolean = screen.drawScreen(screenOutputFrame(frame))

    private fun drawRing(frame: RingFrame): Boolean = ring.drawRing(ringOutputFrame(frame))

    companion object {
        /** 50 fps is smooth on the panel and above the HAL block rate. */
        const val MAX_SCOPE_FPS = 50

        /** Pipeline rate of the capture path (Visualizer is decimated to this). */
        const val PCM_RATE = 16_000

        /** Refresh the flat trace at least this often when no audio arrives. */
        private const val SILENCE_REFRESH_MS = 1_000L

        /** PCM older than this is treated as stopped playback, not a signal. */
        private const val PCM_STALE_MS = 180L
    }
}
