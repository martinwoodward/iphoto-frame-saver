package io.github.martinwoodward.iphotoframesaver;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Bundle;
import io.github.martinwoodward.iphotoframesaver.core.Photo;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Runs against isolated synthetic preferences/files; never reads the configured user album. */
public final class DeviceTests extends Instrumentation {
    private int assertions;
    private void check(boolean value, String message) {
        assertions++;
        if (!value) throw new AssertionError(message);
    }
    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }
    @Override public void onStart() {
        Bundle result = new Bundle();
        int code = -1;
        try {
            runSyntheticTests();
            result.putString("stream", "PASS: " + assertions + " Android storage/cache/lifecycle assertions\n");
        } catch (Exception | AssertionError e) {
            // No user data or exception messages are included in instrumentation output.
            result.putString("stream", "FAIL: synthetic Android tests (" + e.getClass().getSimpleName() + ")\n");
            StringBuilder locations = new StringBuilder();
            for (StackTraceElement frame : e.getStackTrace()) {
                if (frame.getClassName().startsWith("io.github.martinwoodward.iphotoframesaver")) {
                    locations.append(frame.getFileName()).append(':').append(frame.getLineNumber()).append(' ');
                }
            }
            result.putString("location", locations.toString());
            code = 1;
        }
        finish(code, result);
    }
    private void runSyntheticTests() throws Exception {
        Context real = getTargetContext();
        android.content.ContentResolver resolver = real.getContentResolver();
        DreamStateProvider.setDreaming(real, false);
        java.util.concurrent.atomic.AtomicInteger changes = new java.util.concurrent.atomic.AtomicInteger();
        android.database.ContentObserver observer = new android.database.ContentObserver(null) {
            @Override public void onChange(boolean selfChange) { changes.incrementAndGet(); }
        };
        resolver.registerContentObserver(DreamStateProvider.URI, false, observer);
        try (android.database.Cursor state = resolver.query(DreamStateProvider.URI, null, null, null, null)) {
            check(state != null && state.moveToFirst() && state.getColumnCount() == 1
                    && state.getInt(state.getColumnIndexOrThrow("active")) == 0, "Provider exposes only inactive state");
        }
        DreamStateProvider.setDreaming(real, true);
        try (android.database.Cursor state = resolver.query(DreamStateProvider.URI,
                new String[] {"active"}, null, null, null)) {
            check(state != null && state.moveToFirst() && state.getInt(0) == 1, "Provider exposes active dream");
        } finally { DreamStateProvider.setDreaming(real, false); }
        long notificationDeadline = System.currentTimeMillis() + 2000;
        while (changes.get() < 2 && System.currentTimeMillis() < notificationDeadline) Thread.sleep(20);
        resolver.unregisterContentObserver(observer);
        check(changes.get() >= 2, "Companion observes both dream start and stop transitions");
        boolean readOnly = false;
        try { resolver.insert(DreamStateProvider.URI, new android.content.ContentValues()); }
        catch (UnsupportedOperationException e) { readOnly = true; }
        check(readOnly, "External callers cannot change dream state");
        boolean privateFieldsRejected = false;
        try (android.database.Cursor ignored = resolver.query(DreamStateProvider.URI,
                new String[] {"album"}, null, null, null)) { }
        catch (IllegalArgumentException e) { privateFieldsRejected = true; }
        check(privateFieldsRejected, "Provider cannot expose album information");
        File directory = new File(real.getFilesDir(), "synthetic-device-tests");
        if (directory.exists()) resultCleanup(directory);
        check(directory.isDirectory() || directory.mkdirs(), "Synthetic directory");
        Context isolated = new ContextWrapper(real) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return directory; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences("synthetic-device-tests-" + name, mode);
            }
        };
        isolated.getSharedPreferences("frame", 0).edit().clear().commit();
        Repository repo = new Repository(isolated);
        repo.settings.save("https://photos.icloud.com/shared/album/SyntheticDeviceAlbum123/", 30, "manual");
        check(repo.settings.interval() == 30 && "manual".equals(repo.settings.refresh()), "Settings persist");
        check(repo.load().photos.isEmpty(), "New album starts empty");
        String key = repo.key();
        JSONArray photos = new JSONArray();
        List<String> ids = new ArrayList<>();
        File stream = new File(new File(directory, "stream"), key);
        check(stream.isDirectory() || stream.mkdirs(), "Cache directory");
        for (int i = 0; i < 8; i++) {
            Photo p = new Photo("synthetic-photo-" + i, "https://example.icloud-content.com/synthetic", "", 1, 64, 64);
            photos.put(p.json());
            ids.add(p.id);
            File file = new File(stream, Repository.filename(p));
            Bitmap bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
            try (FileOutputStream out = new FileOutputStream(file)) {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out), "Synthetic JPEG");
            }
            bitmap.recycle();
        }
        File metadata = new File(directory, "album-" + key + ".json");
        try (FileOutputStream out = new FileOutputStream(metadata)) {
            out.write(new JSONObject().put("refreshed", System.currentTimeMillis())
                    .put("photos", photos).toString().getBytes(StandardCharsets.UTF_8));
        }
        // A new repository instance simulates process recreation and uses only persisted state.
        Repository restored = new Repository(isolated);
        Repository.Snapshot snapshot = restored.load();
        check(snapshot.photos.size() == 8, "Metadata survives restart");
        check(restored.refresh(false).photos.size() == 8, "Manual mode uses saved metadata without network");
        check(restored.playableIds(snapshot).size() == 8, "Cached photos available with network disabled");
        Repository.Lease pinned = restored.acquireCached(snapshot, snapshot.photos.get(7));
        restored.prefetch(snapshot, ids.get(0), ids.subList(1, 6));
        long deadline = System.currentTimeMillis() + 5000;
        while (stream.listFiles().length > 7 && System.currentTimeMillis() < deadline) Thread.sleep(50);
        check(pinned != null && pinned.file.isFile(), "Pruning cannot remove an in-use file");
        pinned.close();
        restored.prefetch(snapshot, ids.get(0), ids.subList(1, 6));
        while (stream.listFiles().length > 6 && System.currentTimeMillis() < deadline) Thread.sleep(50);
        check(stream.listFiles().length == 6, "Current plus exactly five prefetched photos");
        check(restored.file(snapshot, snapshot.photos.get(0), false) != null, "Current photo retained");
        check(restored.playableIds(snapshot).size() == 6, "Six saved photos retained offline");
        Repository cold = new Repository(isolated);
        check(cold.cachedIds(cold.load()).size() == 6, "Six startup photos survive repository/process recreation");
        check(cold.cachedStartupIds(cold.current).size() == 6, "Existing cache remains playable during upgrade");
        cold.close();
        restored.settings.prefs.edit().putString("storage", "internal").commit();
        File offline = new File(new File(directory, "offline"), key);
        check(offline.isDirectory() || offline.mkdirs(), "Offline directory");
        Photo p = snapshot.photos.get(7);
        File destination = new File(offline, Repository.filename(p));
        try (FileOutputStream out = new FileOutputStream(destination)) { out.write(new byte[] {1, 2, 3}); }
        check(restored.file(snapshot, p, false).equals(destination), "Offline copy takes precedence");
        restored.health("test", 2, 640, 480, false);
        java.io.ByteArrayOutputStream healthBytes = new java.io.ByteArrayOutputStream();
        try (java.io.InputStream in = new java.io.FileInputStream(new File(directory, "health.json"))) {
            Net.transfer(in, healthBytes, 10000);
        }
        String health = new String(healthBytes.toByteArray(), StandardCharsets.UTF_8);
        check(!health.contains("icloud") && !health.contains("synthetic-photo"), "Health contains no album identifiers");
        check((real.getPackageManager().getApplicationInfo(real.getPackageName(), 0).flags
                & android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP) == 0, "Android backup disabled");
        android.net.Uri drive = android.provider.DocumentsContract.buildTreeDocumentUri(
                "io.github.martinwoodward.iphotoframesaver.tests.documents", "root");
        String syntheticAlbum = "synthetic-album-" + System.nanoTime();
        AttachedStorage attached = new AttachedStorage(real.getContentResolver(), drive.toString(), syntheticAlbum);
        check(!attached.contains("synthetic.photo"), "New SAF drive starts empty");
        File source = new File(stream, Repository.filename(snapshot.photos.get(0)));
        attached.save("synthetic.photo", source);
        check(attached.contains("synthetic.photo"), "SAF file saved");
        File copied = new File(directory, "saf-copy.photo");
        check(attached.copyTo("synthetic.photo", copied), "SAF photo readable");
        check(copied.length() == source.length(), "SAF transfer complete");
        AttachedStorage reconnected = new AttachedStorage(real.getContentResolver(), drive.toString(), syntheticAlbum);
        check(reconnected.contains("synthetic.photo"), "SAF index survives recreation");
        try (FileOutputStream out = new FileOutputStream(metadata)) {
            out.write(new JSONObject().put("refreshed", System.currentTimeMillis())
                    .put("photos", new JSONArray().put(snapshot.photos.get(0).json())
                            .put(snapshot.photos.get(1).json()).put(snapshot.photos.get(2).json()))
                    .toString().getBytes(StandardCharsets.UTF_8));
        }
        Repository downloader = new Repository(isolated);
        downloader.downloadAlbum(false);
        check(downloader.downloadStatus.startsWith("Offline album ready."), "Full local offline download completes");
        for (int i = 0; i < 3; i++) {
            check(new File(offline, Repository.filename(snapshot.photos.get(i))).isFile(), "Full offline copy retained");
        }
        downloader.settings.prefs.edit().putString("storage", "attached").putString("tree", drive.toString()).commit();
        downloader.downloadAlbum(false);
        check(downloader.downloadStatus.startsWith("Offline album ready."), "Full SAF offline download completes");
        AttachedStorage fullDrive = new AttachedStorage(real.getContentResolver(), drive.toString(), key);
        for (int i = 0; i < 3; i++) {
            check(fullDrive.contains(Repository.filename(snapshot.photos.get(i))), "Full SAF copy retained");
        }
        for (int i = 0; i < 3; i++) {
            String name = Repository.filename(snapshot.photos.get(i));
            check(new File(offline, name).delete(), "Remove synthetic local copy");
            check(new File(stream, name).delete(), "Remove synthetic stream copy");
        }
        int beforeEnumeration = stream.listFiles().length;
        check(downloader.playableIds(downloader.current).size() == 3, "SAF photos discovered without copying");
        check(stream.listFiles().length == beforeEnumeration, "SAF enumeration does not bulk-fill internal cache");
        check(downloader.file(downloader.current, snapshot.photos.get(0), false) != null, "Selected SAF photo copied on demand");
        check(destination.delete(), "Remove synthetic precedence fixture before startup warming");
        for (int i = 3; i < snapshot.photos.size(); i++) {
            fullDrive.save(Repository.filename(snapshot.photos.get(i)), source);
        }
        JSONArray larger = new JSONArray();
        for (int i = 0; i < 13; i++) {
            Photo dated = new Photo("synthetic-photo-" + i, "https://example.icloud-content.com/synthetic",
                    "", 1, 64, 64, i * 1000L);
            larger.put(dated.json());
            if (i >= 8) fullDrive.save(Repository.filename(dated), source);
        }
        try (FileOutputStream out = new FileOutputStream(metadata)) {
            out.write(new JSONObject().put("refreshed", System.currentTimeMillis()).put("photos", larger)
                    .toString().getBytes(StandardCharsets.UTF_8));
        }
        Photo added = new Photo("synthetic-photo-13", "https://example.icloud-content.com/synthetic", "", 1, 64, 64, 13000L);
        fullDrive.save(Repository.filename(added), copied);
        Repository warmed = new Repository(isolated);
        warmed.prepareStartupCache(warmed.load());
        File startup = new File(new File(directory, "startup"), key);
        long warmingDeadline = System.currentTimeMillis() + 5000;
        while ((!startup.isDirectory() || photoCount(startup) < 10)
                && System.currentTimeMillis() < warmingDeadline) Thread.sleep(20);
        check(photoCount(startup) == 10, "Larger saved album warms exactly ten startup photos");
        check(warmed.cachedStartupIds(warmed.current).size() == 10, "All ten recent photos are playable");
        for (int i = 0; i < 13; i++) {
            Photo dated = Photo.fromJson(larger.getJSONObject(i));
            check(new File(startup, Repository.filename(dated)).isFile() == (i >= 3),
                    "Only the ten most recently shared photos are pinned for startup");
        }
        check(stream.listFiles().length <= 6, "Recent-photo warming preserves the separate bounded lookahead");
        Repository restarted = new Repository(isolated);
        check(restarted.cachedStartupIds(restarted.load()).size() == 10, "Newest-ten cache survives process recreation");
        restarted.close();
        SlideshowController[] rotation = new SlideshowController[1];
        runOnMainSync(() -> {
            rotation[0] = new SlideshowController(real, "synthetic-rotation", warmed);
            rotation[0].start();
        });
        check(waitForRender(directory, 1), "Recent-photo startup renders");
        java.util.Set<String> seen = new java.util.HashSet<>();
        String first = warmed.settings.prefs.getString("last_displayed", "");
        check(warmed.cachedStartupIds(warmed.current).contains(first), "Controller starts within the recent ten");
        seen.add(first);
        for (int render = 2; render <= 13; render++) {
            runOnMainSync(() -> rotation[0].next());
            check(waitForRender(directory, render), "Full-album rotation renders");
            check(seen.add(warmed.settings.prefs.getString("last_displayed", "")),
                    "Startup photo cannot repeat before all thirteen photos are shown");
        }
        seen.clear();
        for (int render = 14; render <= 16; render++) {
            runOnMainSync(() -> rotation[0].next());
            check(waitForRender(directory, render), "Next rotation begins");
            check(seen.add(warmed.settings.prefs.getString("last_displayed", "")), "Next cycle begins without repeats");
        }
        Photo removed = null;
        for (Photo recent : io.github.martinwoodward.iphotoframesaver.core.PlaybackPolicy.recentPhotos(warmed.current.photos)) {
            if (!seen.contains(recent.id)) { removed = recent; break; }
        }
        check(removed != null, "Unseen recent deletion fixture");
        Repository.Lease removedLease = warmed.acquireCached(warmed.current, removed);
        List<Photo> changed = new ArrayList<>(warmed.current.photos);
        changed.remove(removed);
        changed.add(added);
        synchronized (warmed) {
            warmed.current = new Repository.Snapshot(key, changed, System.currentTimeMillis());
            warmed.pruneUnavailable(warmed.current);
        }
        check(removedLease != null && removedLease.file.isFile(), "Metadata deletion respects active decode leases");
        check(!warmed.cachedIds(warmed.current).contains(removed.id), "Removed photo immediately leaves available rotation");
        removedLease.close();
        warmed.pruneUnavailable(warmed.current);
        check(!removedLease.file.exists(), "Deleted photo is pruned after its lease closes");
        warmed.prepareStartupCache(warmed.current);
        for (int render = 17; render <= 26; render++) {
            runOnMainSync(() -> rotation[0].next());
            check(waitForRender(directory, render), "Updated album rotation renders");
            String displayed = warmed.settings.prefs.getString("last_displayed", "");
            check(!displayed.equals(removed.id) && seen.add(displayed), "Refresh preserves unseen progress and excludes deletion");
        }
        check(seen.size() == 13 && seen.contains(added.id), "Updated cycle includes every surviving and newly shared photo");
        java.lang.reflect.Field lastAttempt = Repository.class.getDeclaredField("lastAttempt");
        lastAttempt.setAccessible(true);
        lastAttempt.setLong(warmed, System.currentTimeMillis());
        warmed.current = new Repository.Snapshot(key, new ArrayList<>(), System.currentTimeMillis());
        warmed.status = "No photos found. Add photos to the shared album, then check again.";
        runOnMainSync(() -> rotation[0].next());
        long emptyDeadline = System.currentTimeMillis() + 2000;
        boolean[] empty = new boolean[1];
        while (!empty[0] && System.currentTimeMillis() < emptyDeadline) {
            runOnMainSync(() -> empty[0] = loadingBannerVisible(rotation[0]));
            Thread.sleep(20);
        }
        check(empty[0], "Deleting every photo shows the empty-album message");
        runOnMainSync(() -> {
            for (int i = 0; i < rotation[0].view().getChildCount(); i++) {
                android.view.View child = rotation[0].view().getChildAt(i);
                if (child instanceof android.widget.ImageView) {
                    check(((android.widget.ImageView) child).getDrawable() == null,
                            "An emptied album cannot leave a deleted photo on screen");
                }
            }
        });
        runOnMainSync(() -> rotation[0].close());
        warmed.close();
        Photo corrupt = new Photo("synthetic-corrupt", "https://example.icloud-content.com/synthetic", "", 1, 64, 64);
        File corruptBytes = new File(directory, "corrupt.photo");
        try (FileOutputStream out = new FileOutputStream(corruptBytes)) { out.write(new byte[] {1, 2, 3}); }
        fullDrive.save(Repository.filename(corrupt), corruptBytes);
        Repository corruptReader = new Repository(isolated);
        check(corruptReader.file(downloader.current, corrupt, false) == null, "Corrupt attached photo is not made playable");
        AttachedStorage afterCorruption = new AttachedStorage(real.getContentResolver(), drive.toString(), key);
        check(!afterCorruption.contains(Repository.filename(corrupt)), "Corrupt attached photo can be downloaded again");
        downloader.settings.prefs.edit().putString("storage", "internal").remove("tree").commit();
        // One cached photo isolates lifecycle checks from all network access.
        try (java.io.InputStream in = new java.io.FileInputStream(copied);
             FileOutputStream out = new FileOutputStream(source)) {
            Net.transfer(in, out, 10000);
        }
        try (FileOutputStream out = new FileOutputStream(metadata)) {
            out.write(new JSONObject().put("refreshed", System.currentTimeMillis())
                    .put("photos", new JSONArray().put(snapshot.photos.get(0).json()))
                    .toString().getBytes(StandardCharsets.UTF_8));
        }
        Repository playbackRepo = new Repository(isolated);
        check(!playbackRepo.settings.clock(), "Clock is optional and disabled by default");
        ClockOverlay[] clock = new ClockOverlay[1];
        runOnMainSync(() -> {
            clock[0] = new ClockOverlay(real, playbackRepo.settings);
            clock[0].start();
        });
        check(clock[0].getVisibility() == android.view.View.GONE, "Disabled clock stays hidden");
        runOnMainSync(() -> {
            playbackRepo.settings.prefs.edit().putBoolean("clock", true).commit();
            clock[0].update();
        });
        check(clock[0].getVisibility() == android.view.View.VISIBLE, "Clock toggle takes effect live");
        java.util.Date instant = new java.util.Date();
        String expectedTime = android.text.format.DateFormat.getTimeFormat(real).format(instant);
        String previousMinute = android.text.format.DateFormat.getTimeFormat(real)
                .format(new java.util.Date(instant.getTime() - 1000));
        check(clock[0].timeText().equals(expectedTime) || clock[0].timeText().equals(previousMinute),
                "Clock uses the system time/12-hour/24-hour formatter");
        check(clock[0].dateText().equals(new java.text.SimpleDateFormat("dd/MM/yyyy", java.util.Locale.UK).format(instant)),
                "Clock shows the UK day-first date");
        check(new Settings(isolated).clock(), "Clock preference persists");
        overnightBacklight(isolated);
        orientation(directory);
        runOnMainSync(() -> {
            clock[0].stop();
            clock[0].update();
        });
        check(clock[0].getVisibility() == android.view.View.GONE, "Stopped clock cannot reappear from stale update");
        runOnMainSync(() -> {
            clock[0].start();
            playbackRepo.settings.prefs.edit().putBoolean("clock", false).commit();
            clock[0].update();
        });
        check(clock[0].getVisibility() == android.view.View.GONE, "Clock can be disabled while running");
        runOnMainSync(() -> {
            clock[0].stop();
            playbackRepo.settings.prefs.edit().putBoolean("clock", true).commit();
        });
        playbackRepo.settings.prefs.edit().putString("refresh", "hourly").commit();
        try (FileOutputStream out = new FileOutputStream(metadata)) {
            out.write(new JSONObject().put("refreshed", 0)
                    .put("photos", new JSONArray().put(snapshot.photos.get(0).json()))
                    .toString().getBytes(StandardCharsets.UTF_8));
        }
        java.util.concurrent.CountDownLatch networkBlocked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseCachedRead = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseNetwork = new java.util.concurrent.CountDownLatch(1);
        java.lang.reflect.Field cacheLockField = Repository.class.getDeclaredField("cacheLock");
        cacheLockField.setAccessible(true);
        Object cacheLock = cacheLockField.get(playbackRepo);
        Thread network = new Thread(() -> {
            synchronized (playbackRepo) {
                synchronized (cacheLock) {
                    networkBlocked.countDown();
                    try { releaseCachedRead.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                try { releaseNetwork.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        });
        network.start();
        SlideshowController[] controller = new SlideshowController[1];
        try {
            check(networkBlocked.await(2, java.util.concurrent.TimeUnit.SECONDS), "Simulated network holds repository monitor");
            runOnMainSync(() -> {
                controller[0] = new SlideshowController(real, "synthetic-lifecycle", playbackRepo);
                controller[0].start();
                check(!loadingBannerVisible(controller[0]), "Cached startup fades into its first photo without a loading banner");
            });
            Thread.sleep(100);
            check(readHealth(directory).getInt("renders") == 0, "Cached decode is pending during the loading UI check");
            runOnMainSync(() -> {
                check(!loadingBannerVisible(controller[0]), "Loading text stays hidden while the first cached photo is decoding");
            });
            releaseCachedRead.countDown();
            check(waitForRender(directory, 1), "Cold startup renders cached photo before an overdue or blocked network refresh");
        } finally {
            releaseCachedRead.countDown();
            releaseNetwork.countDown();
            network.join(2000);
        }
        check(!network.isAlive(), "Blocked-network startup test releases its monitor");
        playbackRepo.settings.prefs.edit().putString("refresh", "manual").commit();
        runOnMainSync(() -> controller[0].stop());
        JSONObject stopped = readHealth(directory);
        check(!stopped.getBoolean("active"), "Stop cancels playback");
        Thread.sleep(250);
        check(readHealth(directory).getInt("renders") == stopped.getInt("renders"), "No render after stop");
        runOnMainSync(() -> controller[0].start());
        check(waitForRender(directory, 2), "Restart resumes playback");
        for (int render = 3; render <= 7; render++) {
            runOnMainSync(() -> controller[0].next());
            check(waitForRender(directory, render), "Rapid next renders");
        }
        Thread.sleep(1800);
        boolean[] visible = new boolean[1];
        runOnMainSync(() -> {
            for (int i = 0; i < controller[0].view().getChildCount(); i++) {
                android.view.View child = controller[0].view().getChildAt(i);
                if (!(child instanceof android.widget.ImageView)) continue;
                android.widget.ImageView image = (android.widget.ImageView) child;
                if (image.getDrawable() != null && image.getAlpha() > 0) visible[0] = true;
            }
        });
        check(visible[0], "Interrupted cross-fades do not clear the newest photo");
        check(controller[0].view().getChildAt(controller[0].view().getChildCount() - 1) instanceof ClockOverlay,
                "Clock remains above photos after rapid cross-fades");
        runOnMainSync(() -> { controller[0].stop(); controller[0].start(); controller[0].close(); });
        Thread.sleep(250);
        check(!readHealth(directory).getBoolean("active"), "Rapid lifecycle change rejects stale decode");
        repo.close();
        restored.close();
        playbackRepo.close();
        downloader.close();
        corruptReader.close();
        resultCleanup(directory);
        isolated.getSharedPreferences("frame", 0).edit().clear().commit();
    }
    private boolean loadingBannerVisible(SlideshowController controller) {
        for (int i = 0; i < controller.view().getChildCount(); i++) {
            android.view.View child = controller.view().getChildAt(i);
            if (child instanceof android.widget.TextView
                    && child.getVisibility() == android.view.View.VISIBLE) return true;
        }
        return false;
    }
    private int photoCount(File directory) {
        File[] files = directory.listFiles((parent, name) -> name.endsWith(".photo"));
        return files == null ? 0 : files.length;
    }
    /** Uses a synthetic in-memory panel; never touches the real backlight node or root. */
    /** iCloud JPEG renditions are pre-rotated and EXIF-free; only a file's own EXIF tag may rotate it. */
    private void orientation(File directory) throws Exception {
        Bitmap source = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888);
        for (int x = 0; x < 64; x++) for (int y = 0; y < 32; y++) {
            source.setPixel(x, y, x < 32 ? android.graphics.Color.RED : android.graphics.Color.BLUE);
        }
        File rendition = new File(directory, "orientation-rendition.jpg");
        try (FileOutputStream out = new FileOutputStream(rendition)) {
            check(source.compress(Bitmap.CompressFormat.JPEG, 95, out), "Synthetic EXIF-free JPEG");
        }
        Bitmap upright = SlideshowController.decode(rendition, 64, 32);
        check(android.graphics.Color.red(upright.getPixel(4, 16)) > 200,
                "EXIF-free rendition is not rotated by album orientation");
        File original = new File(directory, "orientation-original.jpg");
        try (FileOutputStream out = new FileOutputStream(original)) {
            check(source.compress(Bitmap.CompressFormat.JPEG, 95, out), "Synthetic original JPEG");
        }
        android.media.ExifInterface exif = new android.media.ExifInterface(original.getPath());
        exif.setAttribute(android.media.ExifInterface.TAG_ORIENTATION, "3");
        exif.saveAttributes();
        Bitmap rotated = SlideshowController.decode(original, 64, 32);
        check(android.graphics.Color.blue(rotated.getPixel(4, 16)) > 200, "EXIF orientation 3 rotates 180 degrees");
        source.recycle();
        upright.recycle();
        rotated.recycle();
        check(rendition.delete() && original.delete(), "Remove orientation fixtures");
    }

    private void overnightBacklight(Context isolated) throws Exception {
        Settings settings = new Settings(isolated);
        check(!settings.sleepEnabled() && settings.sleepSchedule().start == 22 * 60
                && settings.sleepSchedule().end == 7 * 60, "Overnight screen-off is opt-in with 22:00-07:00 defaults");
        int[] panel = {230};
        io.github.martinwoodward.iphotoframesaver.core.BacklightController.Node node =
                new io.github.martinwoodward.iphotoframesaver.core.BacklightController.Node() {
                    @Override public int read() { synchronized (panel) { return panel[0]; } }
                    @Override public void write(int value) { synchronized (panel) { panel[0] = value; } }
                };
        Backlight first = new Backlight(isolated, settings, node, false);
        awaitBacklight(first, true);
        check(panel[0] == 0 && settings.backlightRestore() == 230, "Backlight off persists the prior level");
        java.util.concurrent.CountDownLatch raced = new java.util.concurrent.CountDownLatch(2);
        first.request(true, (off, error) -> raced.countDown());
        first.request(false, (off, error) -> raced.countDown());
        check(raced.await(10, java.util.concurrent.TimeUnit.SECONDS) && panel[0] == 230
                && settings.backlightRestore() == io.github.martinwoodward.iphotoframesaver.core.BacklightController.NONE,
                "Latest request wins when off and restore race");
        awaitBacklight(first, true);
        Backlight restarted = new Backlight(isolated, new Settings(isolated), node, false);
        awaitBacklight(restarted, false);
        check(panel[0] == 230 && settings.backlightError().isEmpty(), "A new process restores a level left pending");
    }

    private void awaitBacklight(Backlight backlight, boolean off) throws Exception {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        String[] failure = {null};
        backlight.request(off, (result, error) -> { failure[0] = error; done.countDown(); });
        check(done.await(10, java.util.concurrent.TimeUnit.SECONDS) && failure[0] == null, "Backlight request completes");
    }

    private void resultCleanup(File path) throws java.io.IOException {
        File[] children = path.listFiles();
        if (children != null) for (File child : children) resultCleanup(child);
        if (!path.delete()) throw new java.io.IOException("Synthetic cleanup failed");
    }
    private JSONObject readHealth(File directory) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.io.InputStream in = new java.io.FileInputStream(new File(directory, "health.json"))) {
            Net.transfer(in, bytes, 10000);
        }
        return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
    }
    private boolean waitForRender(File directory, int count) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            File file = new File(directory, "health.json");
            if (file.exists() && readHealth(directory).optInt("renders") >= count) return true;
            Thread.sleep(50);
        }
        return false;
    }
}
