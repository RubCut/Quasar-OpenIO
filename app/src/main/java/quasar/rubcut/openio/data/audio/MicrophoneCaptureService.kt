package quasar.rubcut.openio.data.audio

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.*
import android.util.Log
import quasar.rubcut.openio.domain.audio.Pcm48To16

/** Ordinary Android microphone client, isolated from the display/controller process. */
class MicrophoneCaptureService : Service() {
    @Volatile private var capturing = false
    @Volatile private var parentPulseAt = 0L
    @Volatile private var progressAt = 0L
    private var captureThread: Thread? = null
    private val main = Handler(Looper.getMainLooper())
    private val inbox = Messenger(Handler(Looper.getMainLooper()) { message ->
        when (message.what) {
            START -> if (!capturing && message.replyTo != null) begin(message.replyTo, message.arg1 == 1)
            PULSE -> parentPulseAt = SystemClock.elapsedRealtime()
            STOP -> capturing = false
        }
        true
    })
    private val watchdog = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (captureThread?.isAlive == true &&
                (now - parentPulseAt > DEADLINE_MS || now - progressAt > DEADLINE_MS)) {
                // Killing this process releases its AudioRecord Binder ownership;
                // it cannot leave a blocked native call inside the main OpenIO process.
                Process.killProcess(Process.myPid())
                return
            }
            main.postDelayed(this, 500L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        main.post(watchdog)
    }

    override fun onBind(intent: Intent?): IBinder = inbox.binder

    private fun begin(client: Messenger, producer: Boolean) {
        capturing = true
        parentPulseAt = SystemClock.elapsedRealtime()
        progressAt = parentPulseAt
        captureThread = Thread({ capture(client, producer) }, "openio-microphone-capture").apply { start() }
    }

    private fun capture(client: Messenger, producer: Boolean) {
        var record: AudioRecord? = null
        val decimator = Pcm48To16()
        // Read up to 100 ms at CAPTURE_RATE; CHUNK always carries OUTPUT_RATE PCM.
        val channels = if (producer) 16 else 1
        val samples = ShortArray(CAPTURE_RATE / 10 * channels)
        try {
            check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                "Разрешите приложению доступ к микрофону"
            }
            val audio = getSystemService(AudioManager::class.java)
            check(!audio.isMicrophoneMute) { "Микрофон выключен в Android" }
            val builtin = checkNotNull(audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.isSource && it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }) {
                "Встроенный микрофон недоступен"
            }
            // With SDK stopped, own its original index16 stream. The reviewed
            // HAL taps that sole physical read for Gemini's separate mono input.
            val format = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(CAPTURE_RATE).apply {
                    if (producer) setChannelIndexMask(0xffff)
                    else setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                }.build()
            record = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(format).setBufferSizeInBytes(CAPTURE_RATE * channels * 2 / 5).build()
            check(record.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord не инициализирован" }
            check(record.channelCount == channels && record.sampleRate == CAPTURE_RATE &&
                record.audioFormat == AudioFormat.ENCODING_PCM_16BIT) { "Неожиданный формат микрофона" }
            // setPreferredDevice after construction reopens this vendor input
            // with an incompatible HAL rate. Validate the actual default route.
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord не начал запись" }
            val routeDeadline = SystemClock.elapsedRealtime() + ROUTE_WAIT_MS
            while (capturing && record.routedDevice == null && SystemClock.elapsedRealtime() < routeDeadline) {
                Thread.sleep(10)
            }
            if (!capturing) return
            requireBuiltInRoute(record.routedDevice, builtin)
            Log.i(TAG, "Microphone session=${record.audioSessionId} device=${builtin.id}: $CAPTURE_RATE -> $OUTPUT_RATE Hz channels=$channels producer=$producer")
            var lastMuted = false
            while (capturing && SystemClock.elapsedRealtime() - parentPulseAt <= DEADLINE_MS) {
                requireBuiltInRoute(record.routedDevice, builtin)
                val mutedBefore = audio.isMicrophoneMute
                if (mutedBefore != lastMuted) decimator.reset()
                lastMuted = mutedBefore
                val count = record.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
                requireBuiltInRoute(record.routedDevice, builtin)
                check(count >= 0) { "AudioRecord.read=$count" }
                val mutedAfter = audio.isMicrophoneMute
                if (mutedAfter != lastMuted) decimator.reset()
                lastMuted = mutedAfter
                if (count == 0) { Thread.sleep(10); continue }
                progressAt = SystemClock.elapsedRealtime()
                // Discard the whole read if either side was muted, including unmute.
                val discard = mutedBefore || mutedAfter || !capturing
                if (discard) samples.fill(0, 0, count)
                check(count % channels == 0) { "Неполный кадр микрофона" }
                // Channel zero is the same physical channel used by the HAL tap.
                val physical = if (producer) ShortArray(count / channels) { samples[it * channels] } else samples
                val mono = decimator.process(physical, count / channels)
                if (producer) physical.fill(0)
                samples.fill(0, 0, count)
                if (discard) mono.fill(0)
                val mutedAtPublish = audio.isMicrophoneMute
                if (mutedAtPublish != lastMuted) decimator.reset()
                lastMuted = mutedAtPublish
                if (mutedAtPublish || !capturing) mono.fill(0)
                requireBuiltInRoute(record.routedDevice, builtin)
                if (mono.isNotEmpty() && capturing) client.send(Message.obtain(null, CHUNK).apply {
                    data = Bundle().apply { putShortArray("pcm", mono) }
                })
            }
        } catch (error: Exception) {
            Log.w(TAG, "Microphone capture failed", error)
            runCatching { client.send(Message.obtain(null, ERROR).apply {
                data = Bundle().apply { putString("error", error.message ?: error.javaClass.simpleName) }
            }) }
        } finally {
            capturing = false
            decimator.reset()
            samples.fill(0)
            runCatching { record?.stop() }
            runCatching { record?.release() }
            runCatching { client.send(Message.obtain(null, STOPPED)) }
            main.post { stopSelf() }
        }
    }

    private fun requireBuiltInRoute(actual: AudioDeviceInfo?, expected: AudioDeviceInfo) {
        if (actual == null || actual.id != expected.id ||
            actual.type != AudioDeviceInfo.TYPE_BUILTIN_MIC || !actual.isSource) {
            Log.w(TAG, "Microphone route mismatch: expected=${expected.id}/${expected.type}, actual=${actual?.id}/${actual?.type}")
            error("Android не подтвердил выбранный встроенный микрофон")
        }
    }

    override fun onDestroy() {
        capturing = false
        // Keep the watchdog alive until a possibly blocked native teardown ends.
        if (captureThread?.isAlive != true) main.removeCallbacks(watchdog)
        super.onDestroy()
    }

    companion object {
        const val START = 1
        const val PULSE = 2
        const val STOP = 3
        const val CHUNK = 4
        const val ERROR = 5
        const val STOPPED = 6
        private const val TAG = "OpenIOMicrophone"
        private const val CAPTURE_RATE = Pcm48To16.CAPTURE_RATE
        private const val OUTPUT_RATE = Pcm48To16.OUTPUT_RATE
        private const val ROUTE_WAIT_MS = 1_000L
        private const val DEADLINE_MS = 4_000L
    }
}
