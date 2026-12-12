package quasar.rubcut.openio.data.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Looper;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * Android 9 root app_process entry point. Public SDK classes suffice for capture;
 * reflection is confined to the system AudioPolicy API in this privileged process.
 *
 * Capture UNPROCESSED from the built-in 16-channel device, select physical channel 0,
 * and inject it into a recorder mix for ordinary microphone sources. No audio goes
 * to the speaker, no XML is edited, and no physical device is disconnected.
 * The recorder mix is unregistered by AudioService on this process's binder death.
 *
 * stdin: MUTE / LIVE heartbeats every 500 ms, STOP or EOF to release everything.
 * A lost heartbeat closes the gate after 1500 ms and stops the helper after 3000 ms.
 * This class never changes AppOps, io's process, or system microphone mute.
 */
public final class MicrophoneBridgeMain {
    private static final int RATE = 48000;
    private static final int CHANNELS = 16;
    private static final int FRAMES = 960;
    private static volatile boolean running = true;
    private static volatile boolean muted = true;
    private static volatile long heartbeat = SystemClock.elapsedRealtime();
    private static volatile AudioRecord recorder;
    private static volatile AudioTrack track;
    private static Object policy;
    private static AudioManager audio;

    private MicrophoneBridgeMain() {}

    public static void main(String[] args) {
        try {
            if (args.length < 1 || !args[0].matches("[0-9]+")) {
                throw new IllegalArgumentException("owner PID is required");
            }
            final File owner = new File("/proc/" + args[0]);
            final boolean probe = args.length > 1 && args[1].equals("probe");
            final boolean routeProbe = args.length > 1 && args[1].equals("route-probe");
            final boolean clientProbe = args.length > 1 && args[1].equals("client-probe");
            Thread control = new Thread(() -> readCommands(), "openio-mic-control");
            control.setDaemon(true);
            control.start();
            Thread watchdog = new Thread(() -> {
                try {
                    while (running) {
                        if (!owner.isDirectory() || SystemClock.elapsedRealtime() - heartbeat > 3000) {
                            running = false;
                            closeCapture();
                            break;
                        }
                        Thread.sleep(250);
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }, "openio-mic-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();

            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            Context context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
            audio = context.getSystemService(AudioManager.class);
            if (routeProbe) {
                probeRoute(context);
                return;
            }
            if (clientProbe) {
                probeClient();
                return;
            }
            AudioTrack output = null;
            short[] stereo = new short[FRAMES * 2];
            if (!probe) {
                // Android 9 enables the virtual input at play(), invalidating old inputs.
                // The physical source must be opened AFTER this transition.
                output = createRecorderMix(context);
                track = output;
                if (output == null || output.getState() != AudioTrack.STATE_INITIALIZED) {
                    throw new IllegalStateException("Microphone injection track was not initialized");
                }
                output.play();
                writeAll(output, stereo, stereo.length);
                // Android 9 does not expose REMOTE_SUBMIX in AudioDeviceInfo/getRoutedDevice().
                // createAudioTrackSource uses USAGE_VIRTUAL_SOURCE + the registered mix's address:
                // AudioPolicy rejects an unmatched virtual source instead of falling back to speakers.
            }
            AudioDeviceInfo builtIn = null;
            for (AudioDeviceInfo device : audio.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                if (device.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                    builtIn = device;
                    break;
                }
            }
            if (builtIn == null) throw new IllegalStateException("Built-in microphone is unavailable");
            AudioRecord input = createInput(MediaRecorder.AudioSource.UNPROCESSED,
                new AudioFormat.Builder().setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelIndexMask(0xffff).build(), 6144 * CHANNELS * 2);
            recorder = input;
            if (!running) return;
            if (!input.setPreferredDevice(builtIn)) {
                throw new IllegalStateException("Built-in microphone routing was rejected");
            }
            input.startRecording();
            if (input.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("Built-in microphone capture did not start");
            }
            short[] raw = new short[FRAMES * CHANNELS];
            int count = input.read(raw, 0, raw.length, AudioRecord.READ_BLOCKING);
            AudioDeviceInfo routed = input.getRoutedDevice();
            System.out.println("OPENIO_MIC_INPUT session=" + input.getAudioSessionId()
                + " rate=" + input.getSampleRate() + " channels=" + input.getChannelCount()
                + " samples=" + count + " type=" + (routed == null ? -1 : routed.getType()));
            System.out.flush();
            if (probe && count > 0) {
                probe(input, raw, count);
                return;
            }
            if (count <= 0 || routed == null || routed.getType() != AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                throw new IllegalStateException("Capture was not routed to the built-in microphone");
            }
            if (input.getFormat().getChannelCount() != CHANNELS || input.getSampleRate() != RATE) {
                throw new IllegalStateException("Unexpected built-in microphone format");
            }
            if (!running) return;
            System.out.println("OPENIO_MIC_READY");
            System.out.flush();
            while (running) {
                count = input.read(raw, 0, raw.length, AudioRecord.READ_BLOCKING);
                if (!running) break;
                if (count <= 0 || count % CHANNELS != 0) {
                    throw new IllegalStateException("Microphone read failed: " + count);
                }
                final boolean gate = muted || SystemClock.elapsedRealtime() - heartbeat > 1500
                    || audio.isMicrophoneMute();
                int frames = count / CHANNELS;
                for (int i = 0; i < frames; i++) {
                    // Do not average reference/output channels into microphone audio.
                    short sample = gate ? 0 : raw[i * CHANNELS];
                    stereo[i * 2] = sample;
                    stereo[i * 2 + 1] = sample;
                }
                writeAll(output, stereo, frames * 2);
            }
        } catch (Throwable error) {
            Throwable cause = error;
            while (cause.getCause() != null) cause = cause.getCause();
            System.out.println("OPENIO_MIC_ERROR " + cause.getClass().getSimpleName() + ": "
                + String.valueOf(cause.getMessage()).replace('\n', ' '));
            System.out.flush();
        } finally {
            running = false;
            closeCapture();
            closePolicy();
            // ActivityThread creates binder threads which would otherwise retain this process.
            System.exit(0);
        }
    }

    private static void readCommands() {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in))) {
            String line;
            while (running && (line = reader.readLine()) != null) {
                if (line.equals("STOP")) break;
                if (line.equals("MUTE") || line.equals("LIVE")) {
                    muted = !line.equals("LIVE");
                    heartbeat = SystemClock.elapsedRealtime();
                }
            }
        } catch (Exception ignored) {
            // EOF or broken owner pipe is a release request, never permission to keep recording.
        } finally {
            muted = true;
            running = false;
            closeCapture();
        }
    }

    private static AudioTrack createRecorderMix(Context context) throws Exception {
        Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object rules = ruleBuilderClass.getConstructor().newInstance();
        int captureRule = ruleClass.getField("RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET").getInt(null);
        Method capturePreset = AudioAttributes.Builder.class.getMethod("setCapturePreset", int.class);
        for (int source : new int[] {MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.CAMCORDER}) {
            AudioAttributes.Builder attributes = new AudioAttributes.Builder();
            capturePreset.invoke(attributes, source);
            ruleBuilderClass.getMethod("addRule", AudioAttributes.class, int.class)
                .invoke(rules, attributes.build(), captureRule);
        }
        Object rule = ruleBuilderClass.getMethod("build").invoke(rules);
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
        AudioFormat format = new AudioFormat.Builder().setSampleRate(RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build();
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, format);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder,
            mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null));
        Object mix = mixBuilderClass.getMethod("build").invoke(mixBuilder);
        Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object builder = policyBuilderClass.getConstructor(Context.class).newInstance(context);
        policyBuilderClass.getMethod("addMix", mixClass).invoke(builder, mix);
        policy = policyBuilderClass.getMethod("build").invoke(builder);
        int result = (Integer) AudioManager.class.getMethod("registerAudioPolicy", policyClass)
            .invoke(audio, policy);
        if (result != 0) { // AudioManager.SUCCESS is hidden on the public compile SDK.
            throw new IllegalStateException("Microphone policy registration failed: " + result);
        }
        return (AudioTrack) policyClass.getMethod("createAudioTrackSource", mixClass).invoke(policy, mix);
    }

    private static void writeAll(AudioTrack output, short[] data, int count) {
        int written = 0;
        while (running && written < count) {
            int n = output.write(data, written, count - written, AudioTrack.WRITE_BLOCKING);
            if (n <= 0) throw new IllegalStateException("Microphone injection failed: " + n);
            written += n;
        }
    }

    private static AudioRecord createInput(int source, AudioFormat format, int bytes) {
        try {
            return new AudioRecord.Builder().setAudioSource(source).setAudioFormat(format)
                .setBufferSizeInBytes(bytes).build();
        } catch (SecurityException denied) {
            // This entry point runs as root, but AudioService/AppOps can still reject capture.
            throw new IllegalStateException("Android denied microphone recording permission", denied);
        }
    }

    /** Ordinary MIC/mono/16 kHz client; no preferred device, AudioPolicy, or sample file. */
    private static void probeClient() {
        AudioRecord input = createInput(MediaRecorder.AudioSource.MIC,
            new AudioFormat.Builder().setSampleRate(16000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build(), 16384);
        recorder = input;
        input.startRecording();
        if (input.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IllegalStateException("Ordinary mono microphone capture did not start");
        }
        System.out.println("OPENIO_MIC_CLIENT session=" + input.getAudioSessionId());
        System.out.flush();
        short[] data = new short[320];
        double energy = 0;
        long samples = 0;
        for (int chunk = 0; running && chunk < 100; chunk++) {
            int count = input.read(data, 0, data.length, AudioRecord.READ_BLOCKING);
            if (count <= 0) throw new IllegalStateException("Ordinary microphone read failed: " + count);
            for (int i = 0; i < count; i++) energy += (double) data[i] * data[i];
            samples += count;
        }
        System.out.println("OPENIO_MIC_CLIENT_PROBE rate=" + input.getSampleRate()
            + " channels=" + input.getChannelCount() + " samples=" + samples
            + " rms=" + Math.round(Math.sqrt(energy / Math.max(1, samples))));
        System.out.flush();
    }

    /** A short synthetic signal in the virtual input only, for an explicitly scheduled route test. */
    private static void probeRoute(Context context) throws Exception {
        AudioTrack output = createRecorderMix(context);
        track = output;
        output.play();
        AudioRecord input = createInput(MediaRecorder.AudioSource.MIC,
            new AudioFormat.Builder().setSampleRate(16000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build(), 16384);
        recorder = input;
        input.startRecording();
        if (input.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
            throw new IllegalStateException("Virtual mono microphone capture did not start");
        }
        short[] source = new short[FRAMES * 2];
        for (int frame = 0; frame < FRAMES; frame++) {
            source[frame * 2] = source[frame * 2 + 1] = (short) ((frame % 96 < 48) ? 1000 : -1000);
        }
        short[] captured = new short[FRAMES / 3];
        double energy = 0;
        long samples = 0;
        for (int chunk = 0; running && chunk < 100; chunk++) {
            writeAll(output, source, source.length);
            int count = input.read(captured, 0, captured.length, AudioRecord.READ_BLOCKING);
            if (count <= 0) throw new IllegalStateException("Virtual microphone read failed: " + count);
            for (int i = 0; i < count; i++) energy += (double) captured[i] * captured[i];
            samples += count;
        }
        AudioDeviceInfo from = input.getRoutedDevice();
        AudioDeviceInfo to = output.getRoutedDevice();
        System.out.println("OPENIO_MIC_ROUTE_PROBE rate=" + input.getSampleRate()
            + " channels=" + input.getChannelCount() + " samples=" + samples
            + " rms=" + Math.round(Math.sqrt(energy / Math.max(1, samples)))
            + " input_type=" + (from == null ? -1 : from.getType())
            + " output_type=" + (to == null ? -1 : to.getType()));
        System.out.flush();
    }

    /** Two seconds of channel levels only; does not save or transmit microphone samples. */
    private static void probe(AudioRecord input, short[] raw, int count) {
        double[] energy = new double[CHANNELS];
        long frames = 0;
        for (int chunk = 0; running && chunk < 100; chunk++) {
            if (count <= 0 || count % CHANNELS != 0) throw new IllegalStateException("Probe read failed");
            for (int i = 0; i < count; i++) energy[i % CHANNELS] += (double) raw[i] * raw[i];
            frames += count / CHANNELS;
            count = input.read(raw, 0, raw.length, AudioRecord.READ_BLOCKING);
        }
        StringBuilder levels = new StringBuilder("OPENIO_MIC_PROBE frames=" + frames + " rms=");
        for (double value : energy) levels.append(Math.round(Math.sqrt(value / Math.max(1L, frames)))).append(',');
        System.out.println(levels);
        System.out.flush();
    }

    private static synchronized void closeCapture() {
        AudioRecord input = recorder;
        recorder = null;
        if (input != null) {
            try { input.stop(); } catch (Exception ignored) {}
            try { input.release(); } catch (Exception ignored) {}
        }
        AudioTrack output = track;
        track = null;
        if (output != null) {
            try { output.pause(); output.flush(); output.release(); } catch (Exception ignored) {}
        }
    }

    private static void closePolicy() {
        if (policy == null || audio == null) return;
        try {
            AudioManager.class.getMethod("unregisterAudioPolicy", policy.getClass()).invoke(audio, policy);
        } catch (Exception ignored) {
            // AudioService also unregisters the policy when our binder dies at process exit.
        }
        policy = null;
    }
}
