package quasar.rubcut.openio.data.root

import android.content.Context
import android.os.Process
import java.io.File

/** Keeps the stock SDK process stopped through a detached signal watchdog. */
class StandaloneController(private val context: Context) {
    private val shell = RootShell()

    fun acquire(): RootShell.Result = action("acquire ${Process.myPid()}")
    fun release(): RootShell.Result = action("release")
    fun status(): RootShell.Result = action("status")

    private fun action(arguments: String): RootShell.Result {
        val script = File(context.cacheDir, "standalone-controller.sh")
        try {
            val bytes = context.assets.open("root/standalone-controller.sh").use { it.readBytes() }
            if (!script.isFile || !script.readBytes().contentEquals(bytes)) {
                val staged = File(context.cacheDir, "standalone-controller.sh.new")
                staged.writeBytes(bytes)
                check(staged.renameTo(script))
            }
        } catch (error: Exception) {
            return RootShell.Result(1, "controller unavailable: ${error.message}")
        }
        return shell.run("/system/bin/sh ${RootShell.shellQuote(script.absolutePath)} $arguments", 30_000L)
    }
}
