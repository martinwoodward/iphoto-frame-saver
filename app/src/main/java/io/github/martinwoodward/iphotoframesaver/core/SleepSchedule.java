package io.github.martinwoodward.iphotoframesaver.core;

/** Daily overnight window in local minutes-of-day; the start is inclusive and the end exclusive. */
public final class SleepSchedule {
    public static final int DEFAULT_START = 22 * 60;
    public static final int DEFAULT_END = 7 * 60;
    public static final int MINUTES_PER_DAY = 24 * 60;
    public final int start;
    public final int end;

    public SleepSchedule(int start, int end) {
        if (start < 0 || start >= MINUTES_PER_DAY || end < 0 || end >= MINUTES_PER_DAY) {
            throw new IllegalArgumentException("Sleep times must be within a day.");
        }
        this.start = start;
        this.end = end;
    }

    /** Identical start and end times mean no sleep window. Windows may wrap past midnight. */
    public boolean asleep(int minuteOfDay) {
        if (minuteOfDay < 0 || minuteOfDay >= MINUTES_PER_DAY) throw new IllegalArgumentException("Invalid minute.");
        if (start == end) return false;
        if (start < end) return minuteOfDay >= start && minuteOfDay < end;
        return minuteOfDay >= start || minuteOfDay < end;
    }

    public boolean asleep(java.util.Calendar local) {
        return asleep(local.get(java.util.Calendar.HOUR_OF_DAY) * 60 + local.get(java.util.Calendar.MINUTE));
    }

    public static String format(int minuteOfDay) {
        return String.format(java.util.Locale.ROOT, "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60);
    }
}
