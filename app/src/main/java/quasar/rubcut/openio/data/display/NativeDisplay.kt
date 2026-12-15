package quasar.rubcut.openio.data.display

import android.util.Log
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.model.ScreenFrame
import quasar.rubcut.openio.domain.port.RingOutput
import quasar.rubcut.openio.domain.port.ScreenOutput

/**
 * mmap-based output to /dev/graphics/fb4 (25x16, RGB888) and fb5 (24x1).
 * All drawing happens on a dedicated native thread; Kotlin only publishes the
 * newest frame, so a slow panel can never block the render loop.
 */
class NativeDisplay : ScreenOutput, RingOutput {
    private val loaded: Boolean = try {
        System.loadLibrary("quasar_native")
        true
    } catch (e: Throwable) {
        Log.e(TAG, "native library unavailable", e)
        false
    }

    private val gate = DisplayOutputGate(
        startHardware = { loaded && runCatching { nativeStartDisplay() }.getOrDefault(false) },
        stopHardware = { if (loaded) nativeStopDisplay() },
        suspendHardware = { nativeSuspendDisplay(it) },
    )

    var writesEnabled: Boolean
        get() = gate.enabled
        set(value) { gate.enabled = value }

    val outputsSuspended: Boolean get() = gate.suspended

    fun start(): Boolean = gate.start()

    fun stop() {
        runCatching { gate.stop() }
    }

    fun suspendOutputs(keepScreen: Boolean): Boolean = runCatching { gate.suspend(keepScreen) }.getOrDefault(false)

    fun resumeOutputs(): Boolean = runCatching { gate.resume() }.getOrDefault(false)

    override fun drawScreen(frame: ScreenFrame): Boolean =
        gate.write { runCatching { nativeSetScreen(frame.pixels) }.getOrDefault(false) }

    override fun drawRing(frame: RingFrame): Boolean =
        gate.write { runCatching { nativeSetRing(frame.pixels) }.getOrDefault(false) }

    fun readScreen(): ByteArray? = readFrame(false, ScreenFrame.RGB888_BYTES)

    fun readRing(): ByteArray? = readFrame(true, RingFrame.RGB888_BYTES)

    private fun readFrame(ring: Boolean, size: Int): ByteArray? =
        if (loaded) runCatching { nativeReadFrame(ring)?.takeIf { it.size == size } }.getOrNull() else null

    fun info(): String = if (!loaded) "native unavailable" else runCatching { nativeDisplayInfo() }.getOrDefault("unknown")

    fun metrics(): String = if (!loaded) "{}" else runCatching { nativeDisplayMetrics() }.getOrDefault("{}")

    private external fun nativeStartDisplay(): Boolean
    private external fun nativeStopDisplay()
    private external fun nativeSuspendDisplay(keepScreen: Boolean)
    private external fun nativeSetScreen(pixels: IntArray): Boolean
    private external fun nativeSetRing(pixels: IntArray): Boolean
    private external fun nativeDisplayInfo(): String
    private external fun nativeDisplayMetrics(): String
    private external fun nativeReadFrame(ring: Boolean): ByteArray?

    companion object {
        private const val TAG = "QuasarDisplay"
    }
}
