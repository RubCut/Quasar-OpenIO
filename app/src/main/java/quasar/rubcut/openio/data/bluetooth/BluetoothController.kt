package quasar.rubcut.openio.data.bluetooth

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class BluetoothController(private val context: Context, private val hasRoot: () -> Boolean) {
    private val prefs = context.getSharedPreferences("bluetooth", Context.MODE_PRIVATE)
    private val backend = StationBluetooth(context)
    private val profiles = BluetoothProfiles(backend)
    private val audio = context.getSystemService(AudioManager::class.java)
    @Volatile var audioOutput = false
        private set
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshOutput()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshOutput()
        private fun refreshOutput() {
            audioOutput = audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } == true
        }
    }
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "openio-bluetooth") }
    private val busy = AtomicBoolean()
    private val supported = Build.DEVICE == "yandexstation_2" && Build.VERSION.SDK_INT == 28
    @Volatile private var current = ProfileState.UNKNOWN
    @Volatile private var adapterName: String? = null
    @Volatile private var failure: String? = null
    @Volatile private var enabled = false
    @Volatile private var inputConnected = false
    @Volatile private var outputConnected = false
    @Volatile private var discoverable = false
    @Volatile private var receiving = false
    val playing get() = enabled && current == ProfileState.RECEIVER && receiving

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0)
                    if (state == BluetoothAdapter.STATE_ON) {
                        worker.schedule(::restore, 1, TimeUnit.SECONDS)
                    } else {
                        if (state == BluetoothAdapter.STATE_TURNING_OFF && current == ProfileState.SENDER) {
                            worker.execute {
                                runCatching { backend.stopExtraSender() }
                                    .onFailure { Log.w("OpenIOBluetooth", "Sender shutdown failed", it) }
                            }
                        }
                        enabled = false
                        current = ProfileState.UNKNOWN
                        adapterName = null
                        inputConnected = false
                        outputConnected = false
                        discoverable = false
                        receiving = false
                    }
                }
                BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED -> if (enabled) adapterName = intent.getStringExtra(BluetoothAdapter.EXTRA_LOCAL_NAME)
                BluetoothAdapter.ACTION_SCAN_MODE_CHANGED -> discoverable = backend.discoverable
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                    outputConnected = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED
                    if (outputConnected) checkOutput()
                }
                SINK_PLAYING -> receiving = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothA2dp.STATE_PLAYING
                SINK_CONNECTION -> {
                    inputConnected = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED
                    if (!inputConnected) receiving = false
                }
            }
        }
    }

    fun start() {
        if (!supported) return
        audio?.registerAudioDeviceCallback(devices, null)
        context.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothAdapter.ACTION_LOCAL_NAME_CHANGED)
            addAction(BluetoothAdapter.ACTION_SCAN_MODE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(SINK_PLAYING)
            addAction(SINK_CONNECTION)
        })
        worker.execute(::restore)
        // KernelSU may become available after service startup, or the radio may
        // have restarted while a previous operation was finishing.
        worker.scheduleWithFixedDelay({
            if (hasRoot() && backend.enabled && (!enabled || current == ProfileState.UNKNOWN)) restore()
        }, 5, 10, TimeUnit.SECONDS)
    }

    fun close() {
        if (supported) audio?.unregisterAudioDeviceCallback(devices)
        if (supported) runCatching { context.unregisterReceiver(receiver) }
        worker.shutdownNow()
        runCatching { backend.stopPairing() }
    }

    private fun settings(): BluetoothSettings {
        val original = adapterName.orEmpty()
        val mode = prefs.getString("mode", null)?.let(AudioRole::parse) ?: current.role ?: AudioRole.RECEIVER
        return BluetoothSettings(mode, prefs.getString("receiver_name", null) ?: original,
            prefs.getString("sender_name", null) ?: original)
    }

    fun status(): JSONObject {
        val saved = settings()
        return JSONObject().put("supported", supported).put("enabled", enabled).put("busy", busy.get())
            .put("audio_output", audioOutput).put("receiving", playing)
            .put("connected", if (current == ProfileState.SENDER) outputConnected || audioOutput else current == ProfileState.RECEIVER && inputConnected)
            .put("discoverable", discoverable)
            .put("mode", current.role?.id ?: JSONObject.NULL).put("name", adapterName ?: JSONObject.NULL)
            .put("receiver_name", saved.receiver).put("sender_name", saved.sender)
            .put("error", failure ?: JSONObject.NULL)
    }

    private fun readAdapter() {
        enabled = backend.enabled
        discoverable = enabled && backend.discoverable
        adapterName = if (enabled) backend.name() else null
        current = if (enabled && hasRoot()) backend.profile() else ProfileState.UNKNOWN
        readStream()
    }

    private fun readStream() {
        inputConnected = current == ProfileState.RECEIVER && backend.snapshot.connected
        outputConnected = current == ProfileState.SENDER && backend.snapshot.connected
        receiving = current == ProfileState.RECEIVER && backend.snapshot.streaming
    }

    private fun checkOutput() {
        worker.schedule({
            if (!outputConnected || audioOutput || current != ProfileState.SENDER || !enabled) return@schedule
            if (!busy.compareAndSet(false, true)) {
                checkOutput()
                return@schedule
            }
            try {
                backend.activateOutput()
            } catch (e: Exception) {
                Log.w("OpenIOBluetooth", "Could not activate A2DP output", e)
            } finally {
                busy.set(false)
            }
        }, 1200, TimeUnit.MILLISECONDS)
    }

    // A direct GET also detects profile changes made outside OpenIO. The fast
    // dashboard status uses events and never waits for a root command.
    fun inspect(): String {
        if (supported && hasRoot() && busy.compareAndSet(false, true)) {
            try {
                readAdapter()
            } catch (e: Exception) {
                failure = e.message
            } finally {
                busy.set(false)
            }
        }
        return status().put("ok", true).toString()
    }

    private fun restore() {
        if (!hasRoot()) return
        if (!busy.compareAndSet(false, true)) {
            worker.schedule(::restore, 1, TimeUnit.SECONDS)
            return
        }
        try {
            readAdapter()
            if (!enabled) return
            if (current == ProfileState.UNKNOWN) {
                Thread.sleep(750)
                readAdapter()
            }
            val saved = settings()
            if (current == ProfileState.IDLE || (current.role != null && !backend.snapshot.ready) || (prefs.contains("mode") &&
                    (saved.role != current.role || saved.activeName != adapterName))) {
                profiles.apply(current, saved) {}
                readAdapter()
            }
            failure = if (current.role == null || !backend.snapshot.ready) "Не удалось определить профиль Bluetooth" else null
            if (outputConnected) checkOutput()
        } catch (e: Exception) {
            failure = e.message
            runCatching { readAdapter() }
        } finally {
            busy.set(false)
        }
    }

    fun change(mode: String?, receiverName: String?, senderName: String?, pair: Boolean): String {
        fun errorResponse(message: String) = JSONObject().put("ok", false).put("error", message).toString()
        if (!supported || !hasRoot()) return errorResponse("Управление Bluetooth недоступно")
        if (!busy.compareAndSet(false, true)) return errorResponse("Bluetooth уже переключается")
        try {
            readAdapter()
            if (!enabled) return errorResponse("Bluetooth выключен")
            if (pair) {
                when (current.role) {
                    AudioRole.SENDER -> {
                        val intent = Intent("com.google.android.intent.action.CONNECT_INPUT")
                            .setPackage("com.android.tv.settings").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        check(intent.resolveActivity(context.packageManager) != null) { "Окно сопряжения Android недоступно" }
                        context.startActivity(intent)
                    }
                    AudioRole.RECEIVER -> {
                        backend.showReceiver()
                        discoverable = backend.discoverable
                    }
                    null -> return errorResponse("Не удалось определить режим Bluetooth")
                }
                failure = null
                return status().put("busy", false).put("ok", true).toString()
            }
            val next = settings().updated(mode, receiverName, senderName)
            if (next.role != current.role) {
                backend.stopPairing()
                discoverable = backend.discoverable
            }
            profiles.apply(current, next) {
                check(prefs.edit().putString("mode", next.role.id).putString("receiver_name", next.receiver)
                    .putString("sender_name", next.sender).commit()) { "Не удалось сохранить настройки Bluetooth" }
            }
            current = if (next.role == AudioRole.SENDER) ProfileState.SENDER else ProfileState.RECEIVER
            readStream()
            if (outputConnected) checkOutput()
            adapterName = next.activeName
            failure = null
        } catch (e: IllegalArgumentException) {
            return errorResponse(e.message ?: "Проверьте настройки Bluetooth")
        } catch (e: Exception) {
            failure = e.message ?: "Ошибка Bluetooth"
            runCatching { readAdapter() }
            return errorResponse(failure.orEmpty())
        } finally {
            busy.set(false)
        }
        return status().put("ok", true).toString()
    }

    private companion object {
        const val SINK_PLAYING = "android.bluetooth.a2dp-sink.profile.action.PLAYING_STATE_CHANGED"
        const val SINK_CONNECTION = "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED"
    }
}
