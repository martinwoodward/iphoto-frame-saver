package io.github.martinwoodward.iphotoframesaver.core;

public final class PlaybackPolicy {
    public static final int PREFETCH = 5;
    public static final int STARTUP_CACHE = 10;
    private PlaybackPolicy() {}

    public static java.util.List<Photo> recentPhotos(java.util.List<Photo> photos) {
        java.util.List<Photo> recent = new java.util.ArrayList<>(photos);
        // The CloudKit query is oldest-added first; preserve that fallback for older saved metadata.
        java.util.Collections.reverse(recent);
        java.util.Collections.sort(recent, (a, b) -> Long.compare(b.sharedAt, a.sharedAt));
        return new java.util.ArrayList<>(recent.subList(0, Math.min(STARTUP_CACHE, recent.size())));
    }

    public static long refreshMillis(String mode) {
        if ("daily".equals(mode)) return 86_400_000L;
        if ("weekly".equals(mode)) return 604_800_000L;
        if ("manual".equals(mode)) return 0;
        return 3_600_000L;
    }

    public static boolean refreshDue(long now, long lastSuccess, String mode) {
        long interval = refreshMillis(mode);
        return interval > 0 && (lastSuccess == 0 || now < lastSuccess || now - lastSuccess >= interval);
    }

    /**
     * EXIF wins. Album orientation describes the original file, so it applies only when the
     * downloaded file is that original: the JPEG fallback (used when HEIC cannot be decoded,
     * as on Android 8.1) is rendered upright by iCloud and has a different size.
     */
    public static int orientation(int exif, int album, int fileWidth, int fileHeight,
            int originalWidth, int originalHeight) {
        if (exif >= 1 && exif <= 8) return exif;
        if (originalWidth <= 0 || originalHeight <= 0) return album;
        boolean original = (fileWidth == originalWidth && fileHeight == originalHeight)
                || (fileWidth == originalHeight && fileHeight == originalWidth);
        return original ? album : 1;
    }

    public static int sampleSize(int width, int height, int screenWidth, int screenHeight) {
        int sample = 1;
        long budget = Math.min(4_000_000L, Math.max(1, (long) screenWidth * screenHeight * 2));
        while ((long) Math.max(1, width / sample) * Math.max(1, height / sample) > budget
                && sample < 65536) sample *= 2;
        return sample;
    }

    public static int intervalSeconds(String value) {
        try {
            int seconds = Integer.parseInt(value.trim());
            if (seconds >= 5 && seconds <= 86400) return seconds;
        } catch (NumberFormatException ignored) {
            // The same validation message covers malformed and out-of-range input.
        }
        throw new IllegalArgumentException("Choose an interval from 5 to 86400 seconds.");
    }
}
