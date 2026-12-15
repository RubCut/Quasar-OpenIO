package quasar.rubcut.openio.data.bluetooth;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Looper;
import android.os.SystemClock;

/** Two privileged operations on the Station's Android 9 adapter. No user-supplied arguments. */
@SuppressLint("MissingPermission")
public final class BluetoothHelperMain {
    private BluetoothHelperMain() {}

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        Context context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        if (args.length != 1) throw new IllegalArgumentException();
        if (args[0].equals("discoverable")) {
            discoverable(context.getSystemService(BluetoothManager.class).getAdapter());
            return;
        }
        if (!args[0].equals("enable-sender")) throw new IllegalArgumentException();
        // Android 9's pm enable kills the entire Bluetooth process.
        context.getPackageManager().setComponentEnabledSetting(
                new ComponentName("com.android.bluetooth", "com.android.bluetooth.a2dp.A2dpService"),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP);
    }

    // TvSettings immediately returns RESULT_OK without making the adapter
    // discoverable. The Android 9 stack only stores the timeout in NVRAM.
    private static void discoverable(BluetoothAdapter adapter) throws Exception {
        int original = adapter.getScanMode();
        if (original != BluetoothAdapter.SCAN_MODE_CONNECTABLE) return;
        int visible = BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE;
        int timeout = (int) BluetoothAdapter.class.getMethod("getDiscoverableTimeout").invoke(adapter);
        java.lang.reflect.Method set = BluetoothAdapter.class.getMethod("setScanMode", int.class, int.class);
        Thread owner = new Thread(() -> {
            try { System.in.read(); } catch (java.io.IOException ignored) {}
        }, "openio-pair-owner");
        owner.setDaemon(true);
        owner.start();
        long until = SystemClock.elapsedRealtime() + 120_000;
        try {
            if (!Boolean.TRUE.equals(set.invoke(adapter, visible, timeout))) return;
            for (int i = 0; i < 40 && adapter.getScanMode() != visible; i++) Thread.sleep(50);
            if (adapter.getScanMode() != visible) return;
            while (owner.isAlive() && SystemClock.elapsedRealtime() < until && adapter.getScanMode() == visible) {
                Thread.sleep(250);
            }
        } finally {
            if (adapter.getScanMode() == visible) set.invoke(adapter, original, timeout);
        }
    }
}
