package quasar.rubcut.openio.data.audio

import android.content.*
import android.os.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** IPC client for the app's physical microphone process, independent of Visualizer. */
class MicrophoneCapture(
    private val context: Context,
    private val routeActive: () -> Boolean,
    private val onChunk: (ShortArray) -> Unit,
) {
    private val thread = HandlerThread("openio-microphone-client").apply { start() }
    private val handler = Handler(thread.looper)
    @Volatile private var session: Session? = null
    private var stoppingSession: Session? = null
    @Volatile private var lastChunkAt = 0L
    @Volatile var lastError: String? = null
        private set
    val isRunning: Boolean get() = session != null && routeActive() && lastChunkAt > 0 && SystemClock.elapsedRealtime() - lastChunkAt < 2_000L

    private inner class Session(val producer: Boolean) : ServiceConnection {
        var remote: Messenger? = null
        var bound = false
        val stopped = CountDownLatch(1)
        val inbox = Messenger(Handler(thread.looper) { message ->
            if (message.what == MicrophoneCaptureService.STOPPED) stopped.countDown()
            if (session !== this) return@Handler true
            when (message.what) {
            MicrophoneCaptureService.CHUNK -> message.data.getShortArray("pcm")?.let {
                if (!routeActive()) { it.fill(0); return@let }
                lastChunkAt = SystemClock.elapsedRealtime()
                lastError = null
                onChunk(it)
            }
            MicrophoneCaptureService.ERROR -> lastError = message.data.getString("error")
            MicrophoneCaptureService.STOPPED -> {
                session = null
                lastChunkAt = 0
                unbind()
            }
            }
            true
        })
        val pulse = object : Runnable {
            override fun run() {
                if (session !== this@Session) return
                if (routeActive()) {
                    runCatching { remote?.send(Message.obtain(null, MicrophoneCaptureService.PULSE)) }
                } else {
                    lastChunkAt = 0
                    lastError = "Системный вход микрофона потерян"
                    runCatching { remote?.send(Message.obtain(null, MicrophoneCaptureService.STOP)) }
                }
                handler.postDelayed(this, 1_000L)
            }
        }

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            handler.post {
                if (session !== this || !routeActive()) {
                    stopped.countDown()
                    if (session === this) session = null
                    unbind()
                    return@post
                }
                remote = Messenger(binder)
                runCatching { remote?.send(Message.obtain(null, MicrophoneCaptureService.START).apply {
                    replyTo = inbox
                    arg1 = if (producer) 1 else 0
                }) }
                handler.post(pulse)
            }
        }
        override fun onServiceDisconnected(name: ComponentName) {
            handler.post {
                stopped.countDown()
                if (session === this) {
                    session = null
                    lastChunkAt = 0
                    lastError = "Процесс микрофона завершён"
                }
                unbind()
            }
        }

        fun unbind() {
            handler.removeCallbacks(pulse)
            if (bound) runCatching { context.unbindService(this) }
            bound = false
        }
    }

    @Synchronized fun start(producer: Boolean = false) {
        session?.let {
            if (it.producer == producer || !stop()) return
        }
        stoppingSession?.let { pending ->
            if (pending.stopped.count != 0L) {
                lastError = "Предыдущая запись микрофона ещё завершается"
                return
            }
            pending.unbind()
            stoppingSession = null
        }
        lastError = null
        lastChunkAt = 0
        val next = Session(producer)
        session = next
        next.bound = context.bindService(Intent(context, MicrophoneCaptureService::class.java), next, Context.BIND_AUTO_CREATE)
        if (!next.bound) { session = null; lastError = "Не удалось запустить микрофон" }
    }

    /** Called on the controller worker, never the Binder callback/main thread. */
    @Synchronized fun stop(): Boolean {
        val previous = session ?: stoppingSession ?: return true
        val alreadyStopping = stoppingSession === previous
        session = null
        lastChunkAt = 0
        if (!alreadyStopping) {
            stoppingSession = previous
            handler.post {
                handler.removeCallbacks(previous.pulse)
                if (previous.remote == null) previous.stopped.countDown()
                else runCatching { previous.remote?.send(Message.obtain(null, MicrophoneCaptureService.STOP)) }
            }
        }
        val closed = previous.stopped.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)
        if (closed) {
            if (stoppingSession === previous) stoppingSession = null
            lastError = null
            handler.post { previous.unbind() }
        } else {
            lastError = "Клиент AudioRecord ещё не завершил запись"
        }
        return closed
    }

    fun close() {
        stop()
        thread.quitSafely()
    }

    companion object {
        private const val STOP_WAIT_MS = 5_000L
    }
}
