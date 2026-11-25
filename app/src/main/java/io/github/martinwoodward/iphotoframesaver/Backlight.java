package io.github.martinwoodward.iphotoframesaver;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import io.github.martinwoodward.iphotoframesaver.core.BacklightController;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Root-only overnight backlight control. All root commands run serially on one background thread
 * with a bounded timeout; callers state the desired state and the latest request always wins.
 */
final class Backlight {
    interface Callback { void done(boolean off, String error); }

    static final long COMMAND_TIMEOUT_MS = 8000;
    static final long WATCHDOG_MS = 60_000;
    private static Backlight instance;

    private final Context context;
    private final Settings settings;
    private final BacklightController controller;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "frame-backlight"));
    private final Handler main = new Handler(Looper.getMainLooper());
    private final boolean watchdog;
    private volatile boolean wantOff;

    static synchronized Backlight get(Context context) {
        if (instance == null) {
            Context app = context.getApplicationContext();
            instance = new Backlight(app, new Settings(app), new RootNode(), true);
        }
        return instance;
    }

    Backlight(Context context, Settings settings, BacklightController.Node node, boolean watchdog) {
        this.context = context;
        this.settings = settings;
        this.watchdog = watchdog;
        controller = new BacklightController(node, new BacklightController.Store() {
            @Override public int saved() { return settings.backlightRestore(); }
            @Override public boolean save(int value) { return settings.prefs.edit().putInt(Settings.BACKLIGHT_RESTORE, value).commit(); }
            @Override public boolean clear() { return settings.prefs.edit().remove(Settings.BACKLIGHT_RESTORE).commit(); }
        });
    }

    boolean wantsOff() { return wantOff; }

    /** Requests backlight off or restored. The callback runs on the main thread. */
    void request(boolean off, Callback callback) {
        wantOff = off;
        worker.execute(() -> {
            boolean target = wantOff;
            String error = null;
            try {
                if (target) controller.off(); else controller.restore();
                settings.prefs.edit().remove(Settings.BACKLIGHT_ERROR).apply();
            } catch (IOException | RuntimeException e) {
                error = message(target, e);
                settings.prefs.edit().putString(Settings.BACKLIGHT_ERROR, error).apply();
                android.util.Log.w("FrameSaver", error);
            }
            if (watchdog) {
                if (controller.pending()) scheduleWatchdog(context, WATCHDOG_MS); else cancelWatchdog(context);
            }
            if (callback != null) {
                boolean result = target;
                String failure = error;
                main.post(() -> callback.done(result, failure));
            }
        });
    }

    /** Reads the node through root without changing it. */
    void probe(Callback callback) {
        worker.execute(() -> {
            String error = null;
            try { controller.probe(); }
            catch (IOException | RuntimeException e) { error = message(false, e); }
            String failure = error;
            main.post(() -> callback.done(false, failure));
        });
    }

    /** After process start, restore a level left pending unless a dream has since asked for dark. */
    void recover() {
        if (settings.backlightRestore() != BacklightController.NONE) scheduleWatchdog(context, 5000);
    }

    private static String message(boolean off, Exception e) {
        return (off ? "Overnight screen-off failed: " : "Backlight restore failed: ")
                + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                + " Requires root (su) access to " + BacklightController.NODE + ".";
    }

    static void scheduleWatchdog(Context context, long delay) {
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms == null) return;
        long at = SystemClock.elapsedRealtime() + delay;
        if (android.os.Build.VERSION.SDK_INT >= 31 && !alarms.canScheduleExactAlarms()) {
            alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, watchdog(context));
        } else {
            alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, watchdog(context));
        }
    }

    static void cancelWatchdog(Context context) {
        AlarmManager alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (alarms != null) alarms.cancel(watchdog(context));
    }

    private static PendingIntent watchdog(Context context) {
        return PendingIntent.getBroadcast(context, 0, new Intent(context, Watchdog.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Restores a pending level whenever no live dream wants the backlight off (for example after process death). */
    public static final class Watchdog extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            Backlight backlight = get(context);
            if (backlight.wantsOff()) scheduleWatchdog(context, WATCHDOG_MS);
            else backlight.request(false, null);
        }
    }

    /** Uses SuperSU's su with fixed commands; values are validated numbers and the node is a constant. */
    static final class RootNode implements BacklightController.Node {
        @Override public int read() throws IOException {
            return BacklightController.parse(run(BacklightController.readCommand()));
        }
        @Override public void write(int value) throws IOException {
            run(BacklightController.writeCommand(value));
        }

        private static String su() {
            return new File("/system/xbin/su").isFile() ? "/system/xbin/su" : "su";
        }

        private static String run(String command) throws IOException {
            Process process;
            try {
                process = new ProcessBuilder(su(), "-c", command).redirectErrorStream(true).start();
            } catch (IOException e) {
                throw new IOException("su is not available.");
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                byte[] buffer = new byte[256];
                try (InputStream in = process.getInputStream()) {
                    int n;
                    while ((n = in.read(buffer)) > 0) {
                        synchronized (output) { if (output.size() < 4096) output.write(buffer, 0, n); }
                    }
                } catch (IOException ignored) { /* The process was stopped. */ }
            }, "frame-su-output");
            reader.start();
            long deadline = SystemClock.elapsedRealtime() + COMMAND_TIMEOUT_MS;
            try {
                while (true) {
                    try {
                        int exit = process.exitValue();
                        reader.join(1000);
                        if (exit != 0) throw new IOException("Root access was denied or the command failed.");
                        synchronized (output) { return new String(output.toByteArray(), StandardCharsets.UTF_8); }
                    } catch (IllegalThreadStateException running) {
                        if (SystemClock.elapsedRealtime() > deadline) throw new IOException("Root command timed out.");
                        Thread.sleep(25);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Root command was interrupted.");
            } finally {
                process.destroy();
            }
        }
    }
}
