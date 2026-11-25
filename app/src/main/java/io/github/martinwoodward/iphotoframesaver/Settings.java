package io.github.martinwoodward.iphotoframesaver;

import android.content.Context;
import android.content.SharedPreferences;
import io.github.martinwoodward.iphotoframesaver.core.AlbumAddress;
import io.github.martinwoodward.iphotoframesaver.core.BacklightController;
import io.github.martinwoodward.iphotoframesaver.core.PlaybackPolicy;
import io.github.martinwoodward.iphotoframesaver.core.SleepSchedule;

final class Settings {
    final SharedPreferences prefs;

    Settings(Context context) { prefs = context.getSharedPreferences("frame", Context.MODE_PRIVATE); }

    String album() { return prefs.getString("album", ""); }
    int interval() { return prefs.getInt("interval", 30); }
    String refresh() { return prefs.getString("refresh", "hourly"); }
    String storage() { return prefs.getString("storage", "stream"); }
    String tree() { return prefs.getString("tree", ""); }
    boolean clock() { return prefs.getBoolean("clock", false); }

    static final String SLEEP_ENABLED = "sleep_enabled";
    static final String SLEEP_START = "sleep_start";
    static final String SLEEP_END = "sleep_end";
    static final String BACKLIGHT_RESTORE = "backlight_restore";
    static final String BACKLIGHT_ERROR = "backlight_error";

    /** Overnight backlight-off needs root, so it is opt-in. */
    boolean sleepEnabled() { return prefs.getBoolean(SLEEP_ENABLED, false); }
    SleepSchedule sleepSchedule() {
        try {
            return new SleepSchedule(prefs.getInt(SLEEP_START, SleepSchedule.DEFAULT_START),
                    prefs.getInt(SLEEP_END, SleepSchedule.DEFAULT_END));
        } catch (IllegalArgumentException e) {
            return new SleepSchedule(SleepSchedule.DEFAULT_START, SleepSchedule.DEFAULT_END);
        }
    }
    boolean asleepNow() {
        return sleepEnabled() && sleepSchedule().asleep(java.util.Calendar.getInstance());
    }
    int backlightRestore() { return prefs.getInt(BACKLIGHT_RESTORE, BacklightController.NONE); }
    String backlightError() { return prefs.getString(BACKLIGHT_ERROR, ""); }

    void save(String album, int seconds, String refresh) {
        String canonical = AlbumAddress.parse(album).canonical;
        PlaybackPolicy.intervalSeconds(Integer.toString(seconds));
        prefs.edit().putString("album", canonical).putInt("interval", seconds)
                .putString("refresh", refresh).apply();
    }
}
