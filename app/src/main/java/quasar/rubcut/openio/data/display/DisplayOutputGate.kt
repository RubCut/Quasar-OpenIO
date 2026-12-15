package quasar.rubcut.openio.data.display

/** Serializes writers with a draining hardware stop before an external handoff. */
class DisplayOutputGate(
    private val startHardware: () -> Boolean,
    private val stopHardware: () -> Unit,
    private val suspendHardware: (Boolean) -> Unit = { stopHardware() },
) {
    private val lock = Any()
    private var requested = false
    private var running = false
    @Volatile var suspended = false
        private set
    @Volatile var enabled = false

    fun start(): Boolean = synchronized(lock) {
        requested = true
        if (suspended) return true
        if (!running) running = startHardware()
        running
    }

    fun stop(): Unit = synchronized(lock) {
        enabled = false
        requested = false
        suspended = false
        stopHardware()
        running = false
    }

    fun suspend(keepScreen: Boolean = false): Boolean = synchronized(lock) {
        if (!requested || !running || !enabled) return false
        // This joins the native writer and closes BOTH framebuffer mappings.
        // No acknowledgement can escape while an earlier native frame is in flight.
        suspendHardware(keepScreen)
        running = false
        suspended = true
        true
    }

    fun resume(): Boolean = synchronized(lock) {
        if (!suspended) return true
        if (requested && !running) running = startHardware()
        if (requested && !running) return false
        suspended = false
        true
    }

    fun write(publish: () -> Boolean): Boolean = synchronized(lock) {
        enabled && running && !suspended && publish()
    }
}
