package quasar.rubcut.openio.data.root

import java.io.File

/** Identity obtained from a full guard check. A recycled PID is not the same watchdog. */
internal data class GuardProcess(val pid: Int, val born: Long) {
    fun running(): Boolean? = runCatching { matches(File("/proc/$pid/stat").readText()) }.getOrNull()

    fun matches(stat: String): Boolean {
        // Field 2 (comm) can contain spaces and right parentheses. Start time is field 22.
        val fields = stat.substringAfterLast(") ", "").split(' ')
        return stat.substringBefore(' ').toIntOrNull() == pid && fields.getOrNull(19)?.toLongOrNull() == born &&
            fields.first() in setOf("R", "S", "D", "I")
    }

    companion object {
        fun fromStatus(line: String, owner: Int): GuardProcess? {
            val tokens = line.trim().split(Regex("\\s+"))
            if ("guard=1" !in tokens || "owner=$owner" !in tokens) return null
            val stamp = tokens.singleOrNull { it.startsWith("watch=") }?.removePrefix("watch=") ?: return null
            val pid = stamp.substringBefore(':').toIntOrNull() ?: return null
            val born = stamp.substringAfter(':', "").toLongOrNull() ?: return null
            return if (pid > 1 && born > 0) GuardProcess(pid, born) else null
        }
    }
}
