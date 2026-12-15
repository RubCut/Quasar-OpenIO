package quasar.rubcut.openio.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import quasar.rubcut.openio.BuildConfig
import quasar.rubcut.openio.MainActivity
import quasar.rubcut.openio.R
import quasar.rubcut.openio.data.anim.AnimationStore
import quasar.rubcut.openio.data.bluetooth.BluetoothController
import quasar.rubcut.openio.data.audio.VisualizerAudioSource
import quasar.rubcut.openio.data.audio.BluetoothMusicSession
import quasar.rubcut.openio.data.audio.AudioTrackSink
import quasar.rubcut.openio.data.audio.SystemVolume
import quasar.rubcut.openio.data.audio.MicrophonePassthrough
import quasar.rubcut.openio.data.audio.RootMicrophoneBridge
import quasar.rubcut.openio.data.audio.MicrophoneCapture
import quasar.rubcut.openio.data.audio.MicrophoneCapturePolicy
import quasar.rubcut.openio.data.display.NativeDisplay
import quasar.rubcut.openio.data.display.NativeStockFrames
import quasar.rubcut.openio.data.display.NativeStock
import quasar.rubcut.openio.data.input.NativeInput
import quasar.rubcut.openio.data.input.AliceLauncher
import quasar.rubcut.openio.data.input.AliceTarget
import quasar.rubcut.openio.data.net.HttpServer
import quasar.rubcut.openio.data.net.IpcServer
import quasar.rubcut.openio.data.net.LocalIpcServer
import quasar.rubcut.openio.data.net.PcmStreamServer
import quasar.rubcut.openio.data.plugin.PluginHost
import quasar.rubcut.openio.data.plugin.PluginLogStore
import quasar.rubcut.openio.data.plugin.PluginServiceRuntime
import quasar.rubcut.openio.data.plugin.PluginStore
import quasar.rubcut.openio.data.root.RootManager
import quasar.rubcut.openio.data.root.BootRootRetryPolicy
import quasar.rubcut.openio.data.root.GuardProcess
import quasar.rubcut.openio.data.root.StandaloneController
import quasar.rubcut.openio.domain.QuasarEngine
import quasar.rubcut.openio.domain.audio.ScopeBand
import quasar.rubcut.openio.domain.audio.SoundActivity
import quasar.rubcut.openio.domain.led.LedPattern
import quasar.rubcut.openio.domain.model.AudioChunk
import quasar.rubcut.openio.domain.model.InputEvent
import quasar.rubcut.openio.domain.model.InputKey
import quasar.rubcut.openio.domain.model.QuasarMode
import quasar.rubcut.openio.domain.model.RingFrame
import quasar.rubcut.openio.domain.plugin.ModItemKind
import quasar.rubcut.openio.domain.plugin.PluginPack
import quasar.rubcut.openio.domain.plugin.PluginProvider
import quasar.rubcut.openio.domain.plugin.ProviderType
import quasar.rubcut.openio.domain.plugin.ScreenSlot
import quasar.rubcut.openio.domain.render.ClockSize
import quasar.rubcut.openio.domain.render.GifAnimation
import quasar.rubcut.openio.domain.render.GifDecoder
import quasar.rubcut.openio.domain.render.OscilloscopeRenderer
import quasar.rubcut.openio.domain.render.SpectrogramStyle
import java.net.Inet4Address
import java.net.NetworkInterface
import java.time.LocalTime
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Foreground service that owns the whole runtime: mmap display, poll() input,
 * output-mix capture, AudioTrack output, HTTP/IPC transports and LED ownership.
 */
class QuasarService : Service(), ControlApi {
    private lateinit var display: NativeDisplay
    private lateinit var engine: QuasarEngine
    private lateinit var input: NativeInput
    private lateinit var mic: MicHub
    private lateinit var recorder: VisualizerAudioSource
    private lateinit var microphone: MicrophonePassthrough
    private lateinit var microphoneCapture: MicrophoneCapture
    private lateinit var speaker: AudioTrackSink
    private lateinit var systemVolume: SystemVolume
    private lateinit var root: RootManager
    private lateinit var standalone: StandaloneController
    private lateinit var events: EventHub
    private lateinit var http: HttpServer
    internal val webPanelRunning: Boolean get() = ::http.isInitialized && http.isRunning()
    private lateinit var ipc: IpcServer
    private lateinit var unixIpc: LocalIpcServer
    private lateinit var pcmStream: PcmStreamServer
    private lateinit var animations: AnimationStore
    private lateinit var plugins: PluginStore
    private lateinit var pluginHost: PluginHost
    private lateinit var pluginLogs: PluginLogStore
    private lateinit var pluginServices: PluginServiceRuntime
    private lateinit var playback: PlaybackMonitor
    private lateinit var scheduler: ScheduledExecutorService
    private lateinit var frameScheduler: ScheduledExecutorService
    private val captureLock = Any()
    private val bluetoothMusic = BluetoothMusicSession()
    private val captureRetry = quasar.rubcut.openio.data.audio.CaptureRetry()
    private val captureScheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "openio-output-capture").apply { isDaemon = true }
    }
    private lateinit var feedbackWorker: ExecutorService
    private lateinit var microphoneGateWorker: ExecutorService
    private lateinit var eventWorker: ExecutorService
    private val mediaWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "openio-media-feedback").apply { isDaemon = true }
    }
    private val microphoneFeedbackLock = Any()
    private lateinit var worker: ExecutorService
    private lateinit var toneExecutor: ExecutorService
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var rootAvailable = false

    @Volatile
    private var rootError: String? = null

    /** The last probe could not even spawn su; KernelSU may still be starting. */
    @Volatile
    private var rootSpawnFailed = false

    /** Guarded by runtimeLock; set after the first setup attempt has released its locks. */
    @Volatile
    private var setupFinished = false

    /** Guarded by runtimeLock; a failed boot probe must not skip preparation forever. */
    private var rootRuntimePrepared = false

    @Volatile
    private var selinux = "unknown"

    @Volatile
    private var ownsDisplay = false

    /** Retry an emergency stock handoff after our outputs have already been closed. */
    private var displayReleasePending = false

    private val runtimeLock = Any()
    // Runtime transitions take runtimeLock first, then this lock. A lease never
    // waits for periodic root probes or microphone route maintenance.
    private val displayLock = Any()
    private inline fun <T> withRuntimeAndDisplay(block: () -> T): T =
        synchronized(runtimeLock) { synchronized(displayLock, block) }
    private var checkedGuard: GuardProcess? = null
    private val displayLease = DisplayLease(
        SystemClock::elapsedRealtime,
        suspendOutputs = { keepScreen ->
            display.suspendOutputs(keepScreen).also { if (it) displayStarted = false }
        },
        resumeOutputs = ::restoreLeasedOutputs,
    )
    private var displayLeaseReply: Pair<PendingIntent, String?>? = null
    private var displayReturned = CountDownLatch(0)
    private var nextRevokeMs = 0L
    private var pendingPipelineRestart = false
    @Volatile
    private var pendingServiceStop = false
    private val displayLeaseTimer = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "openio-display-lease").apply { isDaemon = true }
    }
    private val autoLock = Any()
    private val soundActivity = SoundActivity()

    @Volatile private var openIoSelected = true
    @Volatile private var autoDetection = "media"
    @Volatile private var silenceTimeoutMs = 1000
    @Volatile private var soundStartMs = 1000
    @Volatile private var controllerError: String? = null

    @Volatile
    private var autoEnabled = false

    private lateinit var inputActions: InputActions

    private lateinit var mediaAnimations: MediaAnimations

    /** Master switch for the whole panel (screen + ring + capture). */
    @Volatile
    private var masterEnabled = true

    /** Enables analysis of the output mix. This does not open a microphone. */
    @Volatile
    private var micShare = true

    /** Saved request; microphone.status().active reports the actual route. */
    @Volatile
    private var micPassthrough = false

    /** Capture stays closed until this time after an Alice activation. */
    @Volatile
    private var alicePauseUntilMs = 0L

    @Volatile
    private var autoPlaying = false

    @Volatile
    private var autoPackages: List<String> = emptyList()

    @Volatile
    private var lastRingPatternKey: String? = null

    // Which provider is bound to every screen slot. The web UI ("Экран")
    // changes these, and both manual and auto mode follow the selection.
    @Volatile
    private var selectedClock: String? = null

    @Volatile
    private var selectedVisualizer: String? = null

    @Volatile
    private var selectedAnimation: String? = null

    @Volatile
    private var selectedRing: String? = null

    @Volatile
    private var clockEnabled = true

    @Volatile
    private var visualizerEnabled = true

    @Volatile
    private var animationEnabled = true

    @Volatile
    private var ringPatternsEnabled = true

    private var lastAutoProbeMs = 0L

    @Volatile
    private var sdkRunning = false

    @Volatile
    private var sdkFrozen = false

    @Volatile
    private var sdkDisplaySuppressed = false

    @Volatile
    private var sdkGuardRunning = false

    @Volatile private var sdkStopRequested = false
    @Volatile private var sdkStopGuardRunning = false
    @Volatile private var microphoneRequestedUntil = 0L

    private fun displayGuarded(): Boolean = sdkDisplaySuppressed ||
        (sdkStopRequested && sdkStopGuardRunning)

    @Volatile
    private var sdkDisplayMessage = ""

    @Volatile
    private var sdkPids: List<Int> = emptyList()

    @Volatile
    private var displayStarted = false

    @Volatile
    private var inputStarted = false

    @Volatile
    private var audioInStarted = false

    @Volatile
    private var audioOutStarted = false

    private var startedAt = 0L

    @Volatile
    private var lastStatusJson: String = "{}"

    @Volatile
    private var autostartInstalled = false

    @Volatile
    private var microphoneMuted: Boolean? = null

    private val settingsPrefs by lazy { getSharedPreferences("quasar_settings", MODE_PRIVATE) }
    private val aliceLauncher by lazy { AliceLauncher(this) }
    private val bluetooth by lazy { BluetoothController(this) { rootAvailable } }

    /** Boot autostart is on by default and can be toggled at runtime. */
    private var autostartEnabled: Boolean
        get() = settingsPrefs.getBoolean("autostart_enabled", true)
        set(value) {
            settingsPrefs.edit().putBoolean("autostart_enabled", value).apply()
        }

    override fun onCreate() {
        super.onCreate()
        instance = this
        serviceRunning = true
        startedAt = SystemClock.elapsedRealtime()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.notification_starting)))

        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quasar-openio:service")
            .apply {
                setReferenceCounted(false)
                acquire()
            }

        events = EventHub()
        pluginLogs = PluginLogStore(this)
        mic = MicHub()
        display = NativeDisplay()
        val renderers = RendererConfig.load(this)
        engine = QuasarEngine(display, display, renderers.clock, renderers.oscilloscope, renderers.test, NativeStockFrames())
        val settings = RendererConfig.loadRuntime(this, renderers.defaults)
        animations = AnimationStore(this)
        plugins = PluginStore(this)
        loadScreenState()
        engine.setRingColor(settings.ringColor)
        engine.setRingEnabled(settings.ringEnabled)
        engine.setModeRingEnabled(QuasarMode.CLOCK, settings.clockRingEnabled)
        engine.setModeRingEnabled(QuasarMode.OSCILLOSCOPE, settings.visualizerRingEnabled)
        engine.setScreenBrightness(settings.screenBrightness)
        engine.setRingBrightness(settings.ringBrightness)
        engine.setRingSpectrum(settings.ringSpectrum)
        engine.setScopeFps(settings.scopeFps)
        engine.setScopeSensitivity(settings.scopeSensitivity)
        engine.setScopeSmooth(settings.scopeSmooth)
        engine.setClockSize(settings.clockSize)
        engine.setAnimationColor(settings.animationColor)
        val selectedIdle = animationFromSelection()
            ?: animations.load(settings.idleAnimation)
            ?: firstAnimation()
        engine.setIdleAnimation(selectedIdle)
        engine.setRingOrigin(settings.ringOrigin)
        engine.setScopeBand(ScopeBand.fromId(settings.scopeBand))
        autoEnabled = settingsPrefs.getBoolean("auto_enabled", true)
        openIoSelected = settingsPrefs.getString("display_owner", "openio") != "stock"
        sdkStopRequested = settingsPrefs.getBoolean("sdk_stop_requested", false)
        autoDetection = settingsPrefs.getString("auto_detection", "media")?.takeIf { it in listOf("media", "sound") } ?: "media"
        silenceTimeoutMs = settingsPrefs.getInt("auto_silence_ms", 1000).coerceIn(100, 60000)
        soundStartMs = settingsPrefs.getInt("auto_start_ms", 1000).coerceIn(100, 60000)
        applySelectionConfig()
        if (!autoEnabled) engine.setMode(restoredMode())
        playback = PlaybackMonitor(this) { bluetooth.playing }
        playback.start()
        masterEnabled = settingsPrefs.getBoolean("master_enabled", true)
        micShare = settingsPrefs.getBoolean("mic_share", true)
        micPassthrough = settingsPrefs.getBoolean("mic_passthrough", true)
        // The screen switch is persisted separately from the render settings;
        // a master-off service restart must come back dark.
        engine.setScreenEnabled(settingsPrefs.getBoolean("screen_enabled", true))
        if (!masterEnabled) engine.setMode(QuasarMode.OFF)
        pluginHost = PluginHost(this, plugins, events, pluginLogs, apiToken(), pluginActions)
        pluginHost.start()
        pluginServices = PluginServiceRuntime(this, plugins, pluginLogs, apiToken())
        input = NativeInput(::onInputEvent)
        speaker = AudioTrackSink()
        recorder = VisualizerAudioSource(
            ::onAudioChunk,
            onLevel = { rms, at -> soundActivity.observe(rms, at) },
        )
        root = RootManager(this)
        standalone = StandaloneController(this)
        microphone = RootMicrophoneBridge.create(this)
        microphoneCapture = MicrophoneCapture(this, { microphone.status().active }) { samples -> mic.onChunk(samples) }

        scheduler = Executors.newScheduledThreadPool(4) { runnable ->
            Thread(runnable, "quasar-scheduler").apply { isDaemon = true }
        }
        worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "quasar-setup").apply { isDaemon = true }
        }
        toneExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "quasar-tone").apply { isDaemon = true }
        }
        systemVolume = SystemVolume(this,
            onChange = { change -> if (ownsDisplay) inputActions.onSystemVolumeChanged(change) },
            onEvent = { change -> if (ownsDisplay) inputActions.onVolumeEvent(change) },
        )
        inputActions = InputActions(settingsPrefs, inputActionsHost, systemVolume)
        frameScheduler = Executors.newSingleThreadScheduledExecutor { task ->
            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
                task.run()
            }, "openio-frames").apply { isDaemon = true }
        }
        feedbackWorker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "openio-input-feedback").apply { isDaemon = true }
        }
        microphoneGateWorker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "openio-mic-gate").apply { isDaemon = true }
        }
        eventWorker = Executors.newSingleThreadExecutor { task ->
            Thread(task, "openio-event-log").apply { isDaemon = true }
        }
        systemVolume.start()
        mediaAnimations = MediaAnimations(engine, animations, settingsPrefs, mediaWorker) { name, body ->
            emitEvent(name, body)
        }
        mediaAnimations.setMasterEnabled(masterEnabled && ownsDisplay)
        mediaAnimations.onPlaybackState(playback.currentState())

        http = HttpServer(HTTP_PORT, this, this)
        ipc = IpcServer(IPC_PORT, this)
        unixIpc = LocalIpcServer(LocalIpcServer.DEFAULT_NAME, this)
        pcmStream = PcmStreamServer(mic, PCM_PORT)

        http.start()
        ipc.start()
        unixIpc.start()
        pcmStream.start()

        emitEvent("service_start") {
            put("pid", android.os.Process.myPid())
        }

        frameScheduler.scheduleAtFixedRate(
            { runCatching { engine.tick(LocalTime.now()) }.onFailure { Log.w(TAG, "tick failed", it) } },
            0,
            250,
            TimeUnit.MILLISECONDS,
        )
        // The visualiser repaints from the PCM ring buffer on its own
        // cadence; AUDIO arrives in HAL-sized blocks and would otherwise cap
        // the panel at ~16 fps.
        frameScheduler.scheduleAtFixedRate(
            { runCatching { engine.scopeTick() }.onFailure { Log.w(TAG, "scope tick failed", it) } },
            0,
            10,
            TimeUnit.MILLISECONDS,
        )
        scheduler.scheduleWithFixedDelay({
            refreshMicrophoneSwitch()
            updateStatusCache()
            worker.execute {
                runCatching {
                    syncPhysicalMicrophone()
                }.onFailure { Log.w(TAG, "capture recovery failed", it) }
            }
        }, 2, 2, TimeUnit.SECONDS)
        captureScheduler.scheduleWithFixedDelay({
            runCatching { syncCaptureToMode() }.onFailure { Log.w(TAG, "output capture failed", it) }
        }, 0, 100, TimeUnit.MILLISECONDS)
        scheduler.scheduleWithFixedDelay({ maintenance() }, 15, 20, TimeUnit.SECONDS)
        scheduler.scheduleWithFixedDelay({
            runCatching { retryBootRootSetup() }.onFailure { Log.w(TAG, "boot root retry failed", it) }
        }, 5, 5, TimeUnit.SECONDS)
        displayLeaseTimer.scheduleWithFixedDelay({
            runCatching {
                val held = displayLease.session
                if (held != null && (held.restoring || held.revokeReason != null ||
                        SystemClock.elapsedRealtime() >= held.expiresAtMs)) synchronized(displayLock) {
                    recoverDisplayLease()
                    val pending = displayLease.session
                    if (pending?.revokeReason != null && !pending.restoring &&
                        SystemClock.elapsedRealtime() in nextRevokeMs until pending.expiresAtMs) {
                        notifyDisplayOwner()
                    }
                }
            }.onFailure { Log.w(TAG, "display lease recovery failed", it) }
        }, 250, 250, TimeUnit.MILLISECONDS)
        scheduler.scheduleWithFixedDelay(
            { runCatching { syncPlaybackState() }.onFailure { Log.w(TAG, "playback tick failed", it) } },
            200,
            100,
            TimeUnit.MILLISECONDS,
        )
        playback.stateListener = {
            runCatching { syncPlaybackState() }.onFailure { Log.w(TAG, "playback mode change failed", it) }
        }
        // inputActions.tick() clears the volume ring arc after idle time.
        scheduler.scheduleWithFixedDelay(
            {
                runCatching {
                    if (ownsDisplay) {
                        inputActions.tick()
                    }
                }.onFailure { Log.w(TAG, "media/input tick failed", it) }
            },
            4,
            1,
            TimeUnit.SECONDS,
        )

        worker.execute {
            animations.prepareFeedback()
            mediaAnimations.prepare()
            NativeStock.prepare(this, NativeStockFrames.DEFAULT_APK)
            setupRuntime()
            bluetooth.start()
            runCatching { pluginServices.start() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> worker.execute {
                synchronized(displayLock) {
                    pendingServiceStop = true
                    if (displayLease.session == null) stopSelf()
                    else requestDisplayLeaseRevocation("service_stopped")
                }
            }
            ACTION_FREEZE -> scheduler.execute { freezeSdk() }
            ACTION_UNFREEZE -> scheduler.execute { unfreezeSdk() }
            ACTION_RESTART_PIPELINE -> worker.execute { restartPipelineNow() }
            in DisplayIntents.actions -> displayLeaseTimer.execute {
                runCatching { handleDisplayIntent(intent!!) }
                    .onFailure { Log.w(TAG, "display intent failed", it) }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The service is intentionally sticky even if the setup activity is swiped away.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        bluetooth.close()
        serviceRunning = false
        instance = null
        displayLeaseTimer.shutdownNow()
        withRuntimeAndDisplay { cancelDisplayLease("service_stopped") }
        if (::systemVolume.isInitialized) runCatching { systemVolume.stop() }
        runCatching { scheduler.shutdownNow() }
        runCatching { frameScheduler.shutdownNow() }
        runCatching { captureScheduler.shutdownNow() }
        runCatching { feedbackWorker.shutdownNow() }
        runCatching { microphoneGateWorker.shutdownNow() }
        runCatching { mediaWorker.shutdownNow() }
        runCatching { worker.shutdownNow() }
        runCatching { toneExecutor.shutdownNow() }
        if (::pluginHost.isInitialized) runCatching { pluginHost.stop() }
        if (::pluginServices.isInitialized) runCatching { pluginServices.stop() }
        if (::playback.isInitialized) runCatching { playback.stop() }
        runCatching { http.stop() }
        runCatching { ipc.stop() }
        runCatching { unixIpc.stop() }
        runCatching { pcmStream.stop() }
        runCatching { mic.close() }
        synchronized(captureLock) { runCatching { recorder.stop() } }
        if (::microphoneCapture.isInitialized) runCatching { microphoneCapture.close() }
        runCatching { speaker.stop() }
        if (::microphone.isInitialized) runCatching { microphone.release() }
        runCatching { input.stop() }
        runCatching { display.stop() }
        if (::root.isInitialized) runCatching { root.releaseSdkDisplay() }
        if (::standalone.isInitialized) runCatching { standalone.release() }

        ownsDisplay = false
        emitEvent("service_stop")
        if (::events.isInitialized) events.close()
        if (::eventWorker.isInitialized) eventWorker.shutdownNow()
        runCatching { wakeLock?.release() }
        wakeLock = null
        stopForeground(true)
        stopSelf()
        Log.i(TAG, "service destroyed")
        super.onDestroy()
    }

    // ---------------------------------------------------------------- setup

    private fun refreshRootAccess(): Boolean {
        val probe = root.checkRoot()
        rootAvailable = probe.isRoot
        rootSpawnFailed = !probe.started
        rootError = when {
            rootAvailable -> null
            !probe.started -> probe.output
            probe.timedOut -> "su timed out while checking uid: ${probe.output}".trimEnd()
            else -> "su exited ${probe.exitCode} without root: ${probe.output}".trimEnd()
        }
        selinux = if (rootAvailable) runCatching { root.selinux() }.getOrDefault("unknown") else "unknown"
        if (!rootAvailable) rootRuntimePrepared = false
        emitEvent("setup") {
            put("step", "root")
            put("ok", rootAvailable)
            put("selinux", selinux)
            put("error", rootError ?: JSONObject.NULL)
        }
        return rootAvailable
    }

    private fun prepareRootRuntime(): Boolean {
        val prepared = root.prepareRuntime(packageName)
        rootRuntimePrepared = prepared.ok
        emitEvent("setup") {
            put("step", "runtime")
            put("ok", prepared.ok)
            put("detail", prepared.message.take(600))
        }
        if (prepared.ok) {
            restoreLegacyMicrophonePolicy()
        } else {
            controllerError = prepared.message.ifBlank { "Не удалось подготовить доступ к экрану и вводу" }
        }
        return prepared.ok
    }

    /** Reconcile the persisted autostart choice with the files on /odm. */
    private fun refreshAutostartLocked() {
        autostartInstalled = root.isAutostartInstalled()
        if (autostartEnabled && !autostartInstalled) {
            val installed = root.installAutostart()
            autostartInstalled = installed.ok
            emitEvent("setup") {
                put("step", "autostart")
                put("ok", installed.ok)
                put("detail", installed.output.takeLast(1200))
            }
        } else if (!autostartEnabled && autostartInstalled) {
            // Honour the persisted "autostart off" state even if an
            // older build left the rc/launcher behind.
            runCatching { root.removeAutostart() }
            autostartInstalled = false
        }
    }

    private fun setupRuntime(): Unit = withRuntimeAndDisplay {
        try {
            controllerError = null
            refreshRootAccess()

            if (rootAvailable) {
                prepareRootRuntime()
                refreshAutostartLocked()
                if (sdkStopRequested) {
                    val stopped = standalone.acquire()
                    if (!stopped.ok) controllerError = stopped.output
                }
                updateSdkCache()
                // Keep the launcher alias enabled: hiding it makes the app
                // impossible to start from the station UI if the service dies.
            } else {
                controllerError = rootError
                emitEvent("setup_error") { put("error", rootError ?: "root unavailable") }
            }

            if (root.hasSdkDisplayLoss()) {
                openIoSelected = false
                controllerError = root.displayLossReason() ?: "Потеряно управление экраном штатного io"
                settingsPrefs.edit().putString("display_owner", "stock").apply()
            }
            if (openIoSelected) {
                if (!rootAvailable) {
                    // KernelSU Next may still be starting on a cold boot. Keep
                    // the persisted choice instead of turning it into a stock
                    // fallback; retryBootRootSetup() finishes setup once su appears.
                    if (ownsDisplay || displayStarted || inputStarted || displayReleasePending) {
                        releaseDisplay(forceOutputClose = true)
                    }
                } else if (!acquireDisplay()) {
                    openIoSelected = false
                    settingsPrefs.edit().putString("display_owner", "stock").apply()
                }
            } else releaseDisplay()
            if (!ownsDisplay) updateMicrophoneMute(input.microphoneMuted(), animate = false)
            // Output is opened on demand only (see playTone): an AudioTrack
            // that stays open for the whole service lifetime conflicts with
            // the loopback capture in the vendor HAL. audioOutStarted tracks
            // the real state of the sink.
            audioOutStarted = speaker.isStarted()
            updateNotification()
            updateStatusCache()
            emitEvent("ready") {
                put("display", displayStarted)
                put("input", inputStarted)
                put("audio_in", audioInStarted)
                put("audio_out", audioOutStarted)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "setup failed", e)
            emitEvent("setup_error") { put("error", e.message ?: e.javaClass.simpleName) }
        } finally {
            setupFinished = true
        }
    }

    /**
     * A cold boot can start this service before KernelSU Next publishes su.
     * Finish the interrupted setup once the binary appears, without asking the
     * user to press anything. A started su is never replayed in the background.
     */
    private fun retryBootRootSetup() {
        if (!BootRootRetryPolicy.shouldAttempt(
                nowMs = SystemClock.elapsedRealtime(),
                startedAtMs = startedAt,
                rootAvailable = rootAvailable,
                spawnFailed = rootSpawnFailed,
                setupFinished = setupFinished,
                pendingStop = pendingServiceStop,
                serviceRunning = serviceRunning,
            )
        ) return
        val probe = root.checkRoot()
        if (!probe.isRoot) {
            rootSpawnFailed = !probe.started
            return
        }
        if (rootAvailable) return
        Log.i(TAG, "KernelSU became available after boot; completing setup")
        setupRuntime()
    }

    private fun restartPipelineNow(): Unit = withRuntimeAndDisplay {
        if (displayLease.session != null) {
            pendingPipelineRestart = true
            requestDisplayLeaseRevocation("pipeline_restarted")
            return@withRuntimeAndDisplay
        }
        pendingPipelineRestart = false
        synchronized(captureLock) {
            runCatching { input.stop() }
            runCatching { recorder.stop() }
            runCatching { speaker.stop() }
            runCatching { display.stop() }
            displayStarted = false
            inputStarted = false
            audioInStarted = false
            audioOutStarted = false
            setupRuntime()
        }
    }

    private fun maintenance(): Unit = synchronized(runtimeLock) {
        if (rootAvailable || displayReleasePending) {
            runCatching {
                updateSdkCache()
                if (sdkStopRequested && !sdkStopGuardRunning) {
                    standalone.acquire()
                    updateSdkCache()
                }
                synchronized(displayLock) {
                    if (ownsDisplay && !displayGuarded()) {
                        controllerError = sdkDisplayMessage.ifBlank { "Потеряно управление экраном штатного io" }
                        openIoSelected = false
                        settingsPrefs.edit().putString("display_owner", "stock").apply()
                        releaseDisplay(forceOutputClose = true)
                        emitEvent("controller") { put("controller", "stock"); put("ok", false); put("error", controllerError) }
                    } else if (displayReleasePending) {
                        releaseDisplay(forceOutputClose = true)
                    }
                }
                if (ownsDisplay && !displayReleasePending) {
                    root.refreshRemoteAccess()
                    applyMicrophoneRoute()
                }
                updateNotification()
            }.onFailure { Log.w(TAG, "maintenance failed", it) }
        }
    }

    private fun updateSdkCache(): Boolean {
        val state = runCatching { root.sdkDisplayState() }.getOrNull() ?: return false
        val stopped = if (sdkStopRequested) standalone.status() else null
        val owner = android.os.Process.myPid()
        synchronized(displayLock) {
            sdkRunning = state.running
            sdkFrozen = state.stopped
            sdkPids = state.pids
            sdkDisplaySuppressed = state.suppressed
            sdkGuardRunning = state.guardRunning
            sdkDisplayMessage = state.message
            sdkStopGuardRunning = stopped?.ok == true && stopped.output.contains("STANDALONE guard=1") &&
                "owner=$owner" in stopped.output.trim().split(' ')
            checkedGuard = GuardProcess.fromStatus(if (sdkStopGuardRunning) stopped!!.output else state.message, owner)
        }
        return true
    }

    private fun leaseGuardReady(): Boolean {
        if (!displayGuarded() || root.hasSdkDisplayLoss()) return false
        if (checkedGuard?.running() == true) return true
        // Older helpers and platforms with restricted /proc need the full probe.
        return updateSdkCache() && displayGuarded() && !root.hasSdkDisplayLoss() && checkedGuard?.running() != false
    }

    // ---------------------------------------------------------- screen state

    private inner class DisplayOwnerWatch(private val endpoint: IBinder) : DisplayLease.OwnerWatch, IBinder.DeathRecipient {
        override fun link() = try {
            endpoint.linkToDeath(this, 0)
            true
        } catch (_: RemoteException) { false }

        override fun unlink() {
            // Binder may have already removed this recipient when delivering death.
            try { endpoint.unlinkToDeath(this, 0) } catch (_: NoSuchElementException) { }
        }

        override fun binderDied() {
            try {
                displayLeaseTimer.execute {
                    synchronized(displayLock) {
                        val result = displayLease.ownerDied(this) ?: return@synchronized
                        // Sending the PendingIntent would launch a fresh process for an obsolete dialog.
                        displayLeaseReply = null
                        Log.i(TAG, "display owner died, restoring outputs")
                        if (result.ok) finishDisplayLease(result)
                    }
                }
            } catch (_: RejectedExecutionException) { /* Service shutdown cancels the lease. */ }
        }
    }

    @Suppress("DEPRECATION")
    private fun handleDisplayIntent(intent: Intent): Unit = synchronized(displayLock) {
        val reply = intent.getParcelableExtra<PendingIntent>(DisplayIntents.REPLY)
        val requestId = intent.getStringExtra(DisplayIntents.REQUEST_ID)?.take(128)
        val owner = intent.getStringExtra(DisplayIntents.OWNER).orEmpty()
        val token = intent.getStringExtra(DisplayIntents.TOKEN).orEmpty()
        if (!DisplayLease.validOwner(owner) || (reply != null && reply.creatorPackage != owner)) {
            sendDisplayReply(reply, requestId, false, "invalid_owner")
            return
        }
        if (intent.action != DisplayIntents.QUERY && !DisplayLease.validToken(token)) {
            sendDisplayReply(reply, requestId, false, "invalid_token")
            return
        }
        recoverDisplayLease()
        when (intent.action) {
            DisplayIntents.ACQUIRE -> {
                val ack = intent.getBooleanExtra("acknowledge_revoke", false)
                if (ack && reply == null) return // A two-phase grant requires a callback.
                val watch = intent.extras?.getBinder(DisplayIntents.OWNER_LIFETIME)?.let { DisplayOwnerWatch(it) }
                val result = acquireExternalDisplay(owner, token, ack, intent.getBooleanExtra("keep_screen", false), watch)
                if (result.ok && reply != null) displayLeaseReply = reply to requestId
                sendDisplayReply(reply, requestId, result.ok, result.reason)
                updateStatusCache()
            }
            DisplayIntents.RELEASE -> {
                val result = displayLease.release(owner, token)
                if (result.ok) finishDisplayLease(result)
                sendDisplayReply(reply, requestId, result.ok, result.reason)
            }
            DisplayIntents.QUERY -> sendDisplayReply(reply, requestId, true, "status")
        }
    }

    private fun acquireExternalDisplay(
        owner: String, token: String, acknowledgeRevoke: Boolean = false, keepScreen: Boolean = false,
        watch: DisplayLease.OwnerWatch? = null,
    ): DisplayLease.Result {
        if (!serviceRunning || pendingServiceStop || pendingPipelineRestart || !ownsDisplay || !openIoSelected || !displayGuarded()) {
            return DisplayLease.Result(false, "not_openio", displayLease.session)
        }
        // Handoff keeps the existing guard, input, audio and microphone route.
        if (!leaseGuardReady()) {
            return DisplayLease.Result(false, "guard_unavailable", displayLease.session)
        }
        val result = displayLease.acquire(owner, token, acknowledgeRevoke, keepScreen, watch)
        if (result.reason == "acquired") {
            displayReturned = CountDownLatch(1)
            mediaAnimations.setMasterEnabled(false)
            engine.stopOverlayAnimation()
            emitDisplayLease("acquired", result.session)
        }
        return result
    }

    override fun setDisplayLease(action: String): String = synchronized(displayLock) {
        recoverDisplayLease()
        val held = displayLease.session
        val result = when (action) {
            "acquire" -> acquireExternalDisplay("web-panel", if (held?.owner == "web-panel") held.token else UUID.randomUUID().toString())
            "release" -> requestDisplayLeaseRevocation("web_return")
            else -> DisplayLease.Result(false, "invalid_action", held)
        }
        updateStatusCache()
        JSONObject().put("ok", result.ok).put("reason", result.reason)
            .put("error", if (result.ok) JSONObject.NULL else when (result.reason) {
                "busy" -> "Экран и кольцо уже переданы приложению"
                "not_openio" -> "Сначала выберите управление OpenIO"
                "restore_failed" -> "Не удалось вернуть экран и кольцо. Повторите попытку"
                "guard_unavailable" -> "Защита от штатного io недоступна"
                else -> "Не удалось изменить передачу экрана и кольца"
            }).put("external", displayLeaseStatus()).toString()
    }

    private fun restoreLeasedOutputs(): Boolean {
        // An emergency return to stock closes the suspended gate without ever reopening it.
        if (displayReleasePending && !openIoSelected) return true
        if (!serviceRunning || !ownsDisplay || !openIoSelected) return false
        if (!leaseGuardReady()) return false
        // Finish expired feedback while outputs are still suspended, then
        // repaint the current selected mode with the saved brightness/switches.
        engine.tick(LocalTime.now())
        engine.frameTick()
        if (!display.resumeOutputs()) return false
        displayStarted = true
        mediaAnimations.setMasterEnabled(masterEnabled)
        engine.repaintOutputs()
        return true
    }

    private fun displayLeaseStatus(held: DisplayLease.Session? = displayLease.session): JSONObject =
        JSONObject().put("active", held != null)
            .put("owner", held?.owner ?: JSONObject.NULL)
            .put("outputs", JSONArray(listOf("screen", "ring")))
            .put("timeout_ms", DisplayLease.TIMEOUT_MS)
            .put("expires_at_elapsed_ms", held?.expiresAtMs ?: JSONObject.NULL)
            .put("remaining_ms", held?.let { maxOf(0L, it.expiresAtMs - SystemClock.elapsedRealtime()) } ?: 0L)
            .put("revocation_requested", held?.revokeReason != null)
            .put("suspended", display.outputsSuspended)

    private fun displayStatus(): JSONObject = displayLease.snapshot { held ->
        JSONObject().put("started", displayStarted).put("info", display.info())
            .put("metrics", JSONObject(display.metrics())).put("external", displayLeaseStatus(held))
    }

    private fun sendDisplayReply(reply: PendingIntent?, requestId: String?, ok: Boolean, reason: String) {
        if (reply == null) return
        val held = displayLease.session
        val result = Intent(DisplayIntents.RESULT)
            .putExtra("api_version", 1).putExtra("ok", ok).putExtra("reason", reason)
            .putExtra(DisplayIntents.REQUEST_ID, requestId)
            .putExtra("active", held != null).putExtra(DisplayIntents.OWNER, held?.owner)
            .putExtra("timeout_ms", DisplayLease.TIMEOUT_MS)
            .putExtra("expires_at_elapsed_ms", held?.expiresAtMs ?: 0L)
            .putExtra("remaining_ms", held?.let { maxOf(0L, it.expiresAtMs - SystemClock.elapsedRealtime()) } ?: 0L)
            .putExtra("sdk_guarded", displayGuarded())
        runCatching { reply.send(this, if (ok) 0 else 1, result) }
            .onFailure { Log.w(TAG, "display callback unavailable", it) }
    }

    private fun recoverDisplayLease() {
        displayLease.expire()?.let { if (it.ok) finishDisplayLease(it) }
    }

    private fun finishDisplayLease(result: DisplayLease.Result) {
        val callback = displayLeaseReply
        displayLeaseReply = null
        val reason = if (result.reason == "released") result.session?.revokeReason ?: "released" else result.reason
        displayReturned.countDown()
        emitDisplayLease(if (reason in listOf("released", "expired", "web_return")) result.reason else "revoked", result.session)
        // The original acquisition callback receives the terminal event too.
        sendDisplayReply(callback?.first, callback?.second, result.ok, reason)
        updateStatusCache()
        if (!serviceRunning) return
        when {
            pendingServiceStop -> stopSelf()
            displayReleasePending -> worker.execute { withRuntimeAndDisplay {
                if (displayReleasePending) releaseDisplay(forceOutputClose = true)
            } }
            pendingPipelineRestart -> worker.execute { restartPipelineNow() }
        }
    }

    /** Notify the external writer first; its release request is the close acknowledgement. */
    private fun requestDisplayLeaseRevocation(reason: String): DisplayLease.Result {
        val result = displayLease.requestRevocation(reason)
        if (result.ok && result.session != null) {
            if (result.reason == "revocation_requested") notifyDisplayOwner() else finishDisplayLease(result)
        }
        return result
    }

    private fun notifyDisplayOwner() {
        nextRevokeMs = SystemClock.elapsedRealtime() + 1_000L
        val callback = displayLeaseReply ?: return
        sendDisplayReply(callback.first, callback.second, true, "revoke_requested")
    }

    /** Wait outside runtimeLock and off the intent worker so RELEASE can run. */
    private inline fun afterDisplayReturn(reason: String, change: () -> Boolean): Boolean {
        val returned = withRuntimeAndDisplay {
            if (displayLease.session != null && !requestDisplayLeaseRevocation(reason).ok) return false
            if (displayLease.session == null) return change()
            displayReturned
        }
        if (!returned.await(5, TimeUnit.SECONDS)) return false
        return withRuntimeAndDisplay {
            serviceRunning && !pendingServiceStop && displayLease.session == null && change()
        }
    }

    private fun emitDisplayLease(event: String, held: DisplayLease.Session?) {
        emitEvent("display_lease") {
            put("state", event)
            put("owner", held?.owner ?: JSONObject.NULL)
            put("outputs", JSONArray(listOf("screen", "ring")))
            put("expires_at_elapsed_ms", held?.expiresAtMs ?: 0L)
        }
    }

    private fun cancelDisplayLease(reason: String) {
        val held = displayLease.cancel() ?: return
        finishDisplayLease(DisplayLease.Result(true, reason, held))
    }

    private fun loadScreenState() {
        clockEnabled = settingsPrefs.getBoolean("feature_clock", true)
        visualizerEnabled = settingsPrefs.getBoolean("feature_visualizer", true)
        animationEnabled = settingsPrefs.getBoolean("feature_animation", true)
        ringPatternsEnabled = settingsPrefs.getBoolean("feature_ring", true)
        selectedClock = settingsPrefs.getString("selected_clock", null)
            ?.takeIf { it.isNotBlank() }
            ?: defaultSelection(ProviderType.CLOCK)
        selectedVisualizer = settingsPrefs.getString("selected_visualizer", null)
            ?.takeIf { it.isNotBlank() }
            ?: defaultSelection(ProviderType.VISUALIZER)
        val idlePref = settingsPrefs.getString("idle_animation", null)
        selectedAnimation = settingsPrefs.getString("selected_animation", null)
            ?.takeIf { it.isNotBlank() }
            ?: providerKeyForIdle(idlePref)
            ?: defaultSelection(ProviderType.ANIMATION)
        selectedRing = settingsPrefs.getString("selected_ring", null)?.takeIf { it.isNotBlank() }
    }

    private fun defaultSelection(type: ProviderType): String? =
        plugins.enabledProviders(type).firstOrNull()?.key

    /** Persists one screen slot, removing the key when there is no choice. */
    private fun persistSelection(key: String, value: String?) {
        val editor = settingsPrefs.edit()
        if (value.isNullOrBlank()) editor.remove(key) else editor.putString(key, value)
        editor.apply()
    }

    /**
     * Forgets selections that were just disabled. Without touching prefs the
     * next service start would resurrect the disabled provider, so every
     * affected `selected_*` key is rewritten (or removed).
     */
    private fun dropSelection(predicate: (String) -> Boolean) {
        if (selectedClock?.let(predicate) == true) {
            selectedClock = null
            persistSelection("selected_clock", null)
        }
        if (selectedVisualizer?.let(predicate) == true) {
            selectedVisualizer = null
            persistSelection("selected_visualizer", null)
        }
        if (selectedAnimation?.let(predicate) == true) {
            selectedAnimation = null
            persistSelection("selected_animation", null)
        }
        if (selectedRing?.let(predicate) == true) {
            selectedRing = null
            persistSelection("selected_ring", null)
            clearRingPattern()
        }
    }

    private fun ensureSelections() {
        var animationChanged = false
        if (selectedClock?.let { plugins.locate(it) } == null) {
            selectedClock = defaultSelection(ProviderType.CLOCK)
            persistSelection("selected_clock", selectedClock)
        }
        if (selectedVisualizer?.let { plugins.locate(it) } == null) {
            selectedVisualizer = defaultSelection(ProviderType.VISUALIZER)
            persistSelection("selected_visualizer", selectedVisualizer)
        }
        if (selectedAnimation?.let { plugins.locate(it) } == null) {
            selectedAnimation = defaultSelection(ProviderType.ANIMATION)
            persistSelection("selected_animation", selectedAnimation)
            animationChanged = true
        }
        if (selectedRing?.let { plugins.locate(it) } == null) {
            selectedRing = null
            persistSelection("selected_ring", null)
        }
        if (animationChanged) {
            animationFromSelection()?.let { engine.setIdleAnimation(it) }
        }
        applySelectionConfig()
    }

    private fun providerKeyForIdle(idle: String?): String? {
        if (idle.isNullOrBlank()) return null
        return plugins.enabledProviders(ProviderType.ANIMATION).firstOrNull { located ->
            val resource = located.provider.resource ?: return@firstOrNull false
            resource == "builtin:anim/$idle" || resource == idle || resource.endsWith("/$idle")
        }?.key
    }

    private fun animationFromSelection(): GifAnimation? {
        val key = selectedAnimation ?: return null
        val located = plugins.locate(key) ?: return null
        return animationFromProvider(located)
    }

    private fun animationFromProvider(located: PluginStore.Located): GifAnimation? {
        val resource = located.provider.resource ?: return null
        return if (resource.startsWith("builtin:")) {
            animations.load(resource.removePrefix("builtin:"))
        } else {
            val bytes = plugins.open(located.pack.id, resource) ?: return null
            animations.loadBytes("${located.pack.id}/$resource", bytes)
        }
    }

    private fun firstAnimation(): GifAnimation? {
        val located = plugins.enabledProviders(ProviderType.ANIMATION).firstOrNull() ?: return null
        return animationFromProvider(located)
    }

    /** Restores selected resources; runtime settings remain the user's saved values. */
    private fun applySelectionConfig() {
        // Provider defaults are applied only when a provider is explicitly
        // selected/configured. Reapplying them at startup or on every auto
        // transition would overwrite clock size, FPS and sensitivity.
        selectedVisualizer?.let { plugins.locate(it) }?.provider?.builtin
            ?.let { SpectrogramStyle.fromBuiltin(it) }?.let { engine.setScopeStyle(it) }
        selectedAnimation?.let { key ->
            plugins.locate(key)?.let { located ->
                animationFromProvider(located)?.let { engine.setIdleAnimation(it) }
            }
        }
        selectedRing?.let { key ->
            if (ringPatternsEnabled) {
                plugins.locate(key)?.let { located ->
                    located.provider.resource?.let { playRingResource(located.pack.id, it, true) }
                }
            }
        }
    }

    private fun restoredMode(): QuasarMode {
        val stored = settingsPrefs.getString("last_mode", null)
        val mode = QuasarMode.fromId(stored) ?: QuasarMode.CLOCK
        return when {
            mode == QuasarMode.ANIMATION && (!animationEnabled || !engine.hasIdleAnimation) -> fallbackMode()
            mode == QuasarMode.OSCILLOSCOPE && !visualizerEnabled -> fallbackMode()
            mode == QuasarMode.CLOCK && !clockEnabled -> fallbackMode()
            mode == QuasarMode.CUSTOM || mode == QuasarMode.TEST -> QuasarMode.CLOCK
            mode == QuasarMode.AUTO -> QuasarMode.CLOCK
            else -> mode
        }
    }

    private fun fallbackMode(): QuasarMode = when {
        clockEnabled -> QuasarMode.CLOCK
        animationEnabled && engine.hasIdleAnimation -> QuasarMode.ANIMATION
        visualizerEnabled -> QuasarMode.OSCILLOSCOPE
        else -> QuasarMode.OFF
    }

    private fun apiToken(): String {
        val existing = settingsPrefs.getString("api_token", null)
        if (!existing.isNullOrBlank()) return existing
        val fresh = UUID.randomUUID().toString().replace("-", "")
        settingsPrefs.edit().putString("api_token", fresh).apply()
        return fresh
    }

    // ---------------------------------------------------------------- input

    private fun onInputEvent(event: InputEvent) {
        // Rotary volume has bounded work of its own; slow setup or event clients
        // must not turn a burst into delayed volume commands and screen frames.
        if (::inputActions.isInitialized && ownsDisplay && inputActions.onVolumeKey(event)) return
        if (event.device == "event0" && event.type == 5 && event.code == 14) {
            // Feedback must precede route reconciliation, which can take
            // seconds. The HAL also checks the actual hardware switch itself.
            val muted = event.value != 0
            publishMicrophoneMute(muted, animate = true)
            worker.execute { updateMicrophoneMute(input.microphoneMuted(), animate = false) }
        }
        emitEvent(event.key.eventName) {
            put("type", "input")
            put("key", event.key.eventName)
            put("device", event.device)
            put("code", event.code)
            put("value", event.value)
        }
        if (event.device == "event0" && event.type == 5 && event.code == 14) {
            return
        }
        // Mapped actions run on the worker thread: the input thread must stay
        // responsive, and some actions (root shell keyevents) take longer.
        if (::inputActions.isInitialized && ownsDisplay) {
            if (event.key == InputKey.ALICE) {
                val target = inputActions.aliceTarget()
                if (target != null) {
                    scheduler.execute { if (ownsDisplay) launchAliceTarget(target, "button") }
                    return
                }
            }
            worker.execute { if (ownsDisplay) inputActions.onKey(event) }
        }
    }

    private fun refreshMicrophoneSwitch() {
        if (!::input.isInitialized || worker.isShutdown) return
        worker.execute {
            val muted = input.microphoneMuted()
            // Retry stock cleanup even if an earlier unmute failed with the same switch state.
            if (muted != microphoneMuted || !ownsDisplay) updateMicrophoneMute(muted, animate = false)
        }
    }

    private fun updateMicrophoneMute(muted: Boolean?, animate: Boolean): Unit = synchronized(runtimeLock) {
        publishMicrophoneMute(muted, animate)
        applyMicrophoneRoute()
    }

    private fun publishMicrophoneMute(muted: Boolean?, animate: Boolean) = synchronized(microphoneFeedbackLock) {
        val changed = microphoneMuted != muted
        microphoneMuted = muted
        if (::microphoneGateWorker.isInitialized && !microphoneGateWorker.isShutdown) microphoneGateWorker.execute {
            // Sample when this task runs: a rapid unmute/mute must never replay
            // an old unmute after the physical switch has been pressed again.
            val result = microphone.mirrorHardwareMute(ownsDisplay && rootAvailable, input.microphoneMuted())
            if (!result.ok) Log.w(TAG, "hardware microphone gate: ${result.message}")
        }
        if (::feedbackWorker.isInitialized && !feedbackWorker.isShutdown) feedbackWorker.execute {
            if (ownsDisplay && ::inputActions.isInitialized && muted != null) {
                inputActions.onMicrophoneMuteChanged(muted, animate && changed)
            }
        }
        if (changed) emitEvent("mic_mute") { put("muted", muted ?: JSONObject.NULL) }
    }

    private fun onAudioChunk(chunk: AudioChunk) {
        engine.onAudioChunk(chunk)
    }

    // ----------------------------------------------------------- ControlApi

    override fun bluetoothJson() = bluetooth.inspect()

    override fun setBluetooth(mode: String?, receiverName: String?, senderName: String?, pair: Boolean) =
        bluetooth.change(mode, receiverName, senderName, pair)

    override fun statusJson(): String {
        val micState = microphone.status()
        val micCaptureActive = ::microphoneCapture.isInitialized && microphoneCapture.isRunning
        val micCaptureError = if (::microphoneCapture.isInitialized) microphoneCapture.lastError else null
        val status = JSONObject()
            .put("ok", true)
            .put("package", packageName)
            .put("version", BuildConfig.VERSION_NAME)
            .put("uptime_ms", SystemClock.elapsedRealtime() - startedAt)
            .put("root", rootAvailable)
            .put("root_error", rootError ?: JSONObject.NULL)
            .put("bluetooth", bluetooth.status())
            .put("selinux", selinux)
            .put("mode", if (autoEnabled) "auto" else engine.mode.id)
            .put("mode_effective", engine.mode.id)
            .put("mode_title", if (autoEnabled) "Авто" else engine.mode.title)
            .put(
                "render",
                JSONObject()
                    .put("ring_color", RendererConfig.hex(engine.ringColor))
                    .put("ring_enabled", engine.ringEnabled)
                    .put("clock_ring_enabled", engine.clockRingEnabled)
                    .put("visualizer_ring_enabled", engine.visualizerRingEnabled)
                    .put("screen_brightness", engine.screenBrightness)
                    .put("ring_brightness", engine.ringBrightness)
                    .put("ring_spectrum", engine.ringSpectrum)
                    .put("ring_size", 24)
                    .put("ring_direction", "clockwise")
                    .put("scope_fps", engine.scopeFps)
                    .put("scope_fps_actual", engine.scopeFpsActual)
                    .put("scope_max_fps", QuasarEngine.MAX_SCOPE_FPS)
                    .put("scope_sensitivity", engine.scopeSensitivity.toDouble())
                    .put("scope_min_sensitivity", OscilloscopeRenderer.MIN_SENSITIVITY.toDouble())
                    .put("scope_max_sensitivity", OscilloscopeRenderer.MAX_SENSITIVITY.toDouble())
                    .put("scope_smooth", engine.scopeSmoothMs)
                    .put("scope_smooth_max", OscilloscopeRenderer.MAX_SMOOTH_MS)
                    .put("scope_band", engine.scopeBand.id)
                    .put("scope_style", engine.scopeStyle.id)
                    .put("scope_active_style", engine.activeScopeStyle.id)
                    .put("stock_renderer", if (NativeStock.isReady) "native" else "portable")
                    .put("vinyl", engine.vinylState?.let { state ->
                        JSONObject().put("measuring", state.measuring)
                            .put("bpm", state.bpm ?: JSONObject.NULL)
                            .put("rpm", state.rpm).put("zoom", state.zoom).put("beats", state.beats)
                    } ?: JSONObject.NULL)
                    .put(
                        "scope_bands",
                        JSONArray(
                            ScopeBand.entries.map {
                                JSONObject().put("id", it.id).put("title", it.title)
                            },
                        ),
                    )
                    .put("ring_origin", engine.ringOrigin)
                    .put("capture_rate", recorder.captureRate)
                    .put("capture_rate_max", RendererConfig.MAX_CAPTURE_RATE)
                    .put("clock_size", engine.clockSize.name.lowercase())
                    .put("clock_sizes", JSONArray(arrayOf("large", "middle", "small")))
                    .put("animation_color", RendererConfig.hex(engine.animationColor)),
            )
            .put(
                "animation",
                JSONObject()
                    .put("idle", settingsPrefs.getString("idle_animation", null) ?: JSONObject.NULL)
                    .put("idle_loaded", engine.hasIdleAnimation)
                    .put("overlay", engine.overlayVisible)
                    .put("selected", selectedAnimation ?: JSONObject.NULL),
            )
            .put(
                "ring",
                JSONObject()
                    .put("pattern", lastRingPatternKey ?: JSONObject.NULL)
                    .put("has_pattern", engine.hasRingPattern),
            )
            .put(
                "auto",
                JSONObject()
                    .put("enabled", autoEnabled)
                    .put("detection", autoDetection)
                    .put("silence_ms", silenceTimeoutMs)
                    .put("start_ms", soundStartMs)
                    .put("sound_for_ms", soundActivity.soundForMs(SystemClock.elapsedRealtime()))
                    .put("signal_rms", soundActivity.rms(SystemClock.elapsedRealtime()))
                    .put("silence_for_ms", soundActivity.silenceForMs(SystemClock.elapsedRealtime()) ?: JSONObject.NULL)
                    .put("playing", autoPlaying)
                    .put("effective", engine.mode.id)
                    .put("pending", JSONObject.NULL)
                    .put("packages", JSONArray(autoPackages)),
            )
            .put(
                "plugins",
                JSONObject()
                    .put("count", plugins.packs().size)
                    .put("providers", plugins.packs().sumOf { it.providers.size })
                    .put("user", plugins.packs().count { !it.builtin })
                    .put("errors", plugins.packs().count { it.error != null })
                    .put("active_ring", lastRingPatternKey ?: JSONObject.NULL)
                    .put("enabled_packs", plugins.packs().count { plugins.isPackEnabled(it.id) }),
            )
            .put(
                "mods",
                JSONObject()
                    .put("count", plugins.packs().size)
                    .put("items", plugins.packs().sumOf { it.items.size })
                    .put(
                        "by_kind",
                        JSONObject().apply {
                            for (kind in ModItemKind.entries) {
                                put(kind.id, plugins.packs().sumOf { it.items(kind).size })
                            }
                        },
                    )
                    .put("user", plugins.packs().count { !it.builtin })
                    .put("errors", plugins.packs().count { it.error != null })
                    .put("active_ring", lastRingPatternKey ?: JSONObject.NULL)
                    .put("enabled_mods", plugins.packs().count { plugins.isPackEnabled(it.id) }),
            )
            .put(
                "selection",
                JSONObject()
                    .put("clock", selectedClock ?: JSONObject.NULL)
                    .put("visualizer", selectedVisualizer ?: JSONObject.NULL)
                    .put("animation", selectedAnimation ?: JSONObject.NULL)
                    .put("ring", selectedRing ?: JSONObject.NULL),
            )
            .put(
                "features",
                JSONObject()
                    .put("clock", clockEnabled)
                    .put("visualizer", visualizerEnabled)
                    .put("animation", animationEnabled)
                    .put("ring", ringPatternsEnabled),
            )
            .put("services", servicesJson())
            .put("keep_sdk_frozen", ownsDisplay && sdkFrozen)
            .put(
                "autostart",
                JSONObject()
                    .put("enabled", autostartEnabled)
                    .put("installed", autostartInstalled),
            )
            .put(
                "sdk",
                JSONObject()
                    .put("running", sdkRunning)
                    .put("frozen", sdkFrozen)
                    .put("display_suppressed", sdkDisplaySuppressed)
                    .put("guard_running", sdkGuardRunning)
                    .put("stop_requested", sdkStopRequested)
                    .put("stop_watchdog_running", sdkStopGuardRunning)
                    .put("display_message", sdkDisplayMessage)
                    .put("pids", JSONArray(sdkPids)),
            )
            .put("display", displayStatus())
            .put("input", JSONObject().put("started", inputStarted))
            .put("takeover", ownsDisplay && displayGuarded())
            .put("controller", if (openIoSelected) "openio" else "stock")
            .put("controller_error", controllerError ?: JSONObject.NULL)
            .put(
                "audio",
                JSONObject()
                    .put("capture", recorder.isRunning)
                    .put("capture_pending", wantsCapture() && !recorder.isRunning)
                    .put("capture_source", recorder.source)
                    .put("playback_state", playback.currentState().name.lowercase())
                    .put("playback_state_source", playback.stateSource)
                    .put("session_observer_active", playback.sessionObserverActive)
                    .put("output", speaker.isStarted())
                    .put("volume", systemVolume.normalized().toDouble())
                    .put("volume_level", systemVolume.level())
                    .put("volume_max", systemVolume.max())
                    .put("volume_frame", engine.volumeFeedbackFrameIndex ?: JSONObject.NULL)
                    .put("volume_feedback_source", engine.volumeFeedbackSource ?: JSONObject.NULL)
                    .put("input_error", recorder.lastError ?: "")
                    .put("output_error", speaker.lastError ?: ""),
            )
            .put(
                "mic",
                JSONObject()
                    .put("rms", mic.rms())
                    .put("samples", mic.size())
                    .put("sample_rate", 16_000)
                    .put("channels", 1)
                    .put("passthrough", micPassthrough)
                    .put("active", micCaptureActive)
                    .put("route_active", micState.active)
                    .put("capture_active", micCaptureActive)
                    .put("state", if (micCaptureActive) "active" else micCaptureError?.let { "error" } ?: micState.state)
                    .put("system_muted", micState.systemMuted ?: JSONObject.NULL)
                    .put("error", micCaptureError ?: micState.error ?: JSONObject.NULL)
                    .put("muted", microphoneMuted ?: JSONObject.NULL),
            )
            .put(
                "ports",
                JSONObject()
                    .put("http", HTTP_PORT)
                    .put("ipc", IPC_PORT)
                    .put("pcm", PCM_PORT)
                    .put("unix", LocalIpcServer.DISPLAY_ADDRESS),
            )
            .put("ip", localIp())
            .put(
                "general",
                JSONObject()
                    .put("master", masterEnabled)
                    .put("screen", engine.screenEnabled)
                    .put("mic_share", micShare)
                    .put("mic_passthrough", micPassthrough)
                    .put(
                        "ring_volume",
                        JSONObject()
                            .put("enabled", settingsPrefs.getBoolean("ring_volume_enabled", true))
                            .put("anim", settingsPrefs.getBoolean("ring_volume_anim", true))
                            .put("step", settingsPrefs.getInt("ring_volume_step", 1)),
                    ),
            )
            .put(
                "media_anim",
                if (::mediaAnimations.isInitialized) {
                    JSONObject(mediaAnimations.toJson())
                } else {
                    JSONObject()
                },
            )
            .put(
                "remap",
                if (::inputActions.isInitialized) {
                    JSONObject(inputActions.bindingsJson()).getJSONArray("bindings")
                } else {
                    JSONArray()
                },
            )
            .put("events", events.listenerCount())
        lastStatusJson = status.toString()
        return lastStatusJson
    }

    private fun servicesJson(): JSONObject {
        if (!::pluginServices.isInitialized) {
            return JSONObject().put("count", 0).put("running", 0).put("items", JSONArray())
        }
        val items = JSONArray()
        var running = 0
        for (service in pluginServices.statuses()) {
            if (service.running) running++
            items.put(
                JSONObject()
                    .put("key", service.key)
                    .put("pack", service.packId)
                    .put("provider", service.providerId)
                    .put("name", service.name)
                    .put("description", service.description)
                    .put("running", service.running)
                    .put("pid", service.pid)
                    .put("restarts", service.restarts)
                    .put("uptime_ms", service.uptimeMs)
                    .put("last_exit", service.lastExit ?: JSONObject.NULL)
                    .put("last_error", service.lastError ?: JSONObject.NULL)
                    .put("restart", service.restartPolicy)
                    .put("autostart", service.autostart)
                    .put("manually_stopped", service.manuallyStopped),
            )
        }
        return JSONObject()
            .put("count", items.length())
            .put("running", running)
            .put("items", items)
    }

    override fun frameRgb(): ByteArray = display.readScreen()
        ?: if (ownsDisplay) engine.snapshotFrame().toRgb888() else ByteArray(1200)

    override fun ringRgb(): ByteArray = display.readRing()
        ?: if (ownsDisplay) engine.snapshotRing().toRgb888() else ByteArray(72)

    override fun drawScreen(rgb888: ByteArray): Boolean {
        val ok = engine.drawCustomRgb(rgb888)
        if (ok) emitEvent("frame_custom") { put("bytes", rgb888.size) }
        return ok
    }

    override fun drawRing(rgb888: ByteArray): Boolean {
        val ok = engine.drawCustomRingRgb(rgb888)
        if (ok) emitEvent("ring_custom") { put("bytes", rgb888.size) }
        return ok
    }

    override fun setMode(mode: String): Boolean {
        // Master-off keeps the panel dark; only setMaster(true) restores it.
        if (!masterEnabled) return mode == "off"
        if (mode.equals("auto", ignoreCase = true)) {
            autoEnabled = true
            settingsPrefs.edit().putBoolean("auto_enabled", true).apply()
            worker.execute { syncCaptureToMode() }
            autoTick(force = true)
            updateNotification()
            emitEvent("mode_changed") {
                put("mode", "auto")
                put("effective", engine.mode.id)
            }
            return true
        }
        val parsed = QuasarMode.fromId(mode) ?: return false
        if (parsed == QuasarMode.AUTO) return false
        if (!modeAllowed(parsed)) return false
        if (parsed == QuasarMode.ANIMATION && !engine.hasIdleAnimation) {
            val animation = animationFromSelection() ?: firstAnimation() ?: return false
            engine.setIdleAnimation(animation)
        }
        autoEnabled = false
        settingsPrefs.edit()
            .putBoolean("auto_enabled", false)
            .putString("last_mode", parsed.id)
            .apply()
        engine.setMode(parsed)
        worker.execute { syncCaptureToMode() }
        updateNotification()
        emitEvent("mode_changed") { put("mode", parsed.id) }
        return true
    }

    private fun modeAllowed(mode: QuasarMode): Boolean = when (mode) {
        QuasarMode.CLOCK -> clockEnabled
        QuasarMode.OSCILLOSCOPE -> visualizerEnabled
        QuasarMode.ANIMATION -> animationEnabled
        else -> true
    }

    /** Keep mode selection and the corresponding media overlay in that order. */
    private fun syncPlaybackState(): Unit = synchronized(autoLock) {
        val state = playback.currentState()
        engine.setPlaybackActive(state == MediaState.PLAYING)
        autoTick(mediaState = state)
        // Apply the overlay after setMode(), which clears the preceding clip.
        mediaAnimations.onPlaybackState(state)
    }

    /** Media applies immediately; sound detection retains its configured timers. */
    private fun autoTick(force: Boolean = false, mediaState: MediaState? = null): Unit = synchronized(autoLock) {
        if (!autoEnabled || !masterEnabled || !ownsDisplay) return
        val now = SystemClock.elapsedRealtime()
        val probe = force || now - lastAutoProbeMs >= 15_000L
        if (probe) {
            lastAutoProbeMs = now
            // Only actual playback counts: a paused player or a loaded media
            // app keeps the clock on screen.
            autoPackages = playback.activePackages
        }
        val playing = if (autoDetection == "sound") {
            soundActivity.isActive(now, silenceTimeoutMs.toLong(), soundStartMs.toLong())
        } else {
            (mediaState ?: playback.currentState()) == MediaState.PLAYING
        }
        autoPlaying = playing
        val want = if (playing) {
            when {
                visualizerEnabled -> QuasarMode.OSCILLOSCOPE
                clockEnabled -> QuasarMode.CLOCK
                animationEnabled && engine.hasIdleAnimation -> QuasarMode.ANIMATION
                else -> QuasarMode.OFF
            }
        } else {
            when {
                clockEnabled -> QuasarMode.CLOCK
                animationEnabled && engine.hasIdleAnimation -> QuasarMode.ANIMATION
                else -> QuasarMode.OFF
            }
        }
        if (want == engine.mode) return
        // Selected resources are already loaded. Do not decode idle GIFs or
        // reset the current renderer before publishing the clock on pause.
        engine.setMode(want)
        captureScheduler.execute {
            runCatching { syncCaptureToMode() }.onFailure { Log.w(TAG, "output capture failed", it) }
        }
        emitEvent("auto_mode") {
            put("playing", playing)
            put("mode", want.id)
            put("packages", JSONArray(autoPackages))
        }
        updateNotification()
    }

    /** Sound detection must observe the output mix even while showing the clock. */
    private fun wantsCapture(): Boolean = serviceRunning && ownsDisplay && masterEnabled && micShare &&
        (engine.mode == QuasarMode.OSCILLOSCOPE || (autoEnabled && autoDetection == "sound")) &&
        System.currentTimeMillis() >= alicePauseUntilMs

    private fun syncCaptureToMode(): Unit = synchronized(captureLock) {
        val wantCapture = wantsCapture()
        if (!wantCapture) captureRetry.reset()
        val now = SystemClock.elapsedRealtime()
        val bluetoothOutput = wantCapture && bluetooth.audioOutput
        val session = bluetoothMusic.select(bluetoothOutput, now)
        if (wantCapture && session != recorder.sessionId) {
            recorder.stop()
            audioInStarted = false
            captureRetry.reset()
        }
        // The A2DP duplicating output cannot host a global effect. Wait for a
        // music session instead of creating a failing Visualizer(0) every retry.
        if (bluetoothOutput && session == 0) {
            if (recorder.isRunning) recorder.stop()
            audioInStarted = false
            return
        }
        if (wantCapture && recorder.isRunning && recorder.recoverIfStalled(true)) {
            soundActivity.reset()
        }
        if (wantCapture && !recorder.isRunning) {
            audioInStarted = false
            if (now < captureRetry.nextAtMs) return
            audioInStarted = recorder.start(session)
            if (audioInStarted) {
                captureRetry.reset()
            } else captureRetry.failed(SystemClock.elapsedRealtime())
            emitEvent("audio_in") {
                put("ok", audioInStarted)
                put("source", recorder.source)
                put("error", recorder.lastError ?: "")
            }
        } else if (!wantCapture && recorder.isRunning) {
            val previousSource = recorder.source
            runCatching { recorder.stop() }
            soundActivity.reset()
            audioInStarted = false
            val reason = when {
                !micShare -> "mic_share"
                engine.mode != QuasarMode.OSCILLOSCOPE -> "mode"
                else -> "alice"
            }
            emitEvent("audio_in") {
                put("ok", false)
                put("source", previousSource)
                put("reason", reason)
            }
        } else {
            return
        }
        updateStatusCache()
    }

    override fun freezeSdk(): Boolean = setController("openio")

    override fun unfreezeSdk(): Boolean = setController("stock")

    /** Drain writers and detach the memory guard before changing SDK lifetime. */
    override fun setSdkProcessRunning(running: Boolean): Boolean = afterDisplayReturn("sdk_process_change") {
        if (!refreshRootAccess()) return false
        val resumeDisplay = openIoSelected
        // The HAL route is independent of the SDK PID. Keep it installed so
        // changing this process does not restart audio for Gemini or playback.
        // Await AudioRecord teardown before stock opens the same index16 input.
        if (!closeDisplayOutputs()) {
            controllerError = microphoneCapture.lastError ?: "Микрофон ещё освобождается"
            updateStatusCache()
            return false
        }
        val released = root.releaseSdkDisplay()
        if (!released.ok) { controllerError = released.message; updateStatusCache(); return false }
        val changed = if (running) standalone.release() else standalone.acquire()
        if (!changed.ok) {
            controllerError = changed.output
            updateSdkCache()
            if (resumeDisplay) acquireDisplay()
            updateStatusCache()
            return false
        }
        sdkStopRequested = !running
        settingsPrefs.edit().putBoolean("sdk_stop_requested", sdkStopRequested).commit()
        val result = if (running) root.startSdk() else RootManager.ActionResult(true, changed.output)
        updateSdkCache()
        val processOk = result.ok && (if (running) sdkRunning else sdkStopGuardRunning)
        val displayOk = !resumeDisplay || acquireDisplay()
        val ok = processOk && displayOk
        if (ok) {
            controllerError = null
        }
        emitEvent("sdk_process") {
            put("action", if (running) "start" else "stop")
            put("ok", ok)
            put("running", sdkRunning)
            put("pids", JSONArray(sdkPids))
            put("detail", result.message.take(400))
        }
        updateStatusCache()
        ok
    }

    override fun setController(controller: String): Boolean = controller in listOf("openio", "stock") && afterDisplayReturn("controller_changed") {
        // The service can start before KernelSU is ready or before the grant
        // changes. An explicit retry must probe again in this process.
        val ok = if (!refreshRootAccess()) {
            controllerError = rootError
            if (ownsDisplay || displayStarted || inputStarted || displayReleasePending) {
                releaseDisplay(forceOutputClose = true)
            }
            false
        } else if (controller == "openio") {
            refreshAutostartLocked()
            if (!rootRuntimePrepared && !prepareRootRuntime()) {
                if (ownsDisplay || displayStarted || inputStarted || displayReleasePending) {
                    releaseDisplay(forceOutputClose = true)
                }
                false
            } else if (!root.clearSdkDisplayLoss()) {
                controllerError = "Не удалось сбросить отметку потери управления экраном"
                false
            } else {
                controllerError = null
                acquireDisplay()
            }
        } else releaseDisplay()
        if (ok) {
            openIoSelected = controller == "openio"
            controllerError = null
            settingsPrefs.edit().putString("display_owner", controller).apply()
        }
        updateNotification()
        updateStatusCache()
        emitEvent("controller") {
            put("controller", controller)
            put("ok", ok)
            put("error", controllerError ?: JSONObject.NULL)
        }
        ok
    }

    /** Enable our writer only after both stock LED outputs are guarded. */
    private fun acquireDisplay(): Boolean {
        if (!rootAvailable || !rootRuntimePrepared) {
            if (ownsDisplay || displayStarted || inputStarted || displayReleasePending) {
                releaseDisplay(forceOutputClose = true)
            }
            return false
        }
        if (!displayStarted) displayStarted = display.start()
        if (displayStarted && !inputStarted) inputStarted = input.start()
        if (displayStarted && inputStarted) {
            val result = if (sdkStopRequested) {
                val stopped = standalone.acquire()
                RootManager.ActionResult(stopped.ok, stopped.output)
            } else {
                // A newly started SDK publishes its native renderer after the
                // Android process appears. Do not hand off before it is ready.
                var guarded = root.acquireSdkDisplay(android.os.Process.myPid())
                val deadline = SystemClock.elapsedRealtime() + 10_000L
                while (!guarded.ok && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(200)
                    guarded = root.acquireSdkDisplay(android.os.Process.myPid())
                }
                guarded
            }
            updateSdkCache()
            ownsDisplay = result.ok && displayGuarded() && !sdkFrozen
            if (ownsDisplay) {
                displayReleasePending = false
                display.writesEnabled = true
                mediaAnimations.setMasterEnabled(masterEnabled && !display.outputsSuspended)
                inputActions.initializeVolume()
                publishMicrophoneMute(input.microphoneMuted(), animate = false)
                applyMicrophoneRoute()
                engine.repaintOutputs()
                syncCaptureToMode()
                return true
            }
            controllerError = result.message
        }
        if (controllerError == null) controllerError = "Не удалось открыть экран или поворотное кольцо"
        releaseDisplay()
        return false
    }

    /** A lost guard closes outputs first, even if the microphone cannot finish releasing. */
    private fun releaseDisplay(forceOutputClose: Boolean = false): Boolean {
        if (forceOutputClose) {
            // An emergency handoff must survive a restart even if root-side
            // cleanup needs another maintenance pass.
            openIoSelected = false
            settingsPrefs.edit().putString("display_owner", "stock").apply()
            displayReleasePending = true
            if (!closeDisplayOutputs()) return false
        } else if (!stopPhysicalMicrophone()) {
            return false
        }
        val micReleased = microphone.release()
        if (!micReleased) return false
        if (!forceOutputClose) {
            closeDisplayOutputs()
        }
        val result = root.releaseSdkDisplay()
        updateSdkCache()
        val released = result.ok && !sdkFrozen && !sdkDisplaySuppressed
        if (released) displayReleasePending = false
        if (!released && controllerError == null) controllerError = result.message
        return released
    }

    /** Drain the native writer before any other cleanup can block or fail. */
    private fun closeDisplayOutputs(): Boolean {
        if (displayLease.session != null) {
            requestDisplayLeaseRevocation("controller_changed")
            if (displayLease.session != null) return false
        }
        ownsDisplay = false
        display.writesEnabled = false
        display.stop()
        displayStarted = false
        val microphoneStopped = stopPhysicalMicrophone()
        mediaAnimations.setMasterEnabled(false)
        synchronized(captureLock) {
            recorder.stop()
            captureRetry.reset()
            soundActivity.reset()
            audioInStarted = false
        }
        input.stop()
        inputStarted = false
        return microphoneStopped
    }

    private fun stopPhysicalMicrophone(): Boolean =
        !::microphoneCapture.isInitialized || microphoneCapture.stop()

    override fun setAutoDetection(source: String?, silenceMs: Int?, startMs: Int?): Boolean {
        if (source != null && source !in listOf("media", "sound")) return false
        if (silenceMs != null && silenceMs !in 100..60000) return false
        if (startMs != null && startMs !in 100..60000) return false
        synchronized(autoLock) {
            if (source != null && source != autoDetection) {
                soundActivity.reset()
                autoDetection = source
            }
            silenceMs?.let { silenceTimeoutMs = it }
            startMs?.let { soundStartMs = it }
            settingsPrefs.edit().putString("auto_detection", autoDetection)
                .putInt("auto_silence_ms", silenceTimeoutMs)
                .putInt("auto_start_ms", soundStartMs).apply()
        }
        worker.execute { syncCaptureToMode(); autoTick(force = true) }
        emitEvent("auto_detection") { put("detection", autoDetection); put("silence_ms", silenceTimeoutMs); put("start_ms", soundStartMs) }
        return true
    }

    override fun playTone(frequencyHz: Double, durationMs: Int): Boolean {
        toneExecutor.execute { runCatching { speaker.playTone(frequencyHz, durationMs) } }
        emitEvent("tone") {
            put("frequency", frequencyHz)
            put("ms", durationMs)
        }
        return true
    }

    override fun setVolume(volume: Float): Boolean {
        inputActions.noteVolumeSource("web")
        val ok = systemVolume.setNormalized(volume)
        emitEvent("volume_changed") {
            put("value", systemVolume.normalized().toDouble())
            put("source", "web")
            put("ok", ok)
        }
        return ok
    }

    override fun setRingColor(rgb: Int): Boolean {
        engine.setRingColor(rgb)
        persistRenderSettings()
        emitEvent("ring_color") { put("color", RendererConfig.hex(engine.ringColor)) }
        return true
    }

    override fun setRingEnabled(enabled: Boolean): Boolean {
        engine.setRingEnabled(enabled)
        persistRenderSettings()
        emitEvent("ring_enabled") { put("enabled", engine.ringEnabled) }
        return true
    }

    override fun setModeRingEnabled(mode: String, enabled: Boolean): Boolean {
        val target = QuasarMode.fromId(mode) ?: return false
        if (!engine.setModeRingEnabled(target, enabled)) return false
        persistRenderSettings()
        emitEvent("mode_ring_enabled") { put("mode", mode); put("enabled", enabled) }
        return true
    }

    override fun setRingSpectrum(enabled: Boolean): Boolean {
        engine.setRingSpectrum(enabled)
        persistRenderSettings()
        emitEvent("ring_spectrum") { put("enabled", engine.ringSpectrum) }
        return true
    }

    override fun setScreenBrightness(percent: Int): Boolean {
        if (percent !in 0..100) return false
        engine.setScreenBrightness(percent)
        persistRenderSettings()
        emitEvent("screen_brightness") { put("value", percent) }
        return true
    }

    override fun setRingBrightness(percent: Int): Boolean {
        if (percent !in 0..100) return false
        engine.setRingBrightness(percent)
        persistRenderSettings()
        emitEvent("ring_brightness") { put("value", percent) }
        return true
    }

    override fun setScopeFps(fps: Int): Boolean {
        engine.setScopeFps(fps)
        persistRenderSettings()
        emitEvent("scope_fps") { put("fps", engine.scopeFps) }
        return true
    }

    override fun setScopeSensitivity(value: Float): Boolean {
        engine.setScopeSensitivity(value)
        persistRenderSettings()
        emitEvent("scope_sensitivity") { put("value", engine.scopeSensitivity.toDouble()) }
        return true
    }

    override fun setScopeSmooth(ms: Int): Boolean {
        engine.setScopeSmooth(ms)
        persistRenderSettings()
        emitEvent("scope_smooth") { put("ms", engine.scopeSmoothMs) }
        return true
    }

    override fun setScopeBand(band: String): Boolean {
        val parsed = ScopeBand.fromId(band)
        engine.setScopeBand(parsed)
        persistRenderSettings()
        emitEvent("scope_band") { put("band", parsed.id) }
        return true
    }

    override fun setRingOrigin(index: Int): Boolean {
        engine.setRingOrigin(index)
        persistRenderSettings()
        emitEvent("ring_origin") { put("index", engine.ringOrigin) }
        return true
    }

    override fun setClockSize(size: String): Boolean {
        val parsed = ClockSize.fromId(size)
        engine.setClockSize(parsed)
        persistRenderSettings()
        emitEvent("clock_size") { put("size", parsed.name.lowercase()) }
        return true
    }

    override fun setAnimationColor(rgb: Int): Boolean {
        engine.setAnimationColor(rgb)
        persistRenderSettings()
        emitEvent("animation_color") { put("color", RendererConfig.hex(engine.animationColor)) }
        return true
    }

    override fun playAnimation(id: String, loop: Boolean): Boolean {
        val animation = animations.load(id) ?: return false
        engine.playOverlayAnimation(animation, loop)
        emitEvent("animation") {
            put("id", id)
            put("loop", loop)
            put("frames", animation.frames.size)
            put("duration_ms", GifDecoder.durationMs(animation))
        }
        return true
    }

    override fun setIdleAnimation(id: String?): Boolean {
        val clean = id?.takeIf { it.isNotBlank() }
        val animation = if (clean == null) null else animations.load(clean) ?: return false
        engine.setIdleAnimation(animation)
        settingsPrefs.edit().putString("idle_animation", clean).apply()
        emitEvent("idle_animation") { put("id", clean ?: JSONObject.NULL) }
        return true
    }

    override fun stopAnimation(): Boolean {
        engine.stopOverlayAnimation()
        emitEvent("animation_stop") { put("ok", true) }
        return true
    }

    override fun clearRingOverride(): Boolean {
        engine.clearRingOverride()
        emitEvent("ring_clear") { put("ok", true) }
        return true
    }

    override fun animationsJson(): String {
        val groups = JSONArray()
        for ((group, clips) in animations.catalog()) {
            groups.put(JSONObject().put("group", group).put("clips", JSONArray(clips)))
        }
        return JSONObject()
            .put("ok", true)
            .put("count", animations.ids.size)
            .put("groups", groups)
            .toString()
    }

    // --------------------------------------------------------------- plugins

    override fun pluginsJson(): String {
        val packs = JSONArray()
        for (pack in plugins.packs()) {
            val providers = JSONArray()
            for (provider in pack.providers) providers.put(providerJson(pack, provider))
            packs.put(
                JSONObject()
                    .put("id", pack.id)
                    .put("name", pack.name)
                    .put("version", pack.version)
                    .put("author", pack.author)
                    .put("description", pack.description)
                    .put("builtin", pack.builtin)
                    .put("enabled", plugins.isPackEnabled(pack.id))
                    .put("error", pack.error ?: JSONObject.NULL)
                    .put("providers", providers),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("count", packs.length())
            .put("packs", packs)
            .put("services", servicesJson())
            .toString()
    }

    /**
     * Mods view of the same data: mods contribute items of kind screen / ring
     * / script / service. Screen items additionally carry their slot.
     */
    override fun modsJson(): String {
        val mods = JSONArray()
        for (pack in plugins.packs()) {
            val items = JSONArray()
            for (provider in pack.items) items.put(providerJson(pack, provider))
            val byKind = JSONObject().apply {
                for (kind in ModItemKind.entries) put(kind.id, pack.items(kind).size)
            }
            mods.put(
                JSONObject()
                    .put("id", pack.id)
                    .put("name", pack.name)
                    .put("version", pack.version)
                    .put("author", pack.author)
                    .put("description", pack.description)
                    .put("builtin", pack.builtin)
                    .put("enabled", plugins.isPackEnabled(pack.id))
                    .put("error", pack.error ?: JSONObject.NULL)
                    .put("by_kind", byKind)
                    .put("items", items),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("count", mods.length())
            .put("mods", mods)
            .put("services", servicesJson())
            .toString()
    }

    private fun providerJson(pack: PluginPack, provider: PluginProvider): JSONObject {
        val located = plugins.locate(pack.id, provider.id)
        val values = located?.let { plugins.config(it) } ?: emptyMap()
        val fields = JSONArray()
        for (field in provider.config) {
            val options = JSONArray()
            for (option in field.options) {
                options.put(JSONObject().put("value", option.value).put("label", option.label))
            }
            fields.put(
                JSONObject()
                    .put("key", field.key)
                    .put("label", field.label)
                    .put("kind", field.kind)
                    .put("default", field.default)
                    .put("value", values[field.key] ?: field.default)
                    .put("min", field.min ?: JSONObject.NULL)
                    .put("max", field.max ?: JSONObject.NULL)
                    .put("step", field.step ?: JSONObject.NULL)
                    .put("unit", field.unit ?: JSONObject.NULL)
                    .put("help", field.help ?: JSONObject.NULL)
                    .put("options", options),
            )
        }
        val env = JSONArray()
        for (key in provider.env.keys) env.put(key)
        return JSONObject()
            .put("id", provider.id)
            .put("key", "${pack.id}/${provider.id}")
            .put("pack", pack.id)
            .put("pack_name", pack.name)
            .put("mod", pack.id)
            .put("mod_name", pack.name)
            .put("kind", provider.kind.id)
            .put("slot", provider.slot?.id ?: JSONObject.NULL)
            .put("type", provider.type.id)
            .put("name", provider.name)
            .put("description", provider.description)
            .put("group", provider.group)
            .put("entry", provider.entry ?: JSONObject.NULL)
            .put("resource", provider.resource ?: JSONObject.NULL)
            .put("builtin", provider.builtin ?: JSONObject.NULL)
            .put("events", JSONArray(provider.events))
            .put("config", fields)
            .put("enabled", plugins.isEnabled(pack.id, provider.id))
            .put("interpreter", provider.interpreter ?: JSONObject.NULL)
            .put("restart", provider.restart)
            .put("autostart", provider.autostart)
            .put("env", env)
    }

    // ------------------------------------------------------------- catalog

    override fun catalogJson(): String {
        val root = JSONObject().put("ok", true)
        root.put("clock", catalogArray(ProviderType.CLOCK))
        root.put("visualizer", catalogArray(ProviderType.VISUALIZER))
        root.put("animation", catalogArray(ProviderType.ANIMATION))
        root.put("ring", catalogArray(ProviderType.RING))
        root.put("selection", selectionJson())
        root.put("features", featuresJson())
        return root.toString()
    }

    private fun catalogArray(type: ProviderType): JSONArray {
        val items = JSONArray()
        for (located in plugins.enabledProviders(type)) {
            items.put(providerJson(located.pack, located.provider))
        }
        return items
    }

    private fun selectionJson(): JSONObject = JSONObject()
        .put("clock", selectedClock ?: JSONObject.NULL)
        .put("visualizer", selectedVisualizer ?: JSONObject.NULL)
        .put("animation", selectedAnimation ?: JSONObject.NULL)
        .put("ring", selectedRing ?: JSONObject.NULL)

    private fun featuresJson(): JSONObject = JSONObject()
        .put("clock", clockEnabled)
        .put("visualizer", visualizerEnabled)
        .put("animation", animationEnabled)
        .put("ring", ringPatternsEnabled)

    override fun pluginInstall(zip: ByteArray): String {
        val result = plugins.install(zip)
        if (result.ok) {
            pluginHost.start()
            ensureSelections()
            runCatching { pluginServices.refresh(autostart = true) }
            emitEvent("plugin_installed") {
                put("id", result.id ?: "")
                put("message", result.message)
            }
        }
        return JSONObject()
            .put("ok", result.ok)
            .put("id", result.id ?: JSONObject.NULL)
            .put("message", result.message)
            .put("count", plugins.packs().size)
            .toString()
    }

    override fun pluginRemove(id: String): String {
        val ok = plugins.remove(id)
        if (ok) {
            runCatching { pluginServices.refresh(autostart = false) }
            ensureSelections()
            if (lastRingPatternKey?.startsWith("$id/") == true) clearRingPattern()
            // A handler may have painted a static ring frame; do not leave it
            // frozen after its pack is gone.
            engine.clearRingOverride()
            emitEvent("plugin_removed") { put("id", id) }
            updateStatusCache()
        }
        return JSONObject().put("ok", ok).put("id", id).put("count", plugins.packs().size).toString()
    }

    override fun pluginConfig(providerKey: String, values: Map<String, String>): String {
        val located = plugins.locate(providerKey)
            ?: return JSONObject().put("ok", false).put("error", "провайдер не найден").toString()
        val effective = plugins.saveConfig(located, values)
        if (located.key == selectedClock || located.key == selectedVisualizer ||
            located.key == selectedAnimation
        ) {
            applyPluginConfig(located.provider, effective)
        }
        if (located.provider.type == ProviderType.SERVICE && pluginServices.isRunning(located.key)) {
            pluginServices.restartProvider(located.key)
        }
        emitEvent("plugin_config") {
            put("provider", providerKey)
            put("config", JSONObject(effective as Map<*, *>))
        }
        return JSONObject()
            .put("ok", true)
            .put("provider", providerKey)
            .put("config", JSONObject(effective as Map<*, *>))
            .toString()
    }

    override fun pluginActivate(providerKey: String, loop: Boolean): Boolean {
        val located = plugins.locate(providerKey) ?: return false
        val config = plugins.config(located)
        applyPluginConfig(located.provider, config)
        val provider = located.provider
        val wantsLoop = loop || config["loop"]?.toBoolean() == true
        return when (provider.type) {
            ProviderType.RING -> provider.resource?.let {
                selectedRing = providerKey
                settingsPrefs.edit().putString("selected_ring", providerKey).apply()
                playRingResource(located.pack.id, it, wantsLoop)
            } ?: false
            ProviderType.ANIMATION -> provider.resource?.let {
                playAnimationResource(located.pack.id, it, wantsLoop)
            } ?: false
            ProviderType.CLOCK -> setMode("clock")
            ProviderType.VISUALIZER -> setMode("oscilloscope")
            ProviderType.SERVICE -> pluginServices.startProvider(providerKey)
            ProviderType.SCRIPT -> pluginHost.runOnce(providerKey)
        }
    }

    /**
     * Activates a mod item by its kind: screen items are selected into their
     * slot, ring items start the pattern, services start and scripts run once
     * with a synthetic `manual` event.
     */
    override fun modsActivate(itemKey: String, loop: Boolean): String {
        val located = plugins.locate(itemKey)
            ?: return errorJson("предмет не найден: $itemKey")
        if (!plugins.isEnabled(located.pack.id, located.provider.id)) {
            return errorJson("мод или предмет отключён")
        }
        val kind = located.provider.kind
        val ok = when (kind) {
            ModItemKind.SCREEN -> {
                val slot = located.provider.slot
                    ?: return errorJson("экранный предмет без слота: $itemKey")
                JSONObject(selectProvider(slot.id, itemKey, loop)).optBoolean("ok", false)
            }
            ModItemKind.RING -> JSONObject(selectProvider("ring", itemKey, loop)).optBoolean("ok", false)
            ModItemKind.SERVICE -> pluginServices.startProvider(itemKey)
            ModItemKind.SCRIPT -> pluginHost.runOnce(itemKey)
        }
        if (ok) {
            emitEvent("mod_activate") {
                put("item", itemKey)
                put("kind", kind.id)
            }
            updateStatusCache()
        }
        return JSONObject()
            .put("ok", ok)
            .put("item", itemKey)
            .put("kind", kind.id)
            .put("mode", engine.mode.id)
            .toString()
    }

    // --------------------------------------------------------- screen slots

    override fun selectProvider(type: String, providerKey: String?, loop: Boolean): String {
        val providerType = when (type.trim().lowercase()) {
            "clock" -> ProviderType.CLOCK
            "visualizer", "oscilloscope", "scope" -> ProviderType.VISUALIZER
            "animation", "anim" -> ProviderType.ANIMATION
            "ring", "pattern" -> ProviderType.RING
            else -> return errorJson("type: clock, visualizer, animation или ring")
        }
        if (providerKey.isNullOrBlank()) {
            if (providerType == ProviderType.RING) {
                selectedRing = null
                settingsPrefs.edit().remove("selected_ring").apply()
                clearRingPattern()
            }
            return JSONObject()
                .put("ok", true)
                .put("selection", selectionJson())
                .put("mode", engine.mode.id)
                .toString()
        }
        val located = plugins.locate(providerKey)
            ?: return errorJson("провайдер не найден: $providerKey")
        if (located.provider.type != providerType) {
            return errorJson("${providerKey} не является ${providerType.id}")
        }
        if (!plugins.isEnabled(located.pack.id, located.provider.id)) {
            return errorJson("пак или провайдер отключён")
        }
        if (!featureEnabled(providerType)) {
            return errorJson("виджет отключён в настройках")
        }
        val config = plugins.config(located)

        when (providerType) {
            ProviderType.CLOCK -> {
                selectedClock = providerKey
                settingsPrefs.edit().putString("selected_clock", providerKey).apply()
                applyPluginConfig(located.provider, config)
                if (!autoEnabled) switchTo(QuasarMode.CLOCK) else autoTick(force = true)
            }
            ProviderType.VISUALIZER -> {
                selectedVisualizer = providerKey
                settingsPrefs.edit().putString("selected_visualizer", providerKey).apply()
                // A style choice must retain global FPS, sensitivity and band.
                SpectrogramStyle.fromBuiltin(located.provider.builtin)?.let { engine.setScopeStyle(it) }
                if (!autoEnabled) switchTo(QuasarMode.OSCILLOSCOPE) else autoTick(force = true)
            }
            ProviderType.ANIMATION -> {
                if (!engine.hasIdleAnimation || selectedAnimation != providerKey) {
                    val animation = animationFromProvider(located)
                        ?: return errorJson("не удалось загрузить анимацию")
                    engine.setIdleAnimation(animation)
                    located.provider.resource?.let { resource ->
                        settingsPrefs.edit().putString("idle_animation", resourceId(resource)).apply()
                    }
                }
                selectedAnimation = providerKey
                settingsPrefs.edit().putString("selected_animation", providerKey).apply()
                if (!autoEnabled) switchTo(QuasarMode.ANIMATION) else autoTick(force = true)
            }
            ProviderType.RING -> {
                selectedRing = providerKey
                settingsPrefs.edit().putString("selected_ring", providerKey).apply()
                val resource = located.provider.resource
                    ?: return errorJson("у провайдера нет ресурса кольца")
                if (!playRingResource(located.pack.id, resource, loop = true)) {
                    return errorJson("не удалось разобрать шаблон кольца")
                }
            }
            else -> return errorJson("неподдерживаемый тип")
        }
        emitEvent("screen_select") {
            put("type", providerType.id)
            put("provider", providerKey)
        }
        updateStatusCache()
        return JSONObject()
            .put("ok", true)
            .put("selection", selectionJson())
            .put("mode", engine.mode.id)
            .put("auto", autoEnabled)
            .toString()
    }

    private fun featureEnabled(type: ProviderType): Boolean = when (type) {
        ProviderType.CLOCK -> clockEnabled
        ProviderType.VISUALIZER -> visualizerEnabled
        ProviderType.ANIMATION -> animationEnabled
        ProviderType.RING -> ringPatternsEnabled
        else -> true
    }

    private fun switchTo(mode: QuasarMode) {
        autoEnabled = false
        settingsPrefs.edit()
            .putBoolean("auto_enabled", false)
            .putString("last_mode", mode.id)
            .apply()
        engine.setMode(mode)
        worker.execute { syncCaptureToMode() }
        updateNotification()
    }

    private fun resourceId(resource: String): String =
        resource.removePrefix("builtin:").removePrefix("anim/")

    override fun setFeatures(values: Map<String, Boolean>): String {
        var changed = false
        for ((key, value) in values) {
            when (key.lowercase()) {
                "clock" -> {
                    clockEnabled = value
                    settingsPrefs.edit().putBoolean("feature_clock", value).apply()
                    changed = true
                }
                "visualizer", "oscilloscope" -> {
                    visualizerEnabled = value
                    settingsPrefs.edit().putBoolean("feature_visualizer", value).apply()
                    changed = true
                }
                "animation" -> {
                    animationEnabled = value
                    settingsPrefs.edit().putBoolean("feature_animation", value).apply()
                    changed = true
                }
                "ring" -> {
                    ringPatternsEnabled = value
                    settingsPrefs.edit().putBoolean("feature_ring", value).apply()
                    if (!value) {
                        selectedRing = null
                        settingsPrefs.edit().remove("selected_ring").apply()
                        clearRingPattern()
                    }
                    changed = true
                }
            }
        }
        if (!changed) return errorJson("ожидались clock, visualizer, animation или ring")
        if (autoEnabled) {
            autoTick(force = true)
        } else if (!modeAllowed(engine.mode)) {
            switchTo(fallbackMode())
        }
        emitEvent("features") { put("features", featuresJson()) }
        updateStatusCache()
        return JSONObject().put("ok", true).put("features", featuresJson()).toString()
    }

    override fun setPluginEnabled(packId: String?, providerKey: String?, enabled: Boolean): String {
        if (!providerKey.isNullOrBlank()) {
            plugins.setProviderEnabled(providerKey, enabled)
            if (!enabled) dropSelection { it == providerKey }
        } else if (!packId.isNullOrBlank()) {
            plugins.setPackEnabled(packId, enabled)
            if (!enabled) dropSelection { it.startsWith("$packId/") }
        } else {
            return errorJson("нужен pack или provider")
        }
        ensureSelections()
        pluginServices.refresh(autostart = enabled)
        pluginHost.start()
        if (!enabled && !modeAllowed(engine.mode)) switchTo(fallbackMode())
        emitEvent("plugin_toggle") {
            put("pack", packId ?: JSONObject.NULL)
            put("provider", providerKey ?: JSONObject.NULL)
            put("enabled", enabled)
        }
        updateStatusCache()
        return JSONObject()
            .put("ok", true)
            .put("pack", packId ?: JSONObject.NULL)
            .put("provider", providerKey ?: JSONObject.NULL)
            .put("enabled", enabled)
            .toString()
    }

    override fun pluginStart(providerKey: String): Boolean = pluginServices.startProvider(providerKey)

    override fun pluginStop(providerKey: String): Boolean = pluginServices.stopProvider(providerKey)

    // ---------------------------------------------------------------- logs

    override fun logsJson(scope: String, pluginKey: String?, limit: Int): String {
        val count = limit.coerceIn(1, 2_000)
        val plugins = JSONArray()
        for (key in pluginLogs.pluginKeys()) plugins.put(key)
        val lines = JSONArray()
        if (scope.equals("plugin", true) && !pluginKey.isNullOrBlank()) {
            for (line in pluginLogs.tailPlugin(pluginKey, count)) lines.put(line)
        } else {
            for (line in pluginLogs.tailGlobal(count)) lines.put(line)
        }
        return JSONObject()
            .put("ok", true)
            .put("scope", if (scope.equals("plugin", true) && !pluginKey.isNullOrBlank()) "plugin" else "global")
            .put("plugin", pluginKey ?: JSONObject.NULL)
            .put("lines", lines)
            .put("plugins", plugins)
            .toString()
    }

    override fun clearLogs(scope: String, pluginKey: String?): Boolean {
        pluginLogs.clear(scope, pluginKey)
        emitEvent("logs_cleared") {
            put("scope", scope)
            put("plugin", pluginKey ?: JSONObject.NULL)
        }
        return true
    }

    override fun shell(command: String, timeoutMs: Int, fromLoopback: Boolean, token: String?): String {
        if (!fromLoopback && token != apiToken()) {
            return JSONObject().put("ok", false).put("error", "invalid token").toString()
        }
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return errorJson("command is required")
        if (trimmed.length > 4_096) return errorJson("command is too long")
        if (!rootAvailable) return errorJson("root is not available")
        val result = root.runShell(trimmed, timeoutMs.coerceIn(100, 30_000).toLong())
        pluginLogs.global("shell", "exit=${result.exitCode} · ${trimmed.take(300)}")
        return JSONObject()
            .put("ok", result.ok)
            .put("code", result.exitCode)
            .put("timed_out", result.timedOut)
            .put("output", result.output.take(64 * 1024))
            .toString()
    }

    override fun restartPipeline(): Boolean {
        worker.execute {
            emitEvent("pipeline_restart") { put("ok", true) }
            runCatching { restartPipelineNow() }
        }
        return true
    }

    private fun errorJson(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    override fun clearRingPattern(): Boolean {
        engine.clearRingPattern()
        lastRingPatternKey = null
        emitEvent("ring_pattern") { put("provider", JSONObject.NULL) }
        return true
    }

    private fun playRingResource(packId: String, resource: String, loop: Boolean): Boolean {
        val bytes = plugins.open(packId, resource) ?: return false
        val key = "$packId/$resource"
        val pattern = LedPattern.parse(key, bytes.toString(Charsets.UTF_8)) ?: return false
        engine.setRingPattern(pattern, loop)
        lastRingPatternKey = key
        emitEvent("ring_pattern") {
            put("provider", key)
            put("loop", loop)
            put("frames", pattern.frames.size)
            put("duration_ms", pattern.totalMs)
        }
        return true
    }

    private fun playAnimationResource(packId: String, resource: String, loop: Boolean): Boolean {
        val animation = if (resource.startsWith("builtin:")) {
            animations.load(resource.removePrefix("builtin:"))
        } else {
            val bytes = plugins.open(packId, resource) ?: return false
            animations.loadBytes("$packId/$resource", bytes)
        } ?: return false
        engine.playOverlayAnimation(animation, loop)
        emitEvent("animation") {
            put("id", resource)
            put("loop", loop)
            put("frames", animation.frames.size)
            put("duration_ms", GifDecoder.durationMs(animation))
        }
        return true
    }

    private fun setRingColors(colors: IntArray): Boolean {
        val frame = RingFrame(RingFrame.DEFAULT_SIZE)
        for (i in frame.pixels.indices) frame.pixels[i] = colors.getOrElse(i) { 0 } and 0xFFFFFF
        val ok = engine.drawCustomRing(frame)
        if (ok) emitEvent("ring_custom") { put("size", frame.size) }
        return ok
    }

    private fun applyPluginConfig(provider: PluginProvider, config: Map<String, String>) {
        if (provider.type == ProviderType.VISUALIZER) {
            SpectrogramStyle.fromBuiltin(provider.builtin)?.let { engine.setScopeStyle(it) }
        }
        config["clock_size"]?.let { setClockSize(it) }
        config["band"]?.let { setScopeBand(it) }
        config["fps"]?.toIntOrNull()?.let { setScopeFps(it) }
        config["sensitivity"]?.toFloatOrNull()?.let { setScopeSensitivity(it) }
        config["ring_spectrum"]?.let { setRingSpectrum(it.toBoolean()) }
        config["color"]?.let { RendererConfig.parseColor(it)?.let { color -> setRingColor(color) } }
        config["animation_color"]?.let {
            RendererConfig.parseColor(it)?.let { color -> setAnimationColor(color) }
        }
    }

    private val pluginActions = object : PluginHost.Actions {
        override fun playRingResource(packId: String, resource: String, loop: Boolean): Boolean =
            this@QuasarService.playRingResource(packId, resource, loop)

        override fun playAnimationResource(packId: String, resource: String, loop: Boolean): Boolean =
            this@QuasarService.playAnimationResource(packId, resource, loop)

        override fun setRingColors(colors: IntArray): Boolean =
            this@QuasarService.setRingColors(colors)

        override fun setMode(mode: String): Boolean = this@QuasarService.setMode(mode)

        override fun notify(message: String) {
            emitEvent("plugin_notify") { put("message", message) }
        }
    }

    override fun setCaptureRate(rate: Int): Boolean {
        // The Visualizer effect reports the mixer rate (usually 48 kHz) and the
        // pipeline decimates it to a fixed 16 kHz. The old 48 kHz AudioRecord
        // mode is gone: it was the main trigger of the AudioPolicyService
        // crash, and no direct ALSA access is used anymore.
        val normalized = RendererConfig.DEFAULT_CAPTURE_RATE
        RendererConfig.saveCaptureRate(this, normalized)
        emitEvent("capture_rate") {
            put("rate", recorder.captureRate)
            put("ok", recorder.isRunning)
            put("error", recorder.lastError ?: "")
        }
        return true
    }

    /** The TV action can follow a grant in KernelSU or race the initial boot setup. */
    internal fun ensureAutostart(): Boolean = synchronized(runtimeLock) {
        if (!rootAvailable && !refreshRootAccess()) return@synchronized false
        if (!root.isAutostartInstalled()) return@synchronized setAutostartEnabled(true)
        autostartInstalled = true
        if (!autostartEnabled) autostartEnabled = true
        updateStatusCache()
        true
    }

    override fun setAutostartEnabled(enabled: Boolean): Boolean {
        autostartEnabled = enabled
        val result = when {
            !rootAvailable -> RootManager.InstallResult(false, "root unavailable")
            enabled -> root.installAutostart()
            else -> root.removeAutostart()
        }
        autostartInstalled = runCatching { root.isAutostartInstalled() }.getOrDefault(false)
        emitEvent("autostart") {
            put("enabled", enabled)
            put("ok", result.ok)
            put("installed", autostartInstalled)
            put("detail", result.output.takeLast(500))
        }
        updateStatusCache()
        return result.ok
    }

    private fun persistRenderSettings() {
        RendererConfig.saveRuntime(
            this,
            RendererConfig.RuntimeSettings(
                ringColor = engine.ringColor,
                ringEnabled = engine.ringEnabled,
                clockRingEnabled = engine.clockRingEnabled,
                visualizerRingEnabled = engine.visualizerRingEnabled,
                screenBrightness = engine.screenBrightness,
                ringBrightness = engine.ringBrightness,
                ringSpectrum = engine.ringSpectrum,
                scopeFps = engine.scopeFps,
                scopeSensitivity = engine.scopeSensitivity,
                scopeSmooth = engine.scopeSmoothMs,
                clockSize = engine.clockSize,
                idleAnimation = settingsPrefs.getString("idle_animation", null),
                animationColor = engine.animationColor,
                ringOrigin = engine.ringOrigin,
                scopeBand = engine.scopeBand.id,
            ),
        )
    }

    override fun setIconVisible(visible: Boolean): Boolean {
        return try {
            val component = ComponentName(this, LAUNCHER_ALIAS)
            val state = if (visible) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            emitEvent("icon") { put("visible", visible) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "cannot change launcher icon state", e)
            false
        }
    }

    // --------------------------------------------------- general panel settings

    override fun generalJson(): String {
        return JSONObject()
            .put("ok", true)
            .put("master", masterEnabled)
            .put("screen", engine.screenEnabled)
            .put("mic_share", micShare)
            .put("mic_passthrough", micPassthrough)
            .put(
                "ring_volume",
                JSONObject()
                    .put("enabled", settingsPrefs.getBoolean("ring_volume_enabled", true))
                    .put("step", settingsPrefs.getInt("ring_volume_step", 1))
                    .put("anim", settingsPrefs.getBoolean("ring_volume_anim", true)),
            )
            .put(
                "media_anim",
                if (::mediaAnimations.isInitialized) JSONObject(mediaAnimations.toJson()) else JSONObject(),
            )
            .put("input", JSONObject().put("started", inputStarted))
            .put("alice_available", rootAvailable)
            .toString()
    }

    override fun mediaAnimJson(): String =
        if (::mediaAnimations.isInitialized) {
            mediaAnimations.toJson()
        } else {
            JSONObject().put("ok", true).put("enabled", false).toString()
        }

    override fun setMaster(enabled: Boolean): Boolean {
        if (masterEnabled == enabled) {
            val microphoneOk = syncPhysicalMicrophone()
            updateStatusCache()
            return microphoneOk
        }
        masterEnabled = enabled
        settingsPrefs.edit().putBoolean("master_enabled", enabled).apply()
        if (enabled) {
            val restore = settingsPrefs.getString("master_prev_mode", null)
            settingsPrefs.edit().remove("master_prev_mode").apply()
            if (autoEnabled) {
                autoTick(force = true)
            } else {
                val target = QuasarMode.fromId(restore ?: "") ?: fallbackMode()
                setMode(target.id)
            }
        } else {
            if (engine.mode != QuasarMode.OFF) {
                // Remember the mode to restore; engine-level OFF keeps the
                // service-side last_mode untouched.
                settingsPrefs.edit().putString("master_prev_mode", engine.mode.id).apply()
            }
            engine.setMode(QuasarMode.OFF)
            syncCaptureToMode()
        }
        val microphoneOk = syncPhysicalMicrophone()
        if (::mediaAnimations.isInitialized) mediaAnimations.setMasterEnabled(enabled && ownsDisplay && !display.outputsSuspended)
        emitEvent("master") { put("enabled", enabled) }
        emitGeneralEvent()
        updateNotification()
        updateStatusCache()
        return microphoneOk
    }

    override fun setScreen(enabled: Boolean): Boolean {
        engine.setScreenEnabled(enabled)
        settingsPrefs.edit().putBoolean("screen_enabled", enabled).apply()
        emitEvent("screen_enabled") { put("enabled", enabled) }
        emitGeneralEvent()
        updateStatusCache()
        return true
    }

    private fun persistScreenEnabled(enabled: Boolean) {
        settingsPrefs.edit().putBoolean("screen_enabled", enabled).apply()
        emitGeneralEvent()
    }

    private fun persistRingEnabled(enabled: Boolean) {
        settingsPrefs.edit().putBoolean("ring_enabled", enabled).apply()
        persistRenderSettings()
        emitGeneralEvent()
    }

    override fun setMicShare(enabled: Boolean): Boolean {
        micShare = enabled
        settingsPrefs.edit().putBoolean("mic_share", enabled).apply()
        syncCaptureToMode()
        emitEvent("mic_share") { put("enabled", enabled) }
        emitGeneralEvent()
        return true
    }

    override fun setMicPassthrough(enabled: Boolean): Boolean = synchronized(runtimeLock) {
        if (!enabled && !stopPhysicalMicrophone()) return@synchronized false
        val ok = microphone.setEnabled(enabled, ownsDisplay && rootAvailable, microphoneMuted)
        micPassthrough = microphone.status().enabled
        syncPhysicalMicrophone()
        emitEvent("mic_passthrough") {
            put("enabled", micPassthrough)
            put("ok", ok)
            put("detail", microphone.status().error ?: "")
        }
        emitGeneralEvent()
        updateStatusCache()
        ok
    }

    private fun applyMicrophoneRoute() {
        microphone.apply(ownsDisplay && rootAvailable, microphoneMuted)
        micPassthrough = microphone.status().enabled
        syncPhysicalMicrophone()
    }

    /** The visualizer is output-only; this is the independent Android input. */
    private fun syncPhysicalMicrophone(): Boolean {
        if (!::microphoneCapture.isInitialized) return true
        val want = MicrophoneCapturePolicy.shouldCapture(
            ownsDisplay,
            masterEnabled,
            microphone.status(),
            microphoneMuted,
            sdkStopRequested || mic.listenerCount() > 0 || SystemClock.elapsedRealtime() < microphoneRequestedUntil,
        )
        return if (want) {
            microphoneCapture.start(producer = sdkStopRequested)
            microphoneCapture.lastError == null
        } else {
            val stopped = microphoneCapture.stop()
            if (stopped) mic.clear()
            stopped
        }
    }

    /** Migrate an old AppOps journal without restarting a live io process. */
    private fun restoreLegacyMicrophonePolicy() {
        if (settingsPrefs.getBoolean("mic_passthrough_applied", false)) {
            val result = root.runShell("cmd appops set com.yandex.io.sdk RECORD_AUDIO allow", 5_000)
            if (result.ok) settingsPrefs.edit().remove("mic_passthrough_applied").commit()
        }
    }

    /** One SSE line for the web General section (it refreshes on this event). */
    private fun emitGeneralEvent() {
        emitEvent("general") {
            put("master", masterEnabled)
            put("screen", engine.screenEnabled)
            put("mic_share", micShare)
            put("mic_passthrough", micPassthrough)
            put("ring_volume_enabled", settingsPrefs.getBoolean("ring_volume_enabled", true))
            put("ring_volume_step", settingsPrefs.getInt("ring_volume_step", 1))
            put("ring_volume_anim", settingsPrefs.getBoolean("ring_volume_anim", true))
        }
    }

    override fun setRingVolume(enabled: Boolean?, step: Int?, anim: Boolean?): Boolean {
        val edit = settingsPrefs.edit()
        enabled?.let { edit.putBoolean("ring_volume_enabled", it) }
        step?.let { edit.putInt("ring_volume_step", it.coerceIn(1, 5)) }
        anim?.let { edit.putBoolean("ring_volume_anim", it) }
        edit.apply()
        emitEvent("ring_volume") {
            put("enabled", settingsPrefs.getBoolean("ring_volume_enabled", true))
            put("step", settingsPrefs.getInt("ring_volume_step", 1))
            put("anim", settingsPrefs.getBoolean("ring_volume_anim", true))
        }
        emitGeneralEvent()
        updateStatusCache()
        return true
    }

    // ------------------------------------------ media animations + key remapping

    override fun setMediaAnimation(enabled: Boolean?, play: String?, pause: String?, stop: String?): Boolean {
        if (!::mediaAnimations.isInitialized) return false
        mediaAnimations.updateConfig(enabled, play, pause, stop)
        emitEvent("media_anim_config") {
            put("config", JSONObject(mediaAnimations.toJson()))
        }
        updateStatusCache()
        return true
    }

    override fun remapJson(): String {
        if (!::inputActions.isInitialized) {
            return JSONObject()
                .put("ok", true)
                .put("bindings", JSONArray())
                .put("actions", JSONArray())
                .toString()
        }
        val base = JSONObject(inputActions.bindingsJson())
        val actions = base.getJSONArray("actions")
        for (action in dynamicRemapActions()) actions.put(action)
        return base.toString()
    }

    override fun setRemapBinding(key: String, action: String): Boolean {
        if (!::inputActions.isInitialized) return false
        val inputKey = InputKey.entries.firstOrNull { it.name == key && it != InputKey.UNKNOWN } ?: return false
        if (!inputActions.setBinding(inputKey, action)) return false
        emitEvent("remap") {
            put("key", key)
            put("action", action)
        }
        updateStatusCache()
        return true
    }

    override fun resetRemapBindings(): Boolean {
        if (!::inputActions.isInitialized) return false
        inputActions.resetBindings()
        emitEvent("remap_reset") { }
        updateStatusCache()
        return true
    }

    override fun aliceButtonJson(choices: Boolean): String {
        val result = JSONObject().put("ok", true)
            .put("target", AliceLauncher.json(inputActions.aliceTarget() ?: AliceTarget("none")))
        if (choices) result.put("apps", aliceLauncher.choices())
        return result.toString()
    }

    override fun configureAliceButton(json: String, test: Boolean): String = try {
        val target = AliceLauncher.read(JSONObject(json))
        if (test) {
            launchAliceTarget(target, "test").toString()
        } else {
            if (target.type != "none") aliceLauncher.resolve(target)
            require(inputActions.setAliceTarget(target)) { "Не удалось сохранить действие кнопки" }
            emitEvent("remap") { put("key", "ALICE"); put("action", target.type) }
            aliceButtonJson()
        }
    } catch (error: Exception) { aliceFailure(error).toString() }

    private fun aliceFailure(error: Exception): JSONObject = JSONObject().put("ok", false).put("error", when (error) {
        is IllegalArgumentException -> error.message ?: "Проверьте параметры запуска"
        is SecurityException -> "Android запретил запуск выбранного действия"
        is org.json.JSONException -> "Неверный формат настройки кнопки"
        else -> "Не удалось запустить действие. Проверьте приложение и компонент"
    })

    private fun launchAliceTarget(target: AliceTarget, source: String): JSONObject {
        val result = try {
            aliceLauncher.launch(target)
            JSONObject().put("ok", true)
        } catch (error: Exception) { aliceFailure(error) }
        emitEvent("alice_launch") {
            put("source", source); put("type", target.type); put("ok", result.getBoolean("ok"))
            if (result.has("error")) put("error", result.getString("error"))
        }
        return result
    }

    override fun activateAlice(): Boolean {
        if (!rootAvailable) {
            emitEvent("alice_activated") {
                put("ok", false)
                put("error", "root unavailable")
            }
            return false
        }
        val woke = onAliceActivated()
        worker.execute { runCatching { root.runShell("input keyevent 219", 5_000L) } }
        emitEvent("alice_activated") {
            put("ok", true)
            put("woke_sdk", woke)
            put("source", "web")
        }
        return true
    }

    /**
     * Shared Alice wake-up: unfreezes io.sdk when the user froze it, pauses
     * the visualiser capture for a moment and reports whether io.sdk had to
     * be woken (true means the system never saw the physical button).
     */
    private fun onAliceActivated(): Boolean {
        val wasFrozen = sdkFrozen
        if (wasFrozen) scheduler.execute { runCatching { unfreezeSdk() } }
        alicePauseUntilMs = System.currentTimeMillis() + ALICE_CAPTURE_PAUSE_MS
        if (recorder.isRunning) {
            syncCaptureToMode()
            scheduler.schedule(
                { runCatching { syncCaptureToMode() } },
                ALICE_CAPTURE_PAUSE_MS + 1_500,
                TimeUnit.MILLISECONDS,
            )
        }
        return wasFrozen
    }

    /** Script and animation entries that extend the static action list. */
    private fun dynamicRemapActions(): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        if (!::plugins.isInitialized || !::animations.isInitialized) return out
        for (pack in plugins.packs()) {
            for (provider in pack.items(ModItemKind.SCRIPT)) {
                out.add(
                    JSONObject()
                        .put("id", "${InputActions.ACTION_SCRIPT}:${pack.id}/${provider.id}")
                        .put("title", "Скрипт: ${provider.name}"),
                )
            }
        }
        for (id in animations.ids) {
            out.add(
                JSONObject()
                    .put("id", "${InputActions.ACTION_ANIM}:$id")
                    .put("title", "Анимация: ${id.removeSuffix(".gif")}"),
            )
        }
        return out
    }

    /** [InputActions.Host] implementation; created once in [onCreate]. */
    private val inputActionsHost = object : InputActions.Host {
        override val engine: QuasarEngine get() = this@QuasarService.engine
        override val animations: AnimationStore get() = this@QuasarService.animations
        override val rootAvailable: Boolean get() = this@QuasarService.rootAvailable
        override val ringColorRgb: Int get() = engine.ringColor

        override fun execSu(command: String, timeoutMs: Long): Boolean =
            root.runShell(command, timeoutMs).ok

        override fun setMode(mode: String): Boolean = this@QuasarService.setMode(mode)

        override fun runScript(key: String): Boolean =
            runCatching { pluginHost.runOnce(key) }.getOrDefault(false)

        override fun onAliceActivated(): Boolean = this@QuasarService.onAliceActivated()

        override fun persistScreenEnabled(enabled: Boolean) =
            this@QuasarService.persistScreenEnabled(enabled)

        override fun persistRingEnabled(enabled: Boolean) =
            this@QuasarService.persistRingEnabled(enabled)

        override fun emitEvent(name: String, body: (JSONObject) -> Unit) =
            this@QuasarService.emitEvent(name, body)
    }

    override fun micPcm(maxSamples: Int): ShortArray {
        val count = maxSamples.coerceIn(16, 80_000)
        val deadline = SystemClock.elapsedRealtime() + 7_000L
        microphoneRequestedUntil = deadline + 1_000L
        worker.execute { syncPhysicalMicrophone() }
        while (mic.size() < count && SystemClock.elapsedRealtime() < deadline) {
            if (!microphone.status().active || microphoneCapture.lastError != null) break
            Thread.sleep(25L)
        }
        return mic.snapshot(count)
    }

    override fun micRms(): Double = mic.rms()

    override fun addEventListener(listener: (String) -> Unit): AutoCloseable = events.add(listener)

    override fun recentEvents(): List<String> = events.recent()

    override fun isRunning(): Boolean = true

    // -------------------------------------------------------------- helpers

    private fun updateStatusCache() {
        runCatching { statusJson() }
    }

    private fun emitEvent(name: String, block: JSONObject.() -> Unit = {}) {
        val json = JSONObject()
            .put("event", name)
            .put("ts", System.currentTimeMillis())
        json.block()
        val text = json.toString()
        events.emit(text)
        if (::eventWorker.isInitialized && !eventWorker.isShutdown) eventWorker.execute {
            if (::pluginLogs.isInitialized) runCatching { pluginLogs.event(text) }
        }
    }

    private fun localIp(): String {
        return try {
            for (nic in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp || nic.isLoopback) continue
                for (address in Collections.list(nic.inetAddresses)) {
                    if (address is Inet4Address && address.isSiteLocalAddress) {
                        return address.hostAddress ?: continue
                    }
                }
            }
            "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_quasar)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(pending)
            .build()
    }

    private fun updateNotification() {
        if (!serviceRunning) return
        val sdkText = when {
            !rootAvailable -> "io.sdk: no root"
            sdkFrozen -> "io.sdk: STOP"
            sdkRunning -> "io.sdk: RUN"
            else -> "io.sdk: off"
        }
        val text = if (autoEnabled) {
            "$sdkText · Авто → ${engine.mode.title} · :$HTTP_PORT"
        } else {
            "$sdkText · ${engine.mode.title} · :$HTTP_PORT"
        }
        runCatching {
            (getSystemService(NotificationManager::class.java))
                ?.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    companion object {
        private const val TAG = "QuasarService"
        private const val CHANNEL_ID = "quasar_openio_service"
        private const val NOTIFICATION_ID = 0x51A5
        const val HTTP_PORT = 8080
        const val IPC_PORT = 8081
        const val PCM_PORT = 8082
        const val LAUNCHER_ALIAS = "quasar.rubcut.openio.Launcher"

        const val ACTION_START = "quasar.rubcut.openio.action.START"
        const val ACTION_STOP = "quasar.rubcut.openio.action.STOP"
        const val ACTION_FREEZE = "quasar.rubcut.openio.action.FREEZE"
        const val ACTION_UNFREEZE = "quasar.rubcut.openio.action.UNFREEZE"
        const val ACTION_RESTART_PIPELINE = "quasar.rubcut.openio.action.RESTART_PIPELINE"

        /** Capture pause after an Alice activation so io.sdk gets a clean mic. */
        private const val ALICE_CAPTURE_PAUSE_MS = 12_000L

        @Volatile
        var serviceRunning: Boolean = false
            private set

        @Volatile
        var instance: QuasarService? = null
            private set

        fun lastStatus(): String = instance?.lastStatusJson ?: "{}"

        fun start(context: android.content.Context) {
            val intent = Intent(context, QuasarService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
