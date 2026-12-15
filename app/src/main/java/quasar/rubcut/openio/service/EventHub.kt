package quasar.rubcut.openio.service

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ArrayBlockingQueue

/**
 * Fan-out of JSON event lines. Every listener is isolated: a broken socket
 * must never take down the audio or input producer thread.
 */
class EventHub(private val historyLimit: Int = 200) : AutoCloseable {
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val history = ArrayDeque<String>()
    @Volatile private var closed = false

    private class Listener(private val consume: (String) -> Unit) : AutoCloseable {
        private val pending = ArrayBlockingQueue<String>(64)
        @Volatile private var closed = false
        private val worker = Thread({
            while (!closed) {
                val event = try { pending.take() } catch (_: InterruptedException) { break }
                if (!closed) runCatching { consume(event) }
            }
        }, "openio-event-client").apply { isDaemon = true; start() }

        fun offer(event: String) {
            if (closed) return
            // Events are also retained in history. A stalled socket gets a
            // bounded recent tail instead of blocking input or other clients.
            if (!pending.offer(event)) { pending.poll(); pending.offer(event) }
        }

        override fun close() {
            closed = true
            pending.clear()
            worker.interrupt()
        }
    }

    fun emit(json: String) {
        if (closed) return
        synchronized(history) {
            history.addLast(json)
            while (history.size > historyLimit) history.removeFirst()
        }
        for (listener in listeners) listener.offer(json)
    }

    fun add(listener: (String) -> Unit): AutoCloseable {
        val subscription = Listener(listener)
        listeners.add(subscription)
        if (closed) { listeners.remove(subscription); subscription.close() }
        return AutoCloseable { listeners.remove(subscription); subscription.close() }
    }

    fun recent(): List<String> = synchronized(history) { history.toList() }

    fun listenerCount(): Int = listeners.size

    override fun close() {
        closed = true
        listeners.forEach { it.close() }
        listeners.clear()
    }
}
