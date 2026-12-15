package quasar.rubcut.openio.data.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import quasar.rubcut.openio.data.root.RootShell
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Station Max, Android 9. User text is passed only to the public Bluetooth adapter API. */
@SuppressLint("MissingPermission") // BLUETOOTH and BLUETOOTH_ADMIN are install-time permissions on API 28.
internal class StationBluetooth(private val context: Context) : BluetoothBackend {
    private val shell = RootShell(5_000)
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    val enabled get() = adapter?.isEnabled == true
    val discoverable get() = adapter?.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
    private var pairing: Process? = null
    override var snapshot = ProfileSnapshot.parse("")
        private set

    override fun name(): String = adapter?.name ?: error("Имя Bluetooth недоступно")

    override fun rename(value: String) {
        check(adapter?.setName(value) == true) { "Не удалось изменить имя Bluetooth" }
        await("Bluetooth не подтвердил новое имя") { name() == value }
    }

    override fun profile(): ProfileState {
        val result = shell.run("dumpsys bluetooth_manager | grep -E '^  state:|^Profile: (A2dp|Avrcp)|" +
            "^A2DP (Source|Sink) State:|^  SDP A2DP (source|sink) handle:|^    Stream started: true|" +
            "^ +StateMachine: name=A2dp(Sink)?StateMachine state='")
        snapshot = ProfileSnapshot.parse(if (result.ok) result.output else "")
        return snapshot.state
    }

    override fun prepareSender() {
        val component = ComponentName("com.android.bluetooth", "com.android.bluetooth.${AudioRole.SENDER.service}")
        fun available() = context.packageManager.getComponentEnabledSetting(component) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        if (available()) return
        val result = shell.run("$helper enable-sender")
        check(result.ok && available()) { "Не удалось включить службу передачи Bluetooth" }
    }

    private val helper get() = "CLASSPATH=${RootShell.shellQuote(context.applicationInfo.sourceDir)} " +
        "exec /system/bin/app_process /system/bin ${BluetoothHelperMain::class.java.name}"

    @Synchronized fun showReceiver() {
        if (discoverable) return
        stopPairing()
        val process = shell.start("$helper discoverable")
        pairing = process
        try {
            await("Не удалось включить видимость Bluetooth") {
                check(process.isAlive) { "Не удалось включить видимость Bluetooth" }
                discoverable
            }
        } catch (e: Exception) {
            stopPairing()
            throw e
        }
    }

    @Synchronized fun stopPairing() {
        val process = pairing ?: return
        pairing = null
        runCatching { process.outputStream.close() }
        process.waitFor(1, TimeUnit.SECONDS)
        process.inputStream.close()
    }

    override fun setRunning(role: AudioRole, running: Boolean) {
        if (!running && (snapshot.connected || snapshot.transitioning)) disconnectAudio(role)
        service(role.service, running)
    }

    private fun withProfile(role: AudioRole, action: (BluetoothProfile) -> Unit) {
        val radio = checkNotNull(adapter)
        val id = if (role == AudioRole.SENDER) BluetoothProfile.A2DP else 11 // Android 9 A2DP_SINK
        val ready = CompletableFuture<BluetoothProfile>()
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (!ready.complete(proxy)) radio.closeProfileProxy(profile, proxy)
            }
            override fun onServiceDisconnected(profile: Int) = Unit
        }
        check(radio.getProfileProxy(context, listener, id)) { "Профиль Bluetooth недоступен" }
        try {
            action(ready.get(2, TimeUnit.SECONDS))
        } finally {
            if (!ready.cancel(false)) radio.closeProfileProxy(id, ready.getNow(null))
        }
    }

    // Let Android account for each outgoing connection before its state machine is destroyed.
    private fun disconnectAudio(role: AudioRole) {
        val message = "Отключите аудиоустройство Bluetooth и повторите переключение"
        try {
            withProfile(role) { proxy ->
                val disconnect = proxy.javaClass.getMethod("disconnect", BluetoothDevice::class.java)
                for (device in proxy.connectedDevices) disconnect.invoke(proxy, device)
                val active = intArrayOf(BluetoothProfile.STATE_CONNECTING, BluetoothProfile.STATE_CONNECTED, BluetoothProfile.STATE_DISCONNECTING)
                await(message) {
                    profile().role == role && !snapshot.connected && !snapshot.transitioning &&
                        proxy.getDevicesMatchingConnectionStates(active).isEmpty()
                }
            }
        } catch (e: Exception) {
            throw IllegalStateException(message, e)
        }
    }

    // Android 9 can remember a previous link after the role changes and skip
    // activation when the very same headset reconnects.
    fun activateOutput() = withProfile(AudioRole.SENDER) { proxy ->
        val device = proxy.connectedDevices.singleOrNull() ?: return@withProfile
        if (proxy.javaClass.getMethod("getActiveDevice").invoke(proxy) == null) {
            check(proxy.javaClass.getMethod("setActiveDevice", BluetoothDevice::class.java).invoke(proxy, device) == true)
        }
    }

    override fun selectControl(role: AudioRole) {
        check(snapshot.state == ProfileState.IDLE)
        val message = "Не удалось переключить управление воспроизведением Bluetooth"
        for (other in snapshot.controls - role) {
            service(other.control, false)
            await(message) { profile() == ProfileState.IDLE && other !in snapshot.controls }
        }
        if (role !in snapshot.controls) {
            service(role.control, true)
            await(message) { profile() == ProfileState.IDLE && snapshot.controls == setOf(role) }
        }
    }

    // The firmware's shutdown list only includes the stock receiver.
    fun stopExtraSender() = service(AudioRole.SENDER.service, false)

    private fun service(component: String, running: Boolean) {
        val state = if (running) 12 else 10 // BluetoothAdapter.STATE_ON / STATE_OFF
        val result = shell.run("am startservice --user 0 -n com.android.bluetooth/.$component " +
            "--es action com.android.bluetooth.btservice.action.STATE_CHANGED --ei android.bluetooth.adapter.extra.STATE $state")
        check(result.ok && !result.output.contains("Error:")) { "Не удалось переключить службу Bluetooth" }
    }

    override fun awaitProfile(expected: ProfileState) = await("Служба Bluetooth не подтвердила переключение") {
        profile() == expected && (expected == ProfileState.IDLE || snapshot.ready)
    }

    private fun await(message: String, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 4_000
        while (!ready()) {
            check(enabled && SystemClock.elapsedRealtime() < deadline) { message }
            Thread.sleep(120)
        }
    }
}
