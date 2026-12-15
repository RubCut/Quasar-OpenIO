package quasar.rubcut.openio.data.root

import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Explicit wrapper around KernelSU's su. Bounded commands each own a child;
 * callers starting a supervisor own its streams and lifecycle themselves.
 */
class RootShell internal constructor(
    private val defaultTimeoutMs: Long,
    private val suCandidates: List<String>,
    private val processStarter: (List<String>) -> Process,
) {
    constructor(defaultTimeoutMs: Long = 20_000L) : this(defaultTimeoutMs, SU_CANDIDATES, { command ->
        ProcessBuilder(command).redirectErrorStream(true).start()
    })

    @Volatile private var selectedSu: String? = null

    data class Result(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean = false,
        val started: Boolean = true,
    ) {
        val ok: Boolean get() = started && exitCode == 0 && !timedOut
        val isRoot: Boolean get() = ok && ROOT_UID.containsMatchIn(output)
    }

    fun run(command: String, timeoutMs: Long = defaultTimeoutMs): Result =
        runProcess({ start(command) }, timeoutMs)

    /** Run the narrowly-scoped audio controller in init's global mount namespace. */
    fun runAsInit(command: String, timeoutMs: Long = defaultTimeoutMs): Result =
        runProcess({ startSu(listOf("-M", "-Z", "u:r:init:s0", "-c", command)) }, timeoutMs)

    /** Caller owns the streams and lifecycle of a long-running root child. */
    @Throws(IOException::class)
    fun start(command: String): Process = startSu(listOf("-c", command))

    private fun startSu(arguments: List<String>): Process {
        val failures = mutableListOf<String>()
        val candidates = (listOfNotNull(selectedSu) + suCandidates).distinct()
        for (candidate in candidates) {
            try {
                val process = processStarter(listOf(candidate) + arguments)
                selectedSu = candidate
                return process
            } catch (error: IOException) {
                if (selectedSu == candidate) selectedSu = null
                failures += "$candidate: ${error.message ?: error.javaClass.simpleName}"
            }
        }
        // Only a failed spawn permits another path. Never replay a command
        // after su started: its exit code (including an authorization denial)
        // is authoritative and it may already have changed the device.
        throw IOException("su start failed: ${failures.joinToString("; ")}")
    }

    private fun runProcess(start: () -> Process, timeoutMs: Long): Result {
        val process = try {
            start()
        } catch (e: IOException) {
            return Result(127, e.message ?: "su start failed", started = false)
        }
        val output = StringBuilder()
        val reader = Thread({
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) { output.append(line).append('\n') }
                    }
                }
            } catch (_: IOException) {
                // Process was killed or the stream closed; the exit code is authoritative.
            }
        }, "quasar-root-reader")
        reader.isDaemon = true
        reader.start()
        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            process.destroyForcibly()
            try {
                process.waitFor(2, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        try {
            reader.join(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val text = synchronized(output) { output.toString().trimEnd() }
        return Result(if (finished) process.exitValue() else -1, text, !finished)
    }

    fun runScript(script: String, timeoutMs: Long = defaultTimeoutMs): Result =
        run("sh -c ${shellQuote(script)}", timeoutMs)

    fun checkRoot(): Result = run("id")

    fun isRoot(): Boolean = checkRoot().isRoot

    fun sdkPids(): List<Int> {
        val result = run("pidof com.yandex.io.sdk")
        if (!result.ok) return emptyList()
        return result.output.trim().split(Regex("\\s+"))
            .mapNotNull { it.toIntOrNull() }
    }

    fun processState(pid: Int): String? {
        val result = run("cat /proc/$pid/stat 2>/dev/null")
        if (!result.ok || result.output.isBlank()) return null
        // Field 3 is the state character, after the parenthesized command name.
        val end = result.output.lastIndexOf(')')
        if (end < 0 || end + 2 >= result.output.length) return null
        return result.output.substring(end + 2, end + 3)
    }

    companion object {
        private val ROOT_UID = Regex("^uid=0(?:\\(|\\s|$)", RegexOption.MULTILINE)
        private val SU_CANDIDATES = listOf(
            "/system/bin/su",
            "/sbin/su",
            "/system/xbin/su",
            "/dev/yandex-ksu/ksu-su",
            "su",
        )

        fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    }
}
