package quasar.rubcut.openio.data.audio

import android.content.Context
import android.media.AudioManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import quasar.rubcut.openio.data.root.RootShell
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Installs and controls the reviewed build-921 HAL proxy.
 *
 * The proxy owns the one stock physical read inside the HAL and publishes a
 * separate Android input. Android still performs RECORD_AUDIO/AppOps checks;
 * this class only controls the root-side route and its fail-closed lease.
 */
class RootMicrophoneBridge(private val context: Context) : MicrophonePassthrough.Backend {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val shell = RootShell()
    private val settings = context.getSharedPreferences("quasar_settings", Context.MODE_PRIVATE)
    private val hardwareMute = HardwareMicrophoneMute(object : HardwareMicrophoneMute.Device {
        override fun muted(): Boolean? = systemMuted()
        override fun setMuted(muted: Boolean) { audio.isMicrophoneMute = muted }
    }, object : HardwareMicrophoneMute.Ownership {
        override fun owned(): Boolean = settings.getBoolean("mic_passthrough_mute_owned", false)
        override fun saveOwned(owned: Boolean): Boolean =
            settings.edit().putBoolean("mic_passthrough_mute_owned", owned).commit()
    })

    private val operationLock = Any()
    // Applied also means cleanup is owed; only a validated route may capture.
    @Volatile private var stageApplied = false
    private class Route(val generation: String, val halPid: Int) {
        @Volatile var healthy = false
        @Volatile var invalid = false

        fun invalidate() {
            invalid = true
            healthy = false
        }
    }
    @Volatile private var route: Route? = null
    @Volatile private var detail = ""
    private var leaseProcess: java.lang.Process? = null
    private var heartbeatThread: Thread? = null
    @Volatile private var heartbeatRunning = false
    @Volatile private var heartbeatGeneration = 0L

    override fun systemMuted(): Boolean? = runCatching { audio.isMicrophoneMute }.getOrNull()

    /** The route remains active while muted; the source lease is the data gate. */
    override fun running(): Boolean = stageApplied && route?.let { it.healthy && !it.invalid } == true

    override fun mirrorHardwareMute(muted: Boolean?): MicrophonePassthrough.Result = hardwareMute.apply(muted)

    override fun hardwareMute(muted: Boolean?): MicrophonePassthrough.Result {
        val muteResult = mirrorHardwareMute(muted)
        // Close Android's global gate before doing root IPC to revoke the lease.
        val leaseResult = if (muted != false) {
            synchronized(operationLock) { stopLeaseLocked() }
        } else {
            MicrophonePassthrough.Result(true)
        }
        return when {
            !muteResult.ok -> muteResult
            !leaseResult.ok -> leaseResult
            else -> MicrophonePassthrough.Result(true)
        }
    }

    override fun start(muted: Boolean): MicrophonePassthrough.Result = synchronized(operationLock) {
        if (!stageApplied) {
            val readiness = checkReadinessLocked()
            if (!readiness.ok) {
                stageApplied = false
                return@synchronized readiness
            }
            val prepared = prepareStageLocked()
            if (!prepared.ok) {
                stageApplied = false
                return@synchronized prepared
            }
            if (!stageApplied) {
                val applied = runBundleControllerLocked("apply", 120_000L)
                if (!applied.ok) {
                    stageApplied = false
                    route = null
                    detail = "Не удалось подключить вход микрофона: ${applied.output.takeLast(500)}"
                    Log.w("OpenIOMicrophone", "Audio route apply failed (exit=${applied.exitCode}, timeout=${applied.timedOut}): ${applied.output.takeLast(2000)}")
                    return@synchronized result(false, detail)
                }
                stageApplied = true
            }
            val verified = inspectRouteLocked()
                ?: return@synchronized invalidRouteLocked("Не подтверждён подключённый аудиомаршрут")
            route = verified
            startHeartbeatLocked(verified)
        }
        updateLeaseLocked(muted)
    }

    override fun setMuted(muted: Boolean): MicrophonePassthrough.Result = synchronized(operationLock) {
        if (!stageApplied) return@synchronized result(false, "Системный вход микрофона не подключён")
        updateLeaseLocked(muted)
    }

    override fun stop(): MicrophonePassthrough.Result = synchronized(operationLock) {
        route?.invalidate()
        val lease = stopLeaseLocked()
        if (!stageApplied) {
            stopHeartbeatLocked()
            return@synchronized stopUnappliedStageLocked(lease)
        }
        stopHeartbeatLocked()
        val rollback = runBundleControllerLocked("rollback", 120_000L)
        if (!rollback.ok) {
            detail = rollback.output.takeLast(800)
            stageApplied = true
            return@synchronized result(false, "Не удалось восстановить штатный аудиомаршрут: $detail")
        }
        stageApplied = false
        route = null
        val archived = archiveRestoredStageLocked()
        if (!archived.ok) return@synchronized archived
        if (!lease.ok) return@synchronized lease
        MicrophonePassthrough.Result(true)
    }

    /** Retire a stage this process did not apply, recovering stock without an unprepared rollback. */
    private fun stopUnappliedStageLocked(lease: MicrophonePassthrough.Result): MicrophonePassthrough.Result {
        return when (stageStateLocked()) {
            "absent" -> lease
            "unapplied" -> retireStageLocked(archiveUnappliedStageLocked(), lease)
            "restored" -> retireStageLocked(archiveRestoredStageLocked(), lease)
            "active", "accepted", "stopping", "starting", "rolling-back", "rollback-failed", "prepared" -> {
                val bundle = try {
                    materializeBundleLocked()
                } catch (error: Exception) {
                    return result(false, "Не удалось подготовить восстановление: ${error.message}")
                }
                val restored = restoreStaleStageLocked(bundle)
                if (!restored.ok) {
                    stageApplied = false
                    return restored
                }
                val archived = archiveRestoredStageLocked()
                stageApplied = false
                route = null
                retireStageLocked(archived, lease)
            }
            else -> lease
        }
    }

    private fun retireStageLocked(
        archived: MicrophonePassthrough.Result,
        lease: MicrophonePassthrough.Result,
    ): MicrophonePassthrough.Result = when {
        !archived.ok -> archived
        !lease.ok -> lease
        else -> archived
    }

    /** Run the current bundled controller; a stale stage's own script is never trusted for recovery. */
    private fun runBundleControllerLocked(command: String, timeoutMs: Long): RootShell.Result {
        val bundle = try {
            materializeBundleLocked()
        } catch (error: Exception) {
            return RootShell.Result(
                exitCode = 1,
                output = "Не удалось подготовить контроллер: ${error.message}",
                timedOut = false,
                started = false,
            )
        }
        return runControllerLocked(bundle, command, timeoutMs)
    }

    private fun runControllerLocked(bundle: File, command: String, timeoutMs: Long): RootShell.Result =
        shell.runAsInit(
            "exec /system/bin/sh ${q(File(bundle, "control.sh").absolutePath)} $command",
            timeoutMs,
        )

    /** Check restart prerequisites before any stage recovery, archive or install. */
    private fun checkReadinessLocked(): MicrophonePassthrough.Result {
        val executable = try {
            val script = File(context.cacheDir, "prepare-audioserver.sh")
            val bytes = context.assets.open("root/prepare-audioserver.sh").use { it.readBytes() }
            val staged = File(context.cacheDir, "prepare-audioserver.sh.new")
            staged.writeBytes(bytes)
            check(staged.renameTo(script))
            shell.runAsInit("exec /system/bin/sh ${q(script.absolutePath)}", 20_000L)
        } catch (error: Exception) {
            stageApplied = false
            return result(false, "Не удалось подготовить запуск аудиослужбы: ${error.message}")
        }
        if (!executable.ok) {
            stageApplied = false
            return result(false, "Не удалось восстановить запуск аудиослужбы: ${executable.output.takeLast(500)}")
        }
        val bundle = try {
            materializeBundleLocked()
        } catch (error: Exception) {
            stageApplied = false
            Log.w("OpenIOMicrophone", "Could not prepare audio readiness controller", error)
            return result(false, "Не удалось проверить готовность штатных аудиослужб")
        }
        val initial = readinessLocked(bundle)
        if (initial.ok) return MicrophonePassthrough.Result(true)
        val state = stageStateLocked()
        if (state !in RECOVERABLE_STATES) {
            stageApplied = false
            return initial
        }
        Log.w("OpenIOMicrophone", "Readiness failed with stale stage state=$state; reconciling")
        val restored = restoreStaleStageLocked(bundle)
        if (!restored.ok) {
            stageApplied = false
            return restored
        }
        val retried = readinessLocked(bundle)
        if (!retried.ok) stageApplied = false
        return retried
    }

    private fun readinessLocked(bundle: File): MicrophonePassthrough.Result {
        val readiness = runControllerLocked(bundle, "readiness", 20_000L)
        if (readiness.ok) return MicrophonePassthrough.Result(true)
        Log.w("OpenIOMicrophone", "Audio readiness failed (exit=${readiness.exitCode}, timeout=${readiness.timedOut}): ${readiness.output.takeLast(2000)}")
        detail = "Перед включением микрофона нужен безопасный запуск штатных аудиослужб"
        return result(false, detail)
    }

    /**
     * Reconcile a stale journal without trusting its old controller. A healthy
     * stock stack is only relabelled restored (no audio restart); otherwise the
     * current controller performs a fully prepared stock rollback.
     */
    private fun restoreStaleStageLocked(bundle: File): MicrophonePassthrough.Result {
        val recovered = runControllerLocked(bundle, "recover-stock", 25_000L)
        if (recovered.ok) return MicrophonePassthrough.Result(true)
        val rollback = runControllerLocked(bundle, "rollback", 120_000L)
        if (!rollback.ok) {
            detail = rollback.output.takeLast(800)
            return result(false, "Предыдущий аудиомаршрут не удалось безопасно восстановить: $detail")
        }
        return MicrophonePassthrough.Result(true)
    }

    /** Create a fresh single-use stage, or adopt a validated still-active own stage. */
    private fun prepareStageLocked(): MicrophonePassthrough.Result {
        when (val state = stageStateLocked()) {
            "absent" -> {
                val installed = installStageLocked()
                if (!installed.ok) return installed
            }
            "active" -> {
                val live = inspectRouteLocked()
                if (live != null) {
                    stageApplied = true
                    return MicrophonePassthrough.Result(true)
                }
                Log.w("OpenIOMicrophone", "Disk phase=active did not validate as a live route; reconciling")
                return reconcileStaleStageLocked()
            }
            "restored" -> {
                val archived = archiveRestoredStageLocked()
                if (!archived.ok) return archived
                val installed = installStageLocked()
                if (!installed.ok) return installed
            }
            "unapplied" -> {
                val archived = archiveUnappliedStageLocked()
                if (!archived.ok) return archived
                val installed = installStageLocked()
                if (!installed.ok) return installed
            }
            "stopping", "starting", "rolling-back", "rollback-failed", "accepted", "prepared" ->
                return reconcileStaleStageLocked()
            "error" -> return result(false, "Не удалось проверить каталог аудиомаршрута")
            else -> return result(false, "Неизвестное состояние аудиомаршрута: $state")
        }
        return MicrophonePassthrough.Result(true)
    }

    private fun reconcileStaleStageLocked(): MicrophonePassthrough.Result {
        val bundle = try {
            materializeBundleLocked()
        } catch (error: Exception) {
            stageApplied = false
            return result(false, "Не удалось подготовить восстановление: ${error.message}")
        }
        val restored = restoreStaleStageLocked(bundle)
        if (!restored.ok) {
            stageApplied = false
            return restored
        }
        val archived = archiveRestoredStageLocked()
        if (!archived.ok) {
            stageApplied = false
            return archived
        }
        val installed = installStageLocked()
        if (!installed.ok) {
            stageApplied = false
            return installed
        }
        stageApplied = false
        return MicrophonePassthrough.Result(true)
    }

    private fun stageStateLocked(): String {
        val result = shell.run(
            "if [ ! -e ${q(STAGE)} ] && [ ! -L ${q(STAGE)} ]; then echo absent; " +
                "elif [ -L ${q(STAGE)} ] || [ ! -d ${q(STAGE)} ]; then echo error; " +
                "elif [ -f ${q(STAGE)}/phase ] && [ ! -L ${q(STAGE)}/phase ]; then cat ${q(STAGE)}/phase; " +
                "elif [ ! -e ${q(STAGE)}/phase ] && [ ! -L ${q(STAGE)}/phase ] && " +
                "[ ! -e ${q(STAGE)}/trial.lock ] && [ ! -L ${q(STAGE)}/trial.lock ] && " +
                "[ ! -L ${q(STAGE)}/source.lease ] && " +
                "{ [ ! -e ${q(STAGE)}/source.lease ] || [ -f ${q(STAGE)}/source.lease ]; }; " +
                "then echo unapplied; else echo error; fi",
            4_000L,
        )
        if (!result.ok) return "error"
        return result.output.trim().lineSequence().lastOrNull()?.trim().orEmpty()
            .ifBlank { "error" }
    }

    private fun installStageLocked(): MicrophonePassthrough.Result {
        val bundle = try {
            materializeBundleLocked()
        } catch (error: Exception) {
            return result(false, "Не удалось подготовить файлы аудиомаршрута: ${error.message}")
        }
        val incoming = "/data/local/tmp/openio-mic-stage-${Process.myPid()}-${SystemClock.elapsedRealtime()}"
        val names = BUNDLE_FILES.joinToString(" ")
        val command = buildString {
            append("set -eu; ")
            append("test ! -e ${q(STAGE)} && test ! -L ${q(STAGE)}; ")
            append("test ! -e ${q(incoming)} && test ! -L ${q(incoming)}; ")
            append("mkdir ${q(incoming)}; ")
            append("for name in $names; do ")
            append("test -f ${q(bundle.absolutePath)}/\$name && test ! -L ${q(bundle.absolutePath)}/\$name; ")
            append("cp ${q(bundle.absolutePath)}/\$name ${q(incoming)}/\$name; done; ")
            append("cd ${q(incoming)}; sha256sum -c staged.sha256; ")
            append("mkdir ${q(STAGE)}; chmod 0755 ${q(STAGE)}; ")
            append("for name in $names; do cp ${q(incoming)}/\$name ${q(STAGE)}/\$name; " +
                "chown 0:0 ${q(STAGE)}/\$name; chmod 0644 ${q(STAGE)}/\$name; done; ")
            append("chmod 0755 ${q(STAGE)}/source-lease; ")
            append("cd ${q(STAGE)}; sha256sum -c staged.sha256; ")
            append("test ! -e source.lease && test ! -L source.lease; ")
            append("exec /system/bin/sh control.sh check")
        }
        val installed = shell.run(command, 35_000L)
        if (!installed.ok) {
            detail = installed.output.takeLast(800)
            return result(false, "Не удалось установить безопасный аудиомаршрут: $detail")
        }
        return MicrophonePassthrough.Result(true)
    }

    private fun materializeBundleLocked(): File {
        val directory = File(context.filesDir, "microphone-bundle")
        check(directory.exists() || directory.mkdirs()) { "bundle directory unavailable" }
        for (name in BUNDLE_FILES) {
            val target = File(directory, name)
            val temporary = File(directory, ".$name.tmp")
            context.assets.open("microphone/$name").use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output) }
            }
            if (target.exists() && !target.delete()) check(false) { "cannot replace $name" }
            check(temporary.renameTo(target)) { "cannot publish $name" }
        }
        return directory
    }

    private fun archiveRestoredStageLocked(): MicrophonePassthrough.Result {
        val destination = "/data/vendor/openio-mic-restored-openio-${Process.myPid()}-${SystemClock.elapsedRealtime()}"
        val command = """
            set -eu
            test -d ${q(STAGE)}
            test ! -L ${q(STAGE)}
            test -f ${q(STAGE)}/phase
            test ! -L ${q(STAGE)}/phase
            phase=${'$'}(cat ${q(STAGE)}/phase)
            case "${'$'}phase" in restored|prepared) : ;; *) exit 1 ;; esac
            test ! -L ${q(STAGE)}/source.lease
            if [ -e ${q(STAGE)}/source.lease ]; then
                test -f ${q(STAGE)}/source.lease
            fi
            test ! -e ${q(destination)}
            test ! -L ${q(destination)}
            mv ${q(STAGE)} ${q(destination)}
        """.trimIndent()
        val archived = shell.runAsInit(command, 10_000L)
        if (!archived.ok) {
            detail = archived.output.takeLast(800)
            return result(false, "Не удалось архивировать восстановленный маршрут: $detail")
        }
        return MicrophonePassthrough.Result(true)
    }

    private fun archiveUnappliedStageLocked(): MicrophonePassthrough.Result {
        val destination = "/data/vendor/openio-mic-unapplied-${Process.myPid()}-${SystemClock.elapsedRealtime()}"
        val command = """
            set -eu
            test -d ${q(STAGE)}
            test ! -L ${q(STAGE)}
            test ! -e ${q(STAGE)}/phase
            test ! -L ${q(STAGE)}/phase
            test ! -e ${q(STAGE)}/trial.lock
            test ! -L ${q(STAGE)}/trial.lock
            test ! -L ${q(STAGE)}/source.lease
            if [ -e ${q(STAGE)}/source.lease ]; then
                test -f ${q(STAGE)}/source.lease
            fi
            test ! -e ${q(destination)}
            test ! -L ${q(destination)}
            cd ${q(STAGE)}
            /system/bin/sh control.sh check
            mv ${q(STAGE)} ${q(destination)}
        """.trimIndent()
        val archived = shell.runAsInit(command, 10_000L)
        if (!archived.ok) {
            detail = archived.output.takeLast(800)
            return result(false, "Не удалось безопасно убрать неактивный stage: $detail")
        }
        return MicrophonePassthrough.Result(true)
    }

    private fun routeValidationScript(expected: Route? = null): String = """
        set -eu
        stage=${q(STAGE)}
        expected_generation=${q(expected?.generation.orEmpty())}
        expected_hal=${expected?.halPid ?: 0}
        $ROUTE_VALIDATION
    """.trimIndent()

    private fun inspectRouteLocked(): Route? {
        val inspection = shell.runAsInit(
            routeValidationScript() + "\nvalidate_route && printf '%s %s\\n' \"\${route_generation}\" \"\${route_hal}\"",
            ROUTE_CHECK_MS,
        )
        if (!inspection.ok) {
            detail = inspection.output.takeLast(800)
            return null
        }
        val fields = inspection.output.trim().split(' ')
        if (fields.size != 2 || !Regex("[0-9a-f]{32}").matches(fields[0])) return null
        val pid = fields[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return Route(fields[0], pid)
    }

    private fun validateRouteLocked(expected: Route): Boolean {
        if (expected.invalid || route !== expected || !stageApplied) return false
        val checked = shell.runAsInit(routeValidationScript(expected) + "\nvalidate_route", ROUTE_CHECK_MS)
        if (!checked.ok) detail = checked.output.takeLast(800)
        return checked.ok && !expected.invalid
    }

    private fun invalidRouteLocked(message: String): MicrophonePassthrough.Result {
        route?.invalidate()
        val stopped = stopLeaseLocked()
        return result(false, if (stopped.ok) message else "$message: ${stopped.message}")
    }

    private fun confirmRouteLocked(expected: Route): MicrophonePassthrough.Result {
        if (!validateRouteLocked(expected)) return invalidRouteLocked("Аудиомаршрут микрофона больше не активен")
        expected.healthy = true
        // The heartbeat can revoke health without waiting for operationLock.
        if (expected.invalid) return invalidRouteLocked("Аудиомаршрут микрофона потерян")
        return MicrophonePassthrough.Result(true)
    }

    private fun updateLeaseLocked(muted: Boolean): MicrophonePassthrough.Result {
        val expected = route ?: return invalidRouteLocked("Аудиомаршрут микрофона не проверен")
        if (!validateRouteLocked(expected)) return invalidRouteLocked("Аудиомаршрут микрофона больше не активен")
        if (!muted) return startLeaseLocked(expected)
        val stopped = stopLeaseLocked()
        if (!stopped.ok) {
            expected.invalidate()
            return stopped
        }
        // A muted route is healthy with no source lease; never open its gate.
        return confirmRouteLocked(expected)
    }

    private fun startLeaseLocked(expected: Route): MicrophonePassthrough.Result {
        val existing = leaseProcess
        if (existing?.isAlive == true && leaseCurrentLocked(expected.halPid)) {
            return confirmRouteLocked(expected)
        }
        val stopped = stopLeaseLocked()
        if (!stopped.ok) {
            expected.invalidate()
            return stopped
        }
        // Revocation may block: validate again before granting to the pinned HAL.
        if (!validateRouteLocked(expected)) return invalidRouteLocked("Аудиомаршрут изменился перед выдачей микрофона")
        val hal = expected.halPid
        val owner = Process.myPid()
        val loop = """
            set -u
            owner=$owner
            hal=$hal
            stop_marker=${q(leaseStopMarker())}
            pid_file=${q(leaseSupervisorPidFile())}
            writer=
            umask 077
            printf '%s\n' "${'$'}${'$'}" > "${'$'}pid_file"
            cleanup() {
                if [ -n "${'$'}{writer:-}" ]; then
                    kill "${'$'}writer" 2>/dev/null || true
                    wait "${'$'}writer" 2>/dev/null || true
                fi
                rm -f "${'$'}pid_file"
            }
            trap 'exit 143' TERM INT HUP
            trap cleanup EXIT
            while [ -d /proc/${'$'}owner ] && [ ! -e "${'$'}stop_marker" ]; do
                ${q(STAGE)}/source-lease serve --pid "${'$'}hal" --seconds 90 >/dev/null 2>&1 &
                writer=${'$'}!
                status=0
                while kill -0 "${'$'}writer" 2>/dev/null; do
                    if [ ! -d /proc/${'$'}owner ] || [ -e "${'$'}stop_marker" ]; then
                        kill "${'$'}writer" 2>/dev/null || true
                        break
                    fi
                    sleep 1
                done
                wait "${'$'}writer" || status=${'$'}?
                writer=
                [ ! -d /proc/${'$'}owner ] && exit 0
                [ ! -e "${'$'}stop_marker" ] || exit 0
                [ "${'$'}status" = 0 ] || exit "${'$'}status"
            done
        """.trimIndent()
        val process: java.lang.Process = try {
            shell.start("exec /system/bin/sh -c ${q(loop)}")
        } catch (error: Exception) {
            return invalidRouteLocked("Не удалось запустить выдачу микрофона: ${error.message}")
        }
        leaseProcess = process
        Thread({
            runCatching {
                process.inputStream.bufferedReader().useLines { lines -> lines.forEach { } }
            }
        }, "openio-microphone-lease-output").apply {
            isDaemon = true
            start()
        }
        Thread({
            runCatching { process.waitFor() }
            synchronized(operationLock) {
                if (leaseProcess === process) leaseProcess = null
            }
        }, "openio-microphone-lease-monitor").apply {
            isDaemon = true
            start()
        }
        val ready = shell.run(
            "attempt=0; while [ \"${'$'}attempt\" -lt 35 ]; do " +
                "info=\$(${q(STAGE)}/source-lease inspect 2>/dev/null) || exit 1; " +
                "case \"${'$'}info\" in *\" pid=$hal \"*\" time_window=current \"*) exit 0;; esac; " +
                "attempt=${'$'}((attempt + 1)); sleep 0.1; done; exit 1",
            5_000L,
        )
        return if (ready.ok) confirmRouteLocked(expected)
        else invalidRouteLocked("Источник микрофона не получил действующую lease: ${ready.output.takeLast(200)}")
    }

    private fun leaseCurrentLocked(expectedHalPid: Int): Boolean {
        val inspection = shell.run("${q(STAGE)}/source-lease inspect", 3_000L)
        return inspection.ok && inspection.output.contains(" pid=$expectedHalPid ") &&
            inspection.output.contains(" time_window=current ")
    }

    private fun leaseFilePresentLocked(): Boolean = shell.run(
        "test -f ${q(STAGE)}/source.lease && test ! -L ${q(STAGE)}/source.lease",
        2_000L,
    ).ok

    private fun stopLeaseLocked(): MicrophonePassthrough.Result {
        val marker = leaseStopMarker()
        val pidFile = leaseSupervisorPidFile()
        val supervisor = shell.run(
            "set -eu; test ! -L ${q(marker)}; test ! -L ${q(pidFile)}; " +
                ": > ${q(marker)}; sleep 0.2; attempt=0; " +
                "while [ -e ${q(pidFile)} ] && [ \"${'$'}attempt\" -lt 25 ]; do " +
                "sleep 0.1; attempt=${'$'}((attempt + 1)); done; " +
                "[ ! -e ${q(pidFile)} ] || exit 1; rm -f ${q(marker)}",
            4_000L,
        )
        val process = leaseProcess
        leaseProcess = null
        if (process != null) {
            runCatching { process.destroy() }
            runCatching { process.waitFor(2, TimeUnit.SECONDS) }
            if (process.isAlive) {
                runCatching { process.destroyForcibly() }
                runCatching { process.waitFor(1, TimeUnit.SECONDS) }
            }
        }
        if (!stageExistsLocked() || !leaseFilePresentLocked()) {
            return if (supervisor.ok) MicrophonePassthrough.Result(true)
            else result(false, "Не удалось остановить обновление lease: ${supervisor.output.takeLast(200)}")
        }
        val text = shell.run("${q(STAGE)}/source-lease inspect", 3_000L).output
        val match = Regex("pid=(\\d+).*generation=(\\d+)").find(text)
        if (match == null) {
            // An expired or malformed lease is already fail-closed in the HAL.
            return if (!leaseFilePresentLocked() && supervisor.ok) MicrophonePassthrough.Result(true)
            else result(false, "Не удалось отозвать lease микрофона")
        }
        val revoke = shell.run(
            "${q(STAGE)}/source-lease revoke --pid ${match.groupValues[1]} --generation ${match.groupValues[2]}",
            5_000L,
        )
        return if ((revoke.ok || !leaseFilePresentLocked()) && supervisor.ok) MicrophonePassthrough.Result(true)
        else result(false, "Не удалось закрыть lease микрофона: ${revoke.output.takeLast(300)}")
    }

    private fun stageExistsLocked(): Boolean = shell.run(
        "test -d ${q(STAGE)} && test ! -L ${q(STAGE)}",
        2_000L,
    ).ok

    private fun startHeartbeatLocked(expected: Route) {
        if (heartbeatRunning) return
        val generation = heartbeatGeneration + 1
        heartbeatGeneration = generation
        heartbeatRunning = true
        heartbeatThread = Thread({
            while (heartbeatRunning && stageApplied && heartbeatGeneration == generation) {
                try {
                    Thread.sleep(CONTROLLER_HEARTBEAT_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
                if (!heartbeatRunning || !stageApplied || heartbeatGeneration != generation) break
                val heartbeat = shell.runAsInit(
                    routeValidationScript(expected) + "\nvalidate_route && " +
                        "/system/bin/sh ${q(STAGE)}/control.sh heartbeat && validate_route",
                    25_000L,
                )
                if (!heartbeat.ok) {
                    // An intentional stop can interrupt the command. It is not a
                    // failure of a subsequent route or a reason to roll it back.
                    if (!heartbeatRunning || heartbeatGeneration != generation || route !== expected) break
                    expected.invalidate()
                    synchronized(operationLock) {
                        if (stageApplied && heartbeatGeneration == generation && route === expected) {
                            detail = heartbeat.output.takeLast(800)
                            stopLeaseLocked()
                            stopHeartbeatLocked()
                            val rollback = runBundleControllerLocked("rollback", 120_000L)
                            stageApplied = !rollback.ok
                            if (rollback.ok) route = null
                            if (!rollback.ok) detail = rollback.output.takeLast(800)
                        }
                    }
                    break
                }
            }
        }, "openio-microphone-controller-heartbeat").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopHeartbeatLocked() {
        heartbeatGeneration++
        heartbeatRunning = false
        heartbeatThread?.takeUnless { it === Thread.currentThread() }?.interrupt()
        heartbeatThread = null
    }

    private fun result(ok: Boolean, message: String) = MicrophonePassthrough.Result(ok, message)

    private fun q(value: String): String = RootShell.shellQuote(value)

    private fun leaseStopMarker(): String = "/data/vendor/openio-mic-lease-stop-${Process.myPid()}"

    private fun leaseSupervisorPidFile(): String = "/data/vendor/openio-mic-lease-supervisor-${Process.myPid()}"

    companion object {
        private const val STAGE = "/data/vendor/openio-mic-trial"
        private const val CONTROLLER_HEARTBEAT_MS = 1_000L
        private const val ROUTE_CHECK_MS = 15_000L
        private val RECOVERABLE_STATES = setOf(
            "active", "accepted", "stopping", "starting", "rolling-back",
            "rollback-failed", "prepared", "restored",
        )
        // Run in init's mount namespace. Identity checks bracket the bind/PID
        // inspection so a restored or replaced generation cannot pass as live.
        private val ROUTE_VALIDATION = """
            bounded() { timeout -s KILL "${'$'}@"; }
            live_generation() {
                [ -d "${'$'}stage" ] && [ ! -L "${'$'}stage" ] || return 1
                state=${'$'}(bounded 2 cat "${'$'}stage/phase") || return 1
                [ "${'$'}state" = active ] || return 1
                token=${'$'}(bounded 2 cat "${'$'}stage/trial.lock/generation") || return 1
                [ "${'$'}token" = "${'$'}1" ] || return 1
                token=${'$'}(bounded 2 cat "${'$'}stage/token") || return 1
                [ "${'$'}token" = "${'$'}1" ] || return 1
                [ ! -e "${'$'}stage/cancel.${'$'}1" ] && [ ! -L "${'$'}stage/cancel.${'$'}1" ]
            }
            own_bind() {
                [ -f "${'$'}2" ] && [ ! -L "${'$'}2" ] || return 1
                bounded 2 awk -v target="${'$'}1" '
                    ${'$'}5 == target { found++; if (${'$'}6 !~ /(^|,)ro(,|${'$'})/ || ${'$'}6 ~ /(^|,)rw(,|${'$'})/) bad=1 }
                    END { if (found == 1 && bad == 0) exit 0; exit 1 }' /proc/1/mountinfo || return 1
                target_inode=${'$'}(bounded 2 stat -c '%d:%i' "${'$'}1") || return 1
                source_inode=${'$'}(bounded 2 stat -c '%d:%i' "${'$'}2") || return 1
                [ "${'$'}target_inode" = "${'$'}source_inode" ]
            }
            validate_route() {
                [ "${'$'}(bounded 2 id -u)" = 0 ] || return 1
                route_generation=${'$'}(bounded 2 cat "${'$'}stage/trial.lock/generation") || return 1
                case "${'$'}route_generation" in ''|*[!0-9a-f]*) return 1;; esac
                [ "${'$'}{#route_generation}" = 32 ] || return 1
                [ -z "${'$'}expected_generation" ] || [ "${'$'}route_generation" = "${'$'}expected_generation" ] || return 1
                live_generation "${'$'}route_generation" || return 1
                route_hal=${'$'}(bounded 2 pidof android.hardware.audio@2.0-service) || return 1
                case "${'$'}route_hal" in ''|0|*[!0-9]*) return 1;; esac
                [ "${'$'}expected_hal" = 0 ] || [ "${'$'}route_hal" = "${'$'}expected_hal" ] || return 1
                domain=${'$'}(bounded 2 tr -d '\000' < "/proc/${'$'}route_hal/attr/current") || return 1
                [ "${'$'}domain" = u:r:hal_audio_default:s0 ] || return 1
                route_audio_server=${'$'}(bounded 2 pidof audioserver) || return 1
                case "${'$'}route_audio_server" in ''|0|*[!0-9]*) return 1;; esac
                domain=${'$'}(bounded 2 tr -d '\000' < "/proc/${'$'}route_audio_server/attr/current") || return 1
                [ "${'$'}domain" = u:r:audioserver:s0 ] || return 1
                own_bind /vendor/lib/hw/audio.primary.amlogic.so "${'$'}stage/audio.primary.proxy.so" || return 1
                own_bind /vendor/etc/audio_policy_configuration.xml "${'$'}stage/audio_policy_configuration.proxy.xml" || return 1
                effect=${'$'}(bounded 2 cat "${'$'}stage/effect-proxy") || return 1
                case "${'$'}effect" in
                    1) own_bind /vendor/lib/soundfx/libyandexvqe.so "${'$'}stage/libyandexvqe.proxy.so" || return 1;;
                    0) ;;
                    *) return 1;;
                esac
                current_hal=${'$'}(bounded 2 pidof android.hardware.audio@2.0-service) || return 1
                [ "${'$'}current_hal" = "${'$'}route_hal" ] || return 1
                current_audio_server=${'$'}(bounded 2 pidof audioserver) || return 1
                [ "${'$'}current_audio_server" = "${'$'}route_audio_server" ] || return 1
                live_generation "${'$'}route_generation"
            }
        """.trimIndent()
        private val BUNDLE_FILES = listOf(
            "audio.primary.proxy.so",
            "audio.primary.stock.so",
            "libyandexvqe.proxy.so",
            "libyandexvqe.stock.so",
            "audio_policy_configuration.proxy.xml",
            "control.sh",
            "effect-proxy",
            "effect.identity",
            "source-lease",
            "stock-targets.sha256",
            "bundle.json",
            "staged.sha256",
        )

        fun create(context: Context): MicrophonePassthrough {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("quasar_settings", Context.MODE_PRIVATE)
            return MicrophonePassthrough(object : MicrophonePassthrough.Preferences {
                override fun enabled(): Boolean = prefs.getBoolean("mic_passthrough", true)
                override fun saveEnabled(enabled: Boolean): Boolean =
                    prefs.edit().putBoolean("mic_passthrough", enabled).commit()
            }, RootMicrophoneBridge(app))
        }
    }
}
