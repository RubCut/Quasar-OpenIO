package quasar.rubcut.openio.service

import android.content.Context
import android.os.Process
import android.os.SystemClock
import quasar.rubcut.openio.data.root.RootShell

/** Owns the read-only root observer; periodic dump sampling remains the fallback. */
class MediaSessionObserver(
    private val context: Context,
    private val onSample: (MediaSessionSnapshot, Long) -> Unit,
) {
    private val lock = Any()
    private var child: java.lang.Process? = null
    @Volatile private var receivedAtMs = 0L
    private var launchedAtMs = 0L
    private var nextStartMs = 0L
    private var closed = false

    val active: Boolean get() = receivedAtMs > 0 && SystemClock.elapsedRealtime() - receivedAtMs < 2000

    fun tick(): Unit = synchronized(lock) {
        if (closed) return
        val now = SystemClock.elapsedRealtime()
        if (child != null && (!child!!.isAlive || (now - maxOf(launchedAtMs, receivedAtMs) > 3000))) {
            closeChild()
        }
        if (child == null && now >= nextStartMs) {
            nextStartMs = now + 5000
            runCatching {
                val command = "CLASSPATH=${RootShell.shellQuote(context.applicationInfo.sourceDir)} exec /system/bin/app_process /system/bin " +
                    "quasar.rubcut.openio.service.MediaSessionObserverMain ${Process.myPid()}"
                val process = RootShell().start(command)
                child = process
                receivedAtMs = 0
                launchedAtMs = now
                Thread({
                    runCatching {
                        process.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                val sample = MediaSessionSnapshot.parseObserver(line, SystemClock.elapsedRealtime())
                                if (sample != null) synchronized(lock) {
                                    if (!closed && child === process) {
                                        receivedAtMs = SystemClock.elapsedRealtime()
                                        onSample(sample.first, sample.second)
                                    }
                                }
                            }
                        }
                    }
                }, "openio-media-events").apply { isDaemon = true; start() }
            }
        }
        runCatching { child?.outputStream?.apply { write("LIVE\n".toByteArray()); flush() } }
            .onFailure { closeChild() }
    }

    fun close(): Unit = synchronized(lock) {
        closed = true
        closeChild()
    }

    private fun closeChild() {
        val process = child
        child = null
        receivedAtMs = 0
        runCatching { process?.outputStream?.close() }
        runCatching { process?.destroy() }
    }
}
