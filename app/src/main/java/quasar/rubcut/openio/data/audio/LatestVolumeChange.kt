package quasar.rubcut.openio.data.audio

import java.util.concurrent.Executor

/** A slow event consumer gets the latest level, without delaying screen feedback. */
internal class LatestVolumeChange<T>(private val executor: Executor, private val consume: (T) -> Unit) {
    private val lock = Any()
    private var pending: T? = null
    private var scheduled = false
    private var closed = false

    fun post(value: T) = synchronized(lock) {
        if (closed) return
        pending = value
        if (scheduled) return
        scheduled = true
        executor.execute {
            while (true) {
                val latest = synchronized(lock) {
                    val next = pending
                    pending = null
                    if (closed || next == null) {
                        scheduled = false
                        return@execute
                    }
                    next
                }
                consume(latest)
            }
        }
    }

    fun close() = synchronized(lock) { closed = true; pending = null }
}
