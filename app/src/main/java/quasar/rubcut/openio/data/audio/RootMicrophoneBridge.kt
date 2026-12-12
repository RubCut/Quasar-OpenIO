package quasar.rubcut.openio.data.audio

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Process
import quasar.rubcut.openio.data.root.RootShell
import java.io.BufferedWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Owns a root app_process using the classes already present in our APK; no dex asset or install. */
class RootMicrophoneBridge(private val context: Context) : MicrophonePassthrough.Backend {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val settings = context.getSharedPreferences("quasar_settings", Context.MODE_PRIVATE)
    private val hardwareMute = HardwareMicrophoneMute(object : HardwareMicrophoneMute.Device {
        override fun muted(): Boolean? = systemMuted()
        override fun setMuted(muted: Boolean) { audio.isMicrophoneMute = muted }
    }, object : HardwareMicrophoneMute.Ownership {
        override fun owned(): Boolean = settings.getBoolean("mic_passthrough_mute_owned", false)
        override fun saveOwned(owned: Boolean): Boolean =
            settings.edit().putBoolean("mic_passthrough_mute_owned", owned).commit()
    })
    @Volatile private var child: java.lang.Process? = null
    private var commands: BufferedWriter? = null
    @Volatile private var ready = false
    @Volatile private var mute = true
    @Volatile private var detail = ""
    private val commandLock = Any()

    override fun systemMuted(): Boolean? = runCatching { audio.isMicrophoneMute }.getOrNull()
    override fun running(): Boolean = ready && child?.isAlive == true

    override fun hardwareMute(muted: Boolean?): MicrophonePassthrough.Result {
        if (muted != false) {
            mute = true
            if (running()) sendState()
        }
        return hardwareMute.apply(muted)
    }

    override fun start(muted: Boolean): MicrophonePassthrough.Result {
        // Android 9 enables/disables a recorder mix with closeAllInputs(). On Station build 921,
        // releasing a mono client while a physical bridge is running wedges RecordThread and
        // aborts audioserver (TimeCheck timeout for IAudioPolicyService). A saved user request
        // must never trigger that route again. Keep the controller/mute API usable meanwhile.
        if (Build.VERSION.SDK_INT <= 28) {
            return result(false, "Передача микрофона недоступна: на этой прошивке Android она вызывает сбой audioserver")
        }
        if (running()) return setMuted(muted)
        if (!stop().ok) return result(false, "Не удалось закрыть предыдущий вход микрофона")
        val dump = RootShell().run("dumpsys media.audio_policy", 5_000)
        val policy = MicrophonePolicy.inspect(dump.output)
        if (!dump.ok || !policy.readable) return result(false, "Не удалось проверить аудиополитику Android")
        if (!policy.builtInAvailable) return result(false, "Встроенный микрофон отсутствует в аудиополитике")
        if (policy.captures.isNotEmpty()) {
            return result(false, "Встроенный микрофон занят (uid ${policy.captures.map { it.uid }.distinct().joinToString()}); io должен сначала освободить захват")
        }
        mute = muted
        ready = false
        detail = ""
        val started = CountDownLatch(1)
        val command = "CLASSPATH=${RootShell.shellQuote(context.applicationInfo.sourceDir)} " +
            "app_process /system/bin ${MicrophoneBridgeMain::class.java.name} ${Process.myPid()}"
        val process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return result(false, "Не удалось запустить микрофон: ${e.message}")
        }
        child = process
        commands = process.outputStream.bufferedWriter()
        Thread({
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line == "OPENIO_MIC_READY") {
                            if (child === process) ready = true
                            started.countDown()
                        } else if (line.startsWith("OPENIO_MIC_ERROR ")) {
                            if (child === process) detail = line.removePrefix("OPENIO_MIC_ERROR ").take(500)
                            started.countDown()
                        }
                    }
                }
            } catch (_: Exception) {
                // Exiting closes stdout; the process and READY line are authoritative.
            } finally {
                if (child === process) ready = false
                started.countDown()
            }
        }, "openio-microphone-status").apply { isDaemon = true; start() }
        Thread({
            try {
                while (child === process && process.isAlive) {
                    if (!sendState()) break
                    Thread.sleep(500)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "openio-microphone-lease").apply { isDaemon = true; start() }
        val completed = try {
            started.await(8, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (completed && running()) return result(true)
        val error = detail.ifBlank { "Не удалось открыть встроенный микрофон и системный маршрут" }
        stop()
        return result(false, error)
    }

    override fun setMuted(muted: Boolean): MicrophonePassthrough.Result {
        mute = muted
        return result(running() && sendState(), detail.ifBlank { "Процесс передачи микрофона остановлен" })
    }

    private fun sendState(): Boolean = synchronized(commandLock) {
        runCatching {
            // System mute is sampled for every heartbeat, including changes made by other apps.
            val muted = mute || systemMuted() != false
            val writer = commands ?: return false
            writer.write(if (muted) "MUTE\n" else "LIVE\n")
            writer.flush()
            true
        }.getOrDefault(false)
    }

    override fun stop(): MicrophonePassthrough.Result {
        ready = false
        mute = true
        val process = child ?: return result(true)
        synchronized(commandLock) {
            runCatching { commands?.write("STOP\n"); commands?.flush() }
            runCatching { commands?.close() }
            commands = null
        }
        val finished = try {
            process.waitFor(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        // Do not SIGKILL a capture process. EOF/owner death also close its policy and AudioRecord.
        if (finished) child = null
        return result(finished, if (finished) "" else "Ожидается закрытие системного входа микрофона")
    }

    private fun result(ok: Boolean, message: String = "") = MicrophonePassthrough.Result(ok, message)

    companion object {
        fun create(context: Context): MicrophonePassthrough {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences("quasar_settings", Context.MODE_PRIVATE)
            return MicrophonePassthrough(object : MicrophonePassthrough.Preferences {
                override fun enabled(): Boolean = prefs.getBoolean("mic_passthrough", false)
                override fun saveEnabled(enabled: Boolean): Boolean =
                    prefs.edit().putBoolean("mic_passthrough", enabled).commit()
            }, RootMicrophoneBridge(app))
        }
    }
}
