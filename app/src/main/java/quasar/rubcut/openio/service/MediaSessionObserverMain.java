package quasar.rubcut.openio.service;

import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** Read-only root observer: no notification access, media commands or metadata. */
public final class MediaSessionObserverMain {
    private static volatile boolean running = true;
    private static volatile long heartbeat = SystemClock.elapsedRealtime();
    private static final Map<MediaSession.Token, Subscription> subscriptions = new LinkedHashMap<>();
    private static Handler handler;
    private static MediaSessionManager manager;

    private static final class Subscription extends MediaController.Callback {
        final MediaController controller;
        Subscription(MediaController value) { controller = value; }
        @Override public void onPlaybackStateChanged(PlaybackState state) { publish(); }
        @Override public void onSessionDestroyed() { refresh(manager.getActiveSessions(null)); }
    }

    private MediaSessionObserverMain() {}

    public static void main(String[] args) {
        try {
            if (args.length != 1 || !args[0].matches("[0-9]+")) throw new IllegalArgumentException("owner PID required");
            File owner = new File("/proc/" + args[0]);
            Thread control = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in))) {
                    String line;
                    while (running && (line = reader.readLine()) != null) {
                        if (line.equals("STOP")) break;
                        if (line.equals("LIVE")) heartbeat = SystemClock.elapsedRealtime();
                    }
                } catch (Exception ignored) {
                    // EOF releases the observer when the owning app exits.
                } finally { System.exit(0); }
            }, "openio-media-control");
            control.setDaemon(true);
            control.start();
            Thread watchdog = new Thread(() -> {
                while (running) {
                    if (!owner.isDirectory() || SystemClock.elapsedRealtime() - heartbeat > 3000) System.exit(0);
                    try { Thread.sleep(250); } catch (InterruptedException ignored) { return; }
                }
            }, "openio-media-owner");
            watchdog.setDaemon(true);
            watchdog.start();

            Looper.prepareMainLooper();
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            Context context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
            handler = new Handler(Looper.getMainLooper());
            manager = context.getSystemService(MediaSessionManager.class);
            manager.addOnActiveSessionsChangedListener(MediaSessionObserverMain::refresh, null, handler);
            refresh(manager.getActiveSessions(null));
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    publish();
                    handler.postDelayed(this, 500);
                }
            }, 500);
            Looper.loop();
        } catch (Throwable error) {
            System.out.println("OPENIO_MEDIA_ERROR " + error.getClass().getSimpleName());
            System.out.flush();
        } finally {
            running = false;
            System.exit(0);
        }
    }

    private static void refresh(List<MediaController> controllers) {
        for (Subscription old : subscriptions.values()) old.controller.unregisterCallback(old);
        subscriptions.clear();
        for (MediaController controller : controllers) {
            Subscription entry = new Subscription(controller);
            subscriptions.put(controller.getSessionToken(), entry);
            controller.registerCallback(entry, handler);
        }
        publish();
    }

    private static void publish() {
        StringBuilder states = new StringBuilder();
        TreeSet<String> playing = new TreeSet<>();
        for (Subscription entry : subscriptions.values()) {
            PlaybackState state = entry.controller.getPlaybackState();
            if (state == null) continue;
            int code = state.getState();
            if (states.length() > 0) states.append(',');
            states.append(code);
            if (code == PlaybackState.STATE_PLAYING || code == PlaybackState.STATE_FAST_FORWARDING || code == PlaybackState.STATE_REWINDING) {
                String pkg = entry.controller.getPackageName();
                if (pkg.matches("[A-Za-z0-9_.]+")) playing.add(pkg);
            }
        }
        System.out.println("OPENIO_MEDIA\t" + SystemClock.elapsedRealtime() + "\t" + states + "\t" + String.join(",", playing));
        System.out.flush();
    }
}
