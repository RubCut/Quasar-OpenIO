package quasar.rubcut.openio.data.root

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class RootShellTest {
    private class Child(
        private val code: Int = 0,
        output: String = "uid=0(root) gid=0(root)",
        private var completed: Boolean = true,
    ) : Process() {
        private val stdout = ByteArrayInputStream(output.toByteArray())
        private val stdin = ByteArrayOutputStream()
        var killed = false
            private set

        override fun getInputStream() = stdout
        override fun getOutputStream() = stdin
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = code
        override fun waitFor(timeout: Long, unit: TimeUnit) = completed
        override fun exitValue() = if (completed) code else throw IllegalThreadStateException()
        override fun isAlive() = !completed
        override fun destroy() { completed = true }
        override fun destroyForcibly(): Process {
            killed = true
            completed = true
            return this
        }
    }

    private val candidates = listOf("/system/bin/su", "/dev/yandex-ksu/ksu-su", "su")

    @Test fun failedSpawnTriesAnAbsoluteAlternativeWithoutChangingTheCommand() {
        val calls = mutableListOf<List<String>>()
        val shell = RootShell(100, candidates) { arguments ->
            calls += arguments
            if (arguments.first() == candidates.first()) throw IOException("error=13, Permission denied")
            Child(output = "done")
        }
        val command = "printf '%s' 'one two; three'"

        assertTrue(shell.run(command).ok)
        assertEquals(candidates.take(2).map { listOf(it, "-c", command) }, calls)
    }

    @Test fun aFailedProbeDoesNotPreventRecoveryOnTheSameInstance() {
        var available = false
        var starts = 0
        val shell = RootShell(100, candidates) {
            starts++
            if (!available) throw IOException("error=13, Permission denied")
            Child()
        }

        val first = shell.checkRoot()
        assertFalse(first.started)
        assertFalse(first.isRoot)
        available = true
        assertTrue(shell.checkRoot().isRoot)
        assertEquals(candidates.size + 1, starts)
    }

    @Test fun grantDenialIsNotReplayedUsingAnotherSuPath() {
        var starts = 0
        val shell = RootShell(100, candidates) {
            starts++
            Child(1, "Permission denied")
        }

        val result = shell.checkRoot()
        assertTrue(result.started)
        assertFalse(result.isRoot)
        assertEquals(1, result.exitCode)
        assertEquals("Permission denied", result.output)
        assertEquals(1, starts)
    }

    @Test fun aTimeoutKillsTheChildWithoutReplayingTheCommand() {
        var starts = 0
        val child = Child(completed = false)
        val shell = RootShell(100, candidates) {
            starts++
            child
        }

        val result = shell.run("id")
        assertTrue(result.started)
        assertTrue(result.timedOut)
        assertFalse(result.ok)
        assertFalse(result.isRoot)
        assertTrue(child.killed)
        assertEquals(1, starts)
    }

    @Test fun initNamespaceAndContextArePreservedOnEverySpawnAttempt() {
        val calls = mutableListOf<List<String>>()
        val shell = RootShell(100, candidates) { arguments ->
            calls += arguments
            if (arguments.first() == candidates.first()) throw IOException("not found")
            Child()
        }

        assertTrue(shell.runAsInit("id").ok)
        assertEquals(candidates.take(2).map {
            listOf(it, "-M", "-Z", "u:r:init:s0", "-c", "id")
        }, calls)
    }

    @Test fun allSpawnFailuresReportTheirPathsAndReasons() {
        val shell = RootShell(100, candidates) { throw IOException("error=13, Permission denied") }

        val result = shell.run("private command")
        assertFalse(result.started)
        assertEquals(127, result.exitCode)
        for (candidate in candidates) assertTrue(result.output.contains("$candidate: error=13"))
        assertFalse(result.output.contains("private command"))
    }

    @Test fun aSuccessfulPathIsReusedByTheSupervisorAndOrdinaryCommands() {
        val calls = mutableListOf<String>()
        val shell = RootShell(100, candidates) { arguments ->
            calls += arguments.first()
            if (arguments.first() == candidates.first()) throw IOException("not found")
            Child()
        }

        shell.start("supervisor")
        assertTrue(shell.checkRoot().isRoot)
        assertEquals(listOf(candidates[0], candidates[1], candidates[1]), calls)
    }

    @Test fun aPreviouslyWorkingPathCanBeReplacedAfterItsSpawnFails() {
        val calls = mutableListOf<String>()
        var available = candidates[1]
        val shell = RootShell(100, candidates) { arguments ->
            calls += arguments.first()
            if (arguments.first() != available) throw IOException("not found")
            Child()
        }

        assertTrue(shell.isRoot())
        calls.clear()
        available = candidates[0]
        assertTrue(shell.isRoot())
        assertEquals(listOf(candidates[1], candidates[0]), calls)
    }

    @Test fun successfulExecutionWithTheAppUidIsNotRoot() {
        val shell = RootShell(100, candidates) { Child(output = "uid=10017(u0_a17) gid=10017(u0_a17)") }

        val result = shell.checkRoot()
        assertTrue(result.ok)
        assertFalse(result.isRoot)
    }

    @Test fun rootIdentityRequiresUidZeroAndASuccessfulExit() {
        assertTrue(RootShell.Result(0, "uid=0 gid=0").isRoot)
        assertTrue(RootShell.Result(0, "notice\nuid=0(root) gid=0(root)").isRoot)
        assertFalse(RootShell.Result(0, "uid=01(root) gid=0").isRoot)
        assertFalse(RootShell.Result(1, "uid=0(root) gid=0").isRoot)
        assertFalse(RootShell.Result(0, "error: expected uid=0(root)").isRoot)
    }
}
