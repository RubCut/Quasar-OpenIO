package quasar.rubcut.openio.data.audio

import java.util.concurrent.Executor

/** One pending target; optional display previews are independent of system write completion. */
internal class VolumeControl(
    initial: Level?,
    private val executor: Executor,
    private val feedbackExecutor: Executor,
    private val read: () -> Level?,
    private val write: (Int) -> Unit,
    private val onChange: (Change) -> Unit,
    private val onError: (Exception) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onPreview: ((Change) -> Unit)? = null,
) {
    data class Level(val value: Int, val maximum: Int) {
        init { require(maximum > 0 && value in 0..maximum) }
        val percent: Int get() = ((value * 100L + maximum / 2) / maximum).toInt()
    }
    data class Change(val previous: Level?, val current: Level, val source: String)
    private data class Request(val level: Level, val revision: Long, val source: String)

    private val lock = Any()
    private val ioLock = Any()
    private var target = initial
    private var actual = initial
    private var reported = initial
    private var revision = 0L
    private var applied = 0L
    private var failed = -1L
    private var source = "system"
    private data class Observation(val source: String, val revision: Long, val silent: Boolean, val value: Int? = null)
    private var observation: Observation? = null
    private var feedback: Request? = null
    private var preview: Request? = null
    private var previewed = initial
    private var feedbackScheduled = false
    private data class Echo(val previous: Int, val value: Int, val atMs: Long)
    private val echoes = ArrayDeque<Echo>()
    private var scheduled = false
    private var closed = false

    fun adjust(delta: Int, source: String): Boolean = synchronized(lock) {
        val current = target ?: return false
        if (closed || delta == 0) return false
        requestLocked(current.copy(value = (current.value.toLong() + delta).coerceIn(0, current.maximum.toLong()).toInt()), source)
        true
    }

    /** Web setters share the same target and writer; an older rotary write cannot win later. */
    fun set(value: Int, source: String): Boolean {
        val requested = synchronized(lock) {
            val current = target ?: return false
            if (closed) return false
            requestLocked(current.copy(value = value.coerceIn(0, current.maximum)), source)
            revision
        }
        return applyLatest() && synchronized(lock) { failed < requested }
    }

    fun observe(source: String, value: Int? = null, previous: Int? = null, silent: Boolean = false) = synchronized(lock) {
        if (closed) return
        // Android can coalesce several writes, repeat one notification, or
        // deliver an older notification last. Retain a bounded write history
        // rather than consuming a pair on the first matching broadcast.
        if (previous != null && value != null && (previous == value ||
            (source != "event4" && ownEchoLocked(previous, value)))) return
        observation = Observation(source, revision, silent, value)
        scheduleLocked()
    }

    private fun ownEchoLocked(previous: Int, value: Int): Boolean {
        val oldest = nowMs() - 2_000L
        while (echoes.firstOrNull()?.let { it.atMs < oldest } == true) echoes.removeFirst()
        var reached = previous
        for (echo in echoes) {
            if (echo.previous == reached) {
                reached = echo.value
                if (reached == value) return true
            }
        }
        return false
    }

    fun close() = synchronized(lock) {
        closed = true
        observation = null
        feedback = null
        preview = null
    }

    private fun requestLocked(level: Level, source: String) {
        target = level
        this.source = source
        revision++
        previewLocked(level, revision, source)
        scheduleLocked()
    }

    private fun previewLocked(level: Level, revision: Long, source: String) {
        if (onPreview == null) return
        preview = Request(level, revision, source)
        scheduleFeedbackLocked()
    }

    private fun scheduleLocked() {
        if (scheduled) return
        scheduled = true
        executor.execute(::drain)
    }

    private fun applyLatest(): Boolean = synchronized(ioLock) {
        val request = synchronized(lock) {
            if (closed || applied == revision) return true
            Request(target ?: return false, revision, source)
        }
        val echo = actual?.takeIf { it != request.level }?.let { Echo(it.value, request.level.value, nowMs()) }
        try {
            // Do not read back each step: AudioService/device echoes may lag the write.
            synchronized(lock) {
                if (echo != null) {
                    if (echoes.size == 64) echoes.removeFirst()
                    echoes.addLast(echo)
                }
            }
            if (request.level != actual) write(request.level.value)
            synchronized(lock) {
                actual = request.level
                applied = request.revision
                feedback = request
                // An invalidation queued before this write cannot supersede it
                // with an AudioService reading from before the new request.
                if (observation?.revision?.let { it < request.revision } == true) observation = null
                // Render completed writes during a continuous spin too. The
                // feedback slot is replaceable, so a slow draw skips old steps.
                if (observation == null) scheduleFeedbackLocked()
            }
            true
        } catch (error: Exception) {
            synchronized(lock) {
                applied = request.revision
                failed = request.revision
                if (echo != null) echoes.remove(echo)
                if (revision == request.revision) {
                    target = actual
                    actual?.let { previewLocked(it, revision, "system") }
                }
                observation = Observation("system", revision, false)
            }
            onError(error)
            false
        }
    }

    private fun readLatest() = synchronized(ioLock) {
        val pending = synchronized(lock) {
            if (closed || applied != revision) return
            val pendingSource = observation ?: return
            observation = null
            revision to pendingSource
        }
        val level = try { read() } catch (error: Exception) { onError(error); null } ?: return
        synchronized(lock) {
            // Input arriving during the query owns the newer target. Broadcasts
            // only invalidate a reading; they never write or replay old payloads.
            if (revision != pending.first || closed) return
            // An unmatched/coalesced broadcast must not turn an unrelated stale
            // query (e.g. zero) into a new baseline. A real external change has
            // a matching notification, or an explicit refresh without a payload.
            if (pending.second.source != "event4" && pending.second.value != null &&
                level.value != pending.second.value && level != actual) return
            val changed = actual != level
            if (changed) echoes.clear()
            target = level
            actual = level
            if (pending.second.silent) {
                reported = level
                previewed = level
                feedback = null
            } else if (reported != level && (changed || feedback == null)) {
                feedback = Request(level, revision, pending.second.source)
                previewLocked(level, revision, pending.second.source)
            }
        }
    }

    private fun drain() {
        while (true) {
            if (synchronized(lock) { closed }) return
            applyLatest()
            readLatest()
            synchronized(lock) {
                if (applied != revision || observation != null) return@synchronized
                scheduleFeedbackLocked()
                scheduled = false
                return
            }
        }
    }

    private fun scheduleFeedbackLocked() {
        if (feedbackScheduled || (feedback == null && preview == null)) return
        feedbackScheduled = true
        feedbackExecutor.execute {
            while (true) {
                val delivery = synchronized(lock) {
                    if (closed) {
                        feedbackScheduled = false
                        return@execute
                    }
                    val pending = preview
                    preview = null
                    if (pending != null && pending.revision == revision && pending.level == target) {
                        val change = Change(previewed, pending.level, pending.source)
                        previewed = pending.level
                        return@synchronized change to checkNotNull(onPreview)
                    }
                    val next = feedback
                    feedback = null
                    if (next == null || next.revision != applied || next.level != actual) {
                        feedbackScheduled = false
                        return@execute
                    }
                    Change(reported, next.level, next.source).also { reported = next.level } to onChange
                }
                try { delivery.second(delivery.first) } catch (error: Exception) { onError(error) }
            }
        }
    }
}
