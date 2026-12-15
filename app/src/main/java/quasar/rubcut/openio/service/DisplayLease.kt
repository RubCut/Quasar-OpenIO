package quasar.rubcut.openio.service

/** One capability owns both outputs for a fixed five minutes of monotonic time. */
class DisplayLease(
    private val nowMs: () -> Long,
    private val suspendOutputs: (keepScreen: Boolean) -> Boolean,
    private val resumeOutputs: () -> Boolean,
) {
    /** One registration per grant. A duplicate acquire cannot change the writer's lifetime. */
    interface OwnerWatch {
        fun link(): Boolean
        fun unlink()
    }

    data class Session(
        val owner: String, val token: String, val expiresAtMs: Long,
        val acknowledgeRevoke: Boolean, val revokeReason: String? = null,
        val restoring: Boolean = false, val watch: OwnerWatch? = null,
    )
    data class Result(val ok: Boolean, val reason: String, val session: Session?)

    private val lock = Any()
    private var held: Session? = null
    val session: Session? get() = synchronized(lock) { held }

    /** Read output flags and ownership together, including across restoration. */
    fun <T> snapshot(read: (Session?) -> T): T = synchronized(lock) { read(held) }

    fun acquire(owner: String, token: String, acknowledgeRevoke: Boolean = false, keepScreen: Boolean = false,
                watch: OwnerWatch? = null): Result = synchronized(lock) {
        val current = held
        if (current != null) {
            if (nowMs() >= current.expiresAtMs) return Result(false, "expired", current)
            if (current.owner != owner || current.token != token || current.revokeReason != null || current.restoring) {
                return Result(false, "busy", current)
            }
            return Result(true, "already_acquired", current)
        }
        if (watch != null && !watch.link()) return Result(false, "owner_died", null)
        try {
            if (!suspendOutputs(keepScreen)) return Result(false, "outputs_unavailable", null)
            val next = Session(owner, token, nowMs() + TIMEOUT_MS, acknowledgeRevoke, watch = watch)
            held = next
            Result(true, "acquired", next)
        } finally {
            if (held == null) watch?.unlink()
        }
    }

    /** Ask the owner to close its writer; outputs remain suspended until release or expiry. */
    fun requestRevocation(reason: String): Result = synchronized(lock) {
        val current = held ?: return Result(true, "released", null)
        if (current.revokeReason == null) held = current.copy(revokeReason = reason)
        if (!current.acknowledgeRevoke) return restore("released")
        Result(true, "revocation_requested", held)
    }

    fun release(owner: String, token: String): Result = synchronized(lock) {
        val current = held ?: return Result(false, "no_session", null)
        if (current.owner != owner || current.token != token) return Result(false, "wrong_session", current)
        restore("released")
    }

    /** A queued death can arrive after unlink, even after the same client acquired again. */
    fun ownerDied(watch: OwnerWatch): Result? = synchronized(lock) {
        val current = held ?: return null
        if (current.watch !== watch) return null
        held = current.copy(revokeReason = "owner_died")
        restore("released")
    }

    /** A valid release or an elapsed deadline permits retries, a revoke request alone does not. */
    fun expire(): Result? = synchronized(lock) {
        val current = held ?: return null
        if (current.restoring) return restore("released")
        if (nowMs() < current.expiresAtMs) return null
        restore("expired")
    }

    private fun restore(reason: String): Result {
        val current = checkNotNull(held)
        if (!resumeOutputs()) {
            if (reason == "released") held = current.copy(restoring = true)
            return Result(false, "restore_failed", held)
        }
        held = null
        current.watch?.unlink()
        return Result(true, reason, current)
    }

    /** Normal controller handoff/service shutdown owns its existing cleanup. */
    fun cancel(): Session? = synchronized(lock) { held.also { held = null; it?.watch?.unlink() } }

    companion object {
        const val TIMEOUT_MS = 300_000L
        fun validToken(token: String): Boolean = token.length in 16..128 && token.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_'
        }
        fun validOwner(owner: String): Boolean = owner.length in 1..255 && owner.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_'
        }
    }
}
