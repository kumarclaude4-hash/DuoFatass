package com.duoshield.app.backup;

import android.content.Context;
import android.util.Log;

import com.duoshield.app.models.Message;
import com.duoshield.app.util.B2StorageHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pre-downloads and warms the in-memory decrypted media cache for B2/R2 media files
 * belonging to restored messages (both single-media and multi-item album messages).
 *
 * <p>Called from {@link com.duoshield.app.ui.RestoreFromSeedActivity} after
 * {@link BackupManager#restoreAllSync} completes. Runs on a bounded 4-thread pool with a
 * 5-minute wall-clock budget; 404 or transient errors are skipped so remaining media loads
 * on demand.
 */
public final class MediaRestoreHelper {

    private static final String TAG         = "MediaRestoreHelper";
    private static final int    MAX_THREADS = 4;
    private static final long   TIMEOUT_MIN = 5;

    private MediaRestoreHelper() {}

    /** Deduplicated (b2Path, mediaKey) pair extracted from restored messages. */
    static final class MediaEntry {
        final String path;
        final String key;

        MediaEntry(String path, String key) {
            this.path = path;
            this.key  = key;
        }
    }

    /**
     * Callback for media pre-cache progress reporting.
     * Invoked from the thread pool — implementations must be thread-safe.
     */
    public interface ProgressCallback {
        /**
         * @param done  number of files completed so far (success or error)
         * @param total total number of B2 files being pre-cached
         */
        void onProgress(int done, int total);
    }

    /**
     * Extracts unique, valid B2/R2 media entries from {@code messages}, covering both
     * single-media attachments ({@code mediaUrl}/{@code mediaKey}) and multi-item album
     * attachments ({@code mediaItems} JSON array). Package-private for unit testing.
     */
    static List<MediaEntry> extractMediaEntries(List<Message> messages) {
        Map<String, MediaEntry> unique = new LinkedHashMap<>();
        if (messages == null || messages.isEmpty()) return new ArrayList<>();

        for (Message msg : messages) {
            if (msg == null) continue;
            addIfEligible(unique, msg.getMediaUrl(), msg.getMediaKey());

            String itemsJson = msg.getMediaItems();
            if (itemsJson != null && !itemsJson.isEmpty()) {
                try {
                    JSONArray arr = new JSONArray(itemsJson);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject item = arr.optJSONObject(i);
                        if (item == null) continue;
                        addIfEligible(unique, item.optString("url", null), item.optString("key", null));
                    }
                } catch (Exception e) {
                    Log.w(TAG, "extractMediaEntries: skipping malformed mediaItems ("
                            + com.duoshield.app.util.LogRedact.error(e) + ")");
                }
            }
        }
        return new ArrayList<>(unique.values());
    }

    private static void addIfEligible(Map<String, MediaEntry> unique, String path, String key) {
        if (!B2StorageHelper.isB2Path(path)) return;
        if (key == null || key.isEmpty()) return;
        if (!unique.containsKey(path)) {
            unique.put(path, new MediaEntry(path, key));
        }
    }

    /**
     * Synchronously pre-caches all B2 media referenced by {@code messages}.
     * Must be called on a background thread.
     */
    public static void preCacheMedia(Context ctx, List<Message> messages) {
        preCacheMedia(ctx, messages, null);
    }

    /**
     * Synchronously pre-caches all B2 media referenced by {@code messages},
     * reporting progress via {@code callback}.
     * Must be called on a background thread.
     */
    public static void preCacheMedia(Context ctx, List<Message> messages,
                                     ProgressCallback callback) {
        if (ctx == null || messages == null || messages.isEmpty()) return;

        List<MediaEntry> entries = extractMediaEntries(messages);
        if (entries.isEmpty()) {
            Log.d(TAG, "No B2 media to pre-cache.");
            return;
        }

        final int total = entries.size();
        if (callback != null) callback.onProgress(0, total);

        ExecutorService pool = Executors.newFixedThreadPool(MAX_THREADS);
        AtomicInteger   done = new AtomicInteger(0);

        for (MediaEntry entry : entries) {
            pool.submit(() -> {
                try {
                    B2StorageHelper.preCacheSync(ctx, entry.path, entry.key);
                } catch (Exception e) {
                    Log.w(TAG, "preCacheMedia: failed for "
                            + com.duoshield.app.util.LogRedact.metadata(entry.path)
                            + " (" + com.duoshield.app.util.LogRedact.error(e) + ")");
                } finally {
                    int d = done.incrementAndGet();
                    if (callback != null) callback.onProgress(d, total);
                }
            });
        }

        Log.d(TAG, "Pre-caching " + total + " media file(s)…");
        pool.shutdown();

        long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(TIMEOUT_MIN);
        try {
            while (!pool.awaitTermination(500, TimeUnit.MILLISECONDS)) {
                if (callback != null) callback.onProgress(done.get(), total);
                if (System.currentTimeMillis() > deadline) {
                    Log.w(TAG, "Media pre-cache timed out — remaining files will load on demand.");
                    pool.shutdownNow();
                    break;
                }
            }
            if (callback != null) callback.onProgress(done.get(), total);
            Log.d(TAG, "Media pre-cache complete (" + done.get() + "/" + total + ").");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
        }
    }
}
