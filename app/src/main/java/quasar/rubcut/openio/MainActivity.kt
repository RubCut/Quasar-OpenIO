package quasar.rubcut.openio

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import quasar.rubcut.openio.data.root.RootManager
import quasar.rubcut.openio.service.QuasarService
import quasar.rubcut.openio.tv.StationScreen
import quasar.rubcut.openio.tv.StationState

class MainActivity : ComponentActivity() {
    private val root by lazy { RootManager(applicationContext) }
    private var state by mutableStateOf(StationState(running = QuasarService.serviceRunning))
    private var installing by mutableStateOf(false)
    private var messageText by mutableStateOf<String?>(null)
    private var messageJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        setContent {
            StationScreen(
                state = state,
                installing = installing,
                message = messageText,
                toggleService = ::toggleService,
                openKernelSu = ::openKernelSu,
                installAutostart = ::installAutostart,
            )
        }
        if (savedInstanceState == null) handleSetup(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                var previous: QuasarService? = null
                var first = true
                while (true) {
                    val service = QuasarService.instance
                    if (service != null) {
                        val current = withContext(Dispatchers.Default) {
                            val status = JSONObject(QuasarService.lastStatus())
                            val ip = status.optString("ip")
                            val web = service.webPanelRunning
                            val boot = status.optJSONObject("autostart")
                            StationState(
                                running = true,
                                web = web,
                                address = if (web && ip.isNotBlank() && ip != "127.0.0.1") {
                                    "http://$ip:${QuasarService.HTTP_PORT}"
                                } else null,
                                installed = boot?.let { it.optBoolean("installed") && it.optBoolean("enabled") },
                            )
                        }
                        if (service === QuasarService.instance) state = current
                    } else if (first || previous != null) {
                        state = StationState()
                        val installed = withContext(Dispatchers.IO) { root.isAutostartInstalled() }
                        if (!QuasarService.serviceRunning && !installing) state = StationState(installed = installed)
                    }
                    first = false
                    previous = service
                    delay(750)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSetup(intent)
    }

    private fun handleSetup(intent: Intent) {
        // install.sh requests the same root and boot preparation as a regular service start.
        if (intent.getBooleanExtra(EXTRA_SETUP, false) && !QuasarService.serviceRunning) startOpenIo()
    }

    private fun startOpenIo() {
        runCatching { QuasarService.start(this) }
            .onFailure { message("Не удалось запустить сервис") }
    }

    private fun toggleService() {
        if (installing || state.running != QuasarService.serviceRunning) return
        if (!state.running) return startOpenIo()
        // Let the service reclaim a leased screen and ring before shutting down.
        runCatching { startService(Intent(this, QuasarService::class.java).setAction(QuasarService.ACTION_STOP)) }
            .onFailure { message("Не удалось остановить сервис") }
    }

    private fun openKernelSu() {
        val launcher = sequenceOf("com.rifsxd.ksunext", "me.weishu.kernelsu").firstNotNullOfOrNull {
            packageManager.getLeanbackLaunchIntentForPackage(it) ?: packageManager.getLaunchIntentForPackage(it)
        }
        if (launcher == null) return message("KernelSU не установлен")
        runCatching { startActivity(launcher) }.onFailure { message("Не удалось открыть KernelSU") }
    }

    private fun installAutostart() {
        if (installing || state.installed != false) return
        installing = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (!root.isRoot()) return@runCatching "Разрешите Quasar OpenIO доступ к root в KernelSU"
                    val service = QuasarService.instance
                    val ok = if (service != null) {
                        service.ensureAutostart()
                    } else {
                        val installed = root.isAutostartInstalled() || root.installAutostart().ok
                        if (installed) getSharedPreferences("quasar_settings", MODE_PRIVATE).edit()
                            .putBoolean("autostart_enabled", true).apply()
                        installed
                    }
                    if (ok) null else "Не удалось установить автозапуск"
                }.getOrElse { "Не удалось установить автозапуск" }
            }
            installing = false
            if (result != null) message(result) else state = state.copy(installed = true)
        }
    }

    private fun message(text: String) {
        messageJob?.cancel()
        messageText = text
        messageJob = lifecycleScope.launch {
            delay(MESSAGE_DURATION_MS)
            messageText = null
        }
    }

    companion object {
        const val EXTRA_SETUP = "setup"
        private const val MESSAGE_DURATION_MS = 3_500L
    }
}
