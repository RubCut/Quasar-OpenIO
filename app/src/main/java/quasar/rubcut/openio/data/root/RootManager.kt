package quasar.rubcut.openio.data.root

import android.content.Context
import android.util.Log
import java.io.File
import java.security.MessageDigest
import java.util.UUID

class RootManager(
    private val context: Context,
    private val shell: RootShell = RootShell(),
) {
    data class SdkState(
        val running: Boolean,
        val pids: List<Int>,
        val stopped: Boolean,
    ) {
        val pid: Int? get() = pids.firstOrNull()
    }

    data class ActionResult(
        val ok: Boolean,
        val message: String,
        val pids: List<Int> = emptyList(),
    )

    data class SdkDisplayState(
        val running: Boolean,
        val pids: List<Int>,
        val stopped: Boolean,
        val suppressed: Boolean,
        val guardRunning: Boolean,
        val message: String,
    )

    private val displayStateDir get() = File(context.cacheDir, "sdk-display")
    private val displayLossMarker get() = File(context.cacheDir, "sdk-display-lost")

    fun hasSdkDisplayLoss(): Boolean = displayLossMarker.isFile

    fun displayLossReason(): String? = runCatching {
        displayLossMarker.takeIf { it.isFile }?.readText()?.trim()?.take(512)
    }.getOrNull()

    /** Call only from an explicit request for controller=openio, never on restart. */
    fun clearSdkDisplayLoss(): Boolean = !displayLossMarker.exists() || displayLossMarker.delete()

    /** Suppresses both LED writers and resumes Binder. Never sends SIGSTOP. */
    fun acquireSdkDisplay(ownerPid: Int): ActionResult {
        if (hasSdkDisplayLoss()) {
            return ActionResult(false, "display ownership was lost: ${displayLossReason()}", shell.sdkPids())
        }
        if (ownerPid != android.os.Process.myPid()) {
            return ActionResult(false, "display owner must be this OpenIO process", shell.sdkPids())
        }
        return displayHelperAction("acquire", " $ownerPid")
    }

    /** Caller must drain/close OpenIO's framebuffer writer before calling this. */
    fun releaseSdkDisplay(): ActionResult = displayHelperAction("release")

    /** Physical STOP and renderer suppression are deliberately separate states. */
    fun sdkDisplayState(): SdkDisplayState {
        val sdk = sdkState()
        val helper = File(context.cacheDir, "sdk-display-guard")
        if (!helper.isFile) {
            return SdkDisplayState(sdk.running, sdk.pids, sdk.stopped, false, false, "display helper not installed")
        }
        val result = shell.run(
            "${RootShell.shellQuote(helper.absolutePath)} status ${RootShell.shellQuote(displayStateDir.absolutePath)}",
        )
        val tokens = result.output.lineSequence()
            .firstOrNull { it.startsWith("SUPPRESSED ") || it.startsWith("RELEASED ") }
            ?.split(Regex("\\s+")) ?: emptyList()
        val guarded = result.ok && "guard=1" in tokens
        val helperPid = tokens.firstOrNull { it.startsWith("pid=") }?.removePrefix("pid=")?.toIntOrNull()
        val suppressed = guarded && tokens.firstOrNull() == "SUPPRESSED" &&
            "owner=${android.os.Process.myPid()}" in tokens &&
            sdk.pids == listOfNotNull(helperPid) && !hasSdkDisplayLoss()
        return SdkDisplayState(sdk.running, sdk.pids, sdk.stopped, suppressed, guarded, result.output)
    }

    private fun displayHelperAction(action: String, arguments: String = ""): ActionResult {
        val helper = try {
            val bytes = context.assets.open("root/sdk-display-guard").use { it.readBytes() }
            require(bytes.size >= 1024 && bytes.take(4) == listOf<Byte>(0x7f, 0x45, 0x4c, 0x46)) {
                "display helper is not an ELF executable"
            }
            val file = File(context.cacheDir, "sdk-display-guard")
            // Never truncate the executable of an already running root guard.
            if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
                val staged = File(context.cacheDir, "sdk-display-guard.new")
                staged.writeBytes(bytes)
                check(staged.setExecutable(true, true) && staged.renameTo(file)) { "cannot install display helper" }
            }
            file
        } catch (e: Exception) {
            return ActionResult(false, "display helper unavailable: ${e.message}", shell.sdkPids())
        }
        val result = shell.run(
            "${RootShell.shellQuote(helper.absolutePath)} $action ${RootShell.shellQuote(displayStateDir.absolutePath)}$arguments",
        )
        val ok = result.ok && result.output.contains(if (action == "acquire") "SUPPRESSED guard=1" else "RELEASED")
        return ActionResult(ok, result.output.ifBlank { "exit=${result.exitCode}" }, shell.sdkPids())
    }

    data class InstallResult(
        val ok: Boolean,
        val output: String,
    )

    fun isRoot(): Boolean = shell.isRoot()

    fun checkRoot(): RootShell.Result = shell.checkRoot()

    /** Runs one privileged command; used by the plugin shell API. */
    fun runShell(command: String, timeoutMs: Long = 20_000L): RootShell.Result =
        shell.run(command, timeoutMs)

    fun selinux(): String = shell.run("getenforce").output.trim().ifEmpty { "unknown" }

    fun bootCompleted(): Boolean = shell.run("getprop sys.boot_completed").output.trim() == "1"

    /** True when a package process is alive; used by the auto-mode probe. */
    fun processRunning(name: String): Boolean {
        val result = shell.run("pidof ${RootShell.shellQuote(name)}")
        return result.output.trim().isNotEmpty()
    }

    /**
     * Names of packages with a started AudioTrack, read from AudioService.
     * `AudioPlaybackConfiguration.getClientUid()` is hidden and reflection is
     * blocked on this firmware, so this is the fallback for the auto mode.
     * Only `dumpsys audio` is used; `dumpsys media.audio_flinger` wedges the
     * audio HAL on this device.
     */
    fun activeMediaPackages(): List<String> {
        val command = buildString {
            append("dumpsys audio 2>/dev/null | ")
            append("sed -n 's/.*u\\/pid:\\([0-9][0-9]*\\)\\/[0-9][0-9]* -- state:started.*/\\1/p' | ")
            append("sort -u | head -4 | while read u; do ")
            append("cmd package list packages --uid \"\$u\" 2>/dev/null | ")
            append("sed -n 's/^package:\\([^ ]*\\).*/\\1/p'; done | sort -u")
        }
        val result = shell.run(command, 15_000L)
        if (!result.ok) {
            Log.w(TAG, "activeMediaPackages failed: exit=${result.exitCode} out=${result.output.take(200)}")
            return emptyList()
        }
        val packages = result.output.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && PACKAGE_PATTERN.matches(it) }
            .distinct()
            .toList()
        Log.d(TAG, "activeMediaPackages: ${packages.ifEmpty { listOf("none") }}")
        return packages
    }

    fun sdkState(): SdkState {
        val pids = shell.sdkPids()
        if (pids.isEmpty()) return SdkState(false, emptyList(), false)
        val state = shell.processState(pids.first())
        return SdkState(true, pids, state == "T" || state == "t")
    }

    fun freezeSdk(): ActionResult {
        val pids = shell.sdkPids()
        if (pids.isEmpty()) {
            return ActionResult(false, "io.sdk is not running", emptyList())
        }
        val command = buildString {
            append("pids=\"")
            append(pids.joinToString(" "))
            append("\"; ")
            append("for p in \$pids; do kill -STOP \"\$p\" || exit 4; done; echo FROZEN \$pids")
        }
        val result = shell.run(command)
        return ActionResult(result.ok, result.output.ifBlank { "exit=${result.exitCode}" }, pids)
    }

    /** A detached root guard restores stock io if the Android process crashes. */
    fun watchSdkOwner(ownerPid: Int): ActionResult {
        val guard = File(context.cacheDir, "restore-stock-io.sh")
        val lease = File(context.cacheDir, "stock-io-owner")
        val token = "$ownerPid-${UUID.randomUUID()}"
        lease.writeText(token)
        guard.writeText(
            """
            #!/system/bin/sh
            owner=${'$'}1
            token=${'$'}2
            lease=${'$'}3
            born=${'$'}(awk '{print ${'$'}22}' /proc/${'$'}owner/stat 2>/dev/null)
            [ -n "${'$'}born" ] || exit 1
            while [ "${'$'}(awk '{print ${'$'}22}' /proc/${'$'}owner/stat 2>/dev/null)" = "${'$'}born" ]; do
                [ "${'$'}(cat "${'$'}lease" 2>/dev/null)" = "${'$'}token" ] || exit 0
                sleep 2
            done
            [ "${'$'}(cat "${'$'}lease" 2>/dev/null)" = "${'$'}token" ] || exit 0
            for p in ${'$'}(pidof com.yandex.io.sdk); do kill -CONT "${'$'}p" 2>/dev/null; done
            """.trimIndent() + "\n",
        )
        val result = shell.run("nohup sh ${RootShell.shellQuote(guard.absolutePath)} $ownerPid ${RootShell.shellQuote(token)} ${RootShell.shellQuote(lease.absolutePath)} </dev/null >/dev/null 2>&1 &")
        return ActionResult(result.ok, result.output)
    }

    fun releaseSdkOwner() {
        File(context.cacheDir, "stock-io-owner").delete()
    }

    fun unfreezeSdk(): ActionResult {
        val pids = shell.sdkPids()
        if (pids.isEmpty()) {
            return ActionResult(true, "io.sdk is not running", emptyList())
        }
        val command = buildString {
            append("pids=\"")
            append(pids.joinToString(" "))
            append("\"; ")
            append("for p in \$pids; do kill -CONT \"\$p\" 2>/dev/null || true; done; echo RESUMED \$pids")
        }
        val result = shell.run(command)
        return ActionResult(result.ok, result.output.ifBlank { "exit=${result.exitCode}" }, pids)
    }

    /** Stop only the SDK process with kernel signals; callers must hand display ownership to stock io. */
    fun stopSdk(): ActionResult {
        val before = shell.sdkPids()
        if (before.isEmpty()) return ActionResult(true, "io.sdk is already stopped", emptyList())

        val pids = before.joinToString(" ")
        val command = """
            targets='${pids}'
            sdk_identity() {
              pid=${'$'}1
              started=${'$'}2
              [ -r "/proc/${'$'}pid/cmdline" ] || return 1
              name=${'$'}(tr '\000' '\n' < "/proc/${'$'}pid/cmdline" 2>/dev/null | head -n 1)
              [ "${'$'}name" = 'com.yandex.io.sdk' ] || return 1
              actual=${'$'}(awk '{print ${'$'}22}' "/proc/${'$'}pid/stat" 2>/dev/null)
              [ "${'$'}actual" = "${'$'}started" ]
            }
            identities=''
            for pid in ${'$'}targets; do
              started=${'$'}(awk '{print ${'$'}22}' "/proc/${'$'}pid/stat" 2>/dev/null)
              case "${'$'}started" in ''|*[!0-9]*) echo "cannot verify SDK pid ${'$'}pid"; exit 4;; esac
              sdk_identity "${'$'}pid" "${'$'}started" || { echo "SDK pid identity changed: ${'$'}pid"; exit 4; }
              identities="${'$'}identities ${'$'}pid:${'$'}started"
            done
            for target in ${'$'}identities; do
              pid=${'$'}{target%%:*}
              started=${'$'}{target#*:}
              if sdk_identity "${'$'}pid" "${'$'}started"; then kill -TERM "${'$'}pid" || exit 5; fi
            done
            attempt=0
            while [ ${'$'}attempt -lt 10 ]; do
              alive=''
              for target in ${'$'}identities; do
                pid=${'$'}{target%%:*}
                started=${'$'}{target#*:}
                sdk_identity "${'$'}pid" "${'$'}started" && alive="${'$'}alive ${'$'}pid"
              done
              [ -z "${'$'}alive" ] && break
              attempt=${'$'}((attempt + 1))
              sleep 0.1
            done
            for target in ${'$'}identities; do
              pid=${'$'}{target%%:*}
              started=${'$'}{target#*:}
              if sdk_identity "${'$'}pid" "${'$'}started"; then kill -KILL "${'$'}pid" || exit 6; fi
            done
            attempt=0
            while [ ${'$'}attempt -lt 30 ]; do
              alive=''
              for target in ${'$'}identities; do
                pid=${'$'}{target%%:*}
                started=${'$'}{target#*:}
                sdk_identity "${'$'}pid" "${'$'}started" && alive="${'$'}alive ${'$'}pid"
              done
              [ -z "${'$'}alive" ] && { echo 'TERMINATED_BY_KERNEL_SIGNAL'; exit 0; }
              attempt=${'$'}((attempt + 1))
              sleep 0.1
            done
            echo "SDK_PROCESS_STILL_ALIVE${'$'}alive"
            exit 1
        """.trimIndent()
        val result = shell.run(command, 10_000L)
        val after = shell.sdkPids()
        val ok = result.ok && after.isEmpty()
        val message = when {
            result.output.isNotBlank() -> result.output
            ok -> "TERMINATED_BY_KERNEL_SIGNAL"
            after.isNotEmpty() -> "io.sdk remains running or was restarted: ${after.joinToString(" ")}"
            else -> "io.sdk could not be stopped (exit=${result.exitCode})"
        }
        return ActionResult(ok, message, after)
    }

    /** Start the SDK's documented daemon service after a user-requested process stop. */
    fun startSdk(): ActionResult {
        val before = shell.sdkPids()
        if (before.isNotEmpty()) return ActionResult(true, "io.sdk is already running", before)

        val command = """
            cmd activity start-foreground-service --user 0 \
              -n com.yandex.io.sdk/com.yandex.devices.io.service.common.YandexIoBindableService \
              -a ru.yandex.quasar.io.sdk.START_QUASAR_DAEMONS || exit 1
            attempt=0
            while [ "${'$'}attempt" -lt 40 ]; do
              pids=${'$'}(pidof com.yandex.io.sdk 2>/dev/null)
              if [ -n "${'$'}pids" ]; then echo "STARTED ${'$'}pids"; exit 0; fi
              attempt=${'$'}((attempt + 1)); sleep 0.25
            done
            echo SDK_START_TIMEOUT
            exit 1
        """.trimIndent()
        val result = shell.run(command, 15_000L)
        val pids = shell.sdkPids()
        val ok = result.ok && pids.isNotEmpty()
        return ActionResult(ok, result.output.ifBlank { if (ok) "STARTED ${pids.joinToString(" ")}" else "io.sdk did not start" }, pids)
    }

    /**
     * Takes the microphone away from io.sdk so other system apps can open
     * AudioRecord. The app-op denial alone is not enough: the already open
     * capture session survives, so the process is restarted. The platform
     * brings io.sdk back automatically shortly after the kill.
     */
    fun denySdkMicAccess(): ActionResult = setSdkMicAccess(allow = false, restart = true)

    /** Restores io.sdk's RECORD_AUDIO app-op and restarts it for a clean open. */
    fun allowSdkMicAccess(): ActionResult = setSdkMicAccess(allow = true, restart = true)

    /** Re-applies the denial without killing a healthy, already-restarted io.sdk. */
    fun refreshSdkMicDenial(): ActionResult = setSdkMicAccess(allow = false, restart = false)

    private fun setSdkMicAccess(allow: Boolean, restart: Boolean): ActionResult {
        val mode = if (allow) "allow" else "ignore"
        val command = buildString {
            append("appops set com.yandex.io.sdk RECORD_AUDIO ")
            append(mode)
            if (restart) {
                append("; pids=\$(pidof com.yandex.io.sdk); ")
                append("if [ -n \"\$pids\" ]; then kill -9 \$pids 2>/dev/null || true; fi")
            }
            append("; appops get com.yandex.io.sdk RECORD_AUDIO")
        }
        val result = shell.run(command, 15_000L)
        val ok = result.ok && result.output.contains("RECORD_AUDIO: $mode")
        return ActionResult(ok, result.output.ifBlank { "exit=${result.exitCode}" }, shell.sdkPids())
    }

    // Bluetooth reconnect creates a fresh evdev node with default permissions.
    // Only restore read access when the expected remote is back in this slot.
    fun refreshRemoteAccess() {
        val node = File("/dev/input/event4")
        if (node.exists() && !node.canRead()) shell.run(REMOTE_ACCESS, 3_000L)
    }

    private val REMOTE_ACCESS = """
        case "${'$'}(cat /sys/class/input/event4/device/name 2>/dev/null)" in
            'Yandex Remote'*) chmod o+r /dev/input/event4 || true;;
        esac
    """.trimIndent()

    /** Grants RECORD_AUDIO and opens the framebuffer/input nodes for the app UID. */
    fun prepareRuntime(packageName: String): ActionResult {
        val command = """
            # The Visualizer effect needs RECORD_AUDIO in the client app. Grant it
            # to ourselves and make sure Alice keeps hers: the effect taps the
            # output mix inside AudioFlinger, so no microphone is involved.
            pm grant $packageName android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
            pm grant com.yandex.io.sdk android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
            chmod 0666 /dev/graphics/fb4 /dev/graphics/fb5 /dev/input/event2 2>&1 || exit 1
            # NativeInput tolerates an absent remote or mute switch. Unknown
            # switch state keeps microphone delivery closed independently.
            if [ -e /dev/input/event0 ]; then chmod 0666 /dev/input/event0 || true; fi
            $REMOTE_ACCESS
            APP_UID=${'$'}(stat -c %u /data/data/$packageName 2>/dev/null)
            if [ -n "${'$'}APP_UID" ] && [ "${'$'}APP_UID" != "0" ]; then
                mkdir -p /data/local/tmp/quasar-openio || exit 1
                chown "${'$'}APP_UID:${'$'}APP_UID" /data/local/tmp/quasar-openio || exit 1
                chmod 0755 /data/local/tmp/quasar-openio || exit 1
            fi
            echo RUNTIME_OK
        """.trimIndent()
        val result = shell.run(command)
        return ActionResult(result.ok, result.output.ifBlank { "exit=${result.exitCode}" })
    }

    /**
     * The vendor audio policy prefers the BLE "Omni Remote" voice input for
     * MIC capture. Its RcuVoiceServer returns -1 unless a BLE remote is
     * actively streaming, so AudioFlinger feeds silence. Mark that input
     * unavailable; AudioPolicy then falls back to the physical Built-In Mic.
     * The root helper is a tiny app_process dex that calls the hidden
     * AudioSystem.setDeviceConnectionState() API.
     */
    /**
     * Kept for manual diagnostics only. Do not call it from the service: on
     * this firmware setDeviceConnectionState can block AudioPolicyService and
     * audioserver then aborts with "TimeCheck timeout for IAudioPolicyService".
     */
    fun disableRemoteVoiceInput(): ActionResult {
        val jarBytes = try {
            context.assets.open("audio/audio-system-debug.jar").use { it.readBytes() }
        } catch (e: Exception) {
            return ActionResult(false, "audio route helper asset missing: ${e.message}")
        }
        val jar = File(context.cacheDir, "audio-system-debug.jar")
        return try {
            jar.writeBytes(jarBytes)
            val command = "CLASSPATH=${jar.absolutePath} app_process /system/bin AudioSystemDebug " +
                "0x88000000 0 remote4 OmniRemote"
            val result = shell.run(command, 20_000)
            val ok = result.ok && result.output.contains("ok")
            ActionResult(ok, result.output.ifBlank { "exit=${result.exitCode}" })
        } catch (e: Exception) {
            ActionResult(false, "audio route helper failed: ${e.message}")
        }
    }

    fun isAutostartInstalled(): Boolean {
        val result = shell.run(
            "test -f ${AutostartConfig.RC_PATH} && test -x ${AutostartConfig.LAUNCHER_PATH} && echo PRESENT",
        )
        return result.ok && result.output.contains("PRESENT")
    }

    fun installAutostart(): InstallResult {
        val launcherBytes = try {
            context.assets.open(AutostartConfig.LAUNCHER_ASSET).use { it.readBytes() }
        } catch (e: Exception) {
            return InstallResult(false, "launcher asset missing: ${e.message}")
        }
        if (launcherBytes.size < 1024) {
            return InstallResult(false, "launcher asset looks empty (${launcherBytes.size} bytes)")
        }
        val cache = File(context.cacheDir, "autostart").apply { mkdirs() }
        val rcFile = File(cache, "quasar-openio.rc")
        val launcherFile = File(cache, "quasar-openio-launcher")
        val scriptFile = File(cache, "install-autostart.sh")
        rcFile.writeText(AutostartConfig.RC_CONTENT)
        launcherFile.writeBytes(launcherBytes)
        val expectedRc = sha256(rcFile)
        val expectedLauncher = sha256(launcherFile)
        scriptFile.writeText(
            """
            #!/system/bin/sh
            set -u
            RC_SRC='${rcFile.absolutePath}'
            LAUNCHER_SRC='${launcherFile.absolutePath}'
            LAUNCHER_DIR='${AutostartConfig.LAUNCHER_DIR}'
            LAUNCHER_DST='${AutostartConfig.LAUNCHER_PATH}'
            RC_DST='${AutostartConfig.RC_PATH}'
            echo "== quasar-openio install =="
            if [ -L "${'$'}LAUNCHER_DIR" ]; then echo REFUSE_SYMLINK_DIR; exit 21; fi
            if [ -L "${'$'}LAUNCHER_DST" ]; then echo REFUSE_SYMLINK_LAUNCHER; exit 22; fi
            if [ -L "${'$'}RC_DST" ]; then echo REFUSE_SYMLINK_RC; exit 23; fi
            mount -o rw,remount /odm || { echo REMOUNT_RW_FAILED; exit 10; }
            restore_ro() { mount -o ro,remount /odm >/dev/null 2>&1 || echo REMOUNT_RO_FAILED; }
            trap restore_ro EXIT
            mkdir -p "${'$'}LAUNCHER_DIR" || exit 11
            chown 0:0 "${'$'}LAUNCHER_DIR" || exit 12
            chmod 0700 "${'$'}LAUNCHER_DIR" || exit 13
            chcon u:object_r:shell_data_file:s0 "${'$'}LAUNCHER_DIR" || exit 14
            cp -f "${'$'}LAUNCHER_SRC" "${'$'}LAUNCHER_DST.tmp" || exit 15
            chown 0:0 "${'$'}LAUNCHER_DST.tmp" || exit 16
            chmod 0755 "${'$'}LAUNCHER_DST.tmp" || exit 17
            chcon u:object_r:shell_exec:s0 "${'$'}LAUNCHER_DST.tmp" || exit 18
            mv -f "${'$'}LAUNCHER_DST.tmp" "${'$'}LAUNCHER_DST" || exit 19
            cp -f "${'$'}RC_SRC" "${'$'}RC_DST.tmp" || exit 24
            chown 0:0 "${'$'}RC_DST.tmp" || exit 25
            chmod 0644 "${'$'}RC_DST.tmp" || exit 26
            chcon u:object_r:vendor_configs_file:s0 "${'$'}RC_DST.tmp" || exit 27
            mv -f "${'$'}RC_DST.tmp" "${'$'}RC_DST" || exit 28
            sync
            echo "RC_SHA=${'$'}(sha256sum "${'$'}RC_DST" 2>/dev/null | awk '{print ${'$'}1}')"
            echo "LAUNCHER_SHA=${'$'}(sha256sum "${'$'}LAUNCHER_DST" 2>/dev/null | awk '{print ${'$'}1}')"
            ls -lZ "${'$'}RC_DST" "${'$'}LAUNCHER_DST" 2>&1
            restore_ro
            trap - EXIT
            echo INSTALL_OK
            """.trimIndent() + "\n",
        )
        val result = shell.run("sh ${scriptFile.absolutePath}", 45_000)
        val output = result.output
        val rcHashOk = output.contains("RC_SHA=$expectedRc")
        val launcherHashOk = output.contains("LAUNCHER_SHA=$expectedLauncher")
        val ok = result.ok && output.contains("INSTALL_OK") && rcHashOk && launcherHashOk
        if (!ok) Log.w(TAG, "autostart install failed: $output")
        return InstallResult(ok, output)
    }

    fun removeAutostart(): InstallResult {
        val scriptFile = File(context.cacheDir, "remove-autostart.sh")
        scriptFile.writeText(
            """
            #!/system/bin/sh
            set -u
            if [ -L '${AutostartConfig.LAUNCHER_DIR}' ]; then echo REFUSE_SYMLINK_DIR; exit 21; fi
            mount -o rw,remount /odm || { echo REMOUNT_RW_FAILED; exit 10; }
            restore_ro() { mount -o ro,remount /odm >/dev/null 2>&1 || echo REMOUNT_RO_FAILED; }
            trap restore_ro EXIT
            rm -f '${AutostartConfig.RC_PATH}' || exit 11
            rm -rf '${AutostartConfig.LAUNCHER_DIR}' || exit 12
            sync
            restore_ro
            trap - EXIT
            echo REMOVE_OK
            """.trimIndent() + "\n",
        )
        val result = shell.run("sh ${scriptFile.absolutePath}", 30_000)
        return InstallResult(result.ok && result.output.contains("REMOVE_OK"), result.output)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "QuasarRoot"
        private val PACKAGE_PATTERN = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
    }
}
