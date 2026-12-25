package com.duoshield.app.util;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure, Android-free serializer and progress calculator for resumable multi-item album
 * uploads queued in {@link com.duoshield.app.models.PendingMediaUpload#albumItemsJson}.
 *
 * <p>Each item tracks its staged ciphertext file path ({@link Item#localEncPath}) and, once
 * uploaded to R2/B2, its durable {@link Item#storagePath}. Persisting the updated JSON after
 * each item finishes ensures retries never re-upload already-completed items in an album.
 */
public final class AlbumUploadManifest {

    public static final class Item {
        public final String objectKey;
        public final String localEncPath;
        public final String mediaType;
        public final String mimeType;
        public final String mediaKey;
        public final String sealedThumb;
        public String storagePath;

        public Item(String objectKey, String localEncPath, String mediaType,
                    String mimeType, String mediaKey, String sealedThumb,
                    String storagePath) {
            this.objectKey = objectKey;
            this.localEncPath = localEncPath;
            this.mediaType = mediaType;
            this.mimeType = mimeType;
            this.mediaKey = mediaKey;
            this.sealedThumb = sealedThumb;
            this.storagePath = storagePath;
        }

        public boolean isUploaded() {
            return storagePath != null && !storagePath.isEmpty();
        }
    }

    private AlbumUploadManifest() {}

    /** Serializes album items to a compact JSON array for SQLCipher persistence. */
    public static String encode(List<Item> items) {
        JSONArray arr = new JSONArray();
        if (items == null) return arr.toString();
        for (Item item : items) {
            if (item == null) continue;
            JSONObject obj = new JSONObject();
            try {
                obj.put("objectKey", item.objectKey);
                obj.put("localEncPath", item.localEncPath);
                obj.put("mediaType", item.mediaType);
                obj.put("mimeType", item.mimeType);
                obj.put("mediaKey", item.mediaKey);
                if (item.sealedThumb != null && !item.sealedThumb.isEmpty()) {
                    obj.put("sealedThumb", item.sealedThumb);
                }
                if (item.storagePath != null && !item.storagePath.isEmpty()) {
                    obj.put("storagePath", item.storagePath);
                }
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        return arr.toString();
    }

    /** Parses a persisted album manifest JSON array; returns an empty list on null/malformed input. */
    public static List<Item> decode(String json) {
        List<Item> items = new ArrayList<>();
        if (json == null || json.isEmpty()) return items;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj == null) continue;
                String objectKey = obj.optString("objectKey", "");
                String localEncPath = obj.optString("localEncPath", "");
                String mediaType = obj.optString("mediaType", "image");
                String mimeType = obj.optString("mimeType", "application/octet-stream");
                String mediaKey = obj.optString("mediaKey", "");
                String sealedThumb = obj.optString("sealedThumb", null);
                if (sealedThumb != null && sealedThumb.isEmpty()) sealedThumb = null;
                String storagePath = obj.optString("storagePath", null);
                if (storagePath != null && storagePath.isEmpty()) storagePath = null;
                if (objectKey.isEmpty() || mediaKey.isEmpty()) continue;
                items.add(new Item(objectKey, localEncPath, mediaType, mimeType,
                        mediaKey, sealedThumb, storagePath));
            }
        } catch (JSONException ignored) {
            return new ArrayList<>();
        }
        return items;
    }

    /**
     * Converts completed album items into the wire-format {@code mediaItems} JSON array
     * sealed inside {@link com.duoshield.app.crypto.SealedMediaEnvelope} and rendered by
     * {@code MessageAdapter}.
     */
    public static String toWireMediaItemsJson(List<Item> items) {
        JSONArray arr = new JSONArray();
        if (items == null) return arr.toString();
        for (Item item : items) {
            if (item == null || !item.isUploaded()) continue;
            JSONObject obj = new JSONObject();
            try {
                obj.put("path", item.storagePath);
                obj.put("type", item.mediaType);
                obj.put("key", item.mediaKey);
                if (item.sealedThumb != null && !item.sealedThumb.isEmpty()) {
                    obj.put("thumb", item.sealedThumb);
                }
                arr.put(obj);
            } catch (JSONException ignored) {
            }
        }
        return arr.toString();
    }

    /** Counts how many items in {@code items} already have a checkpointed {@code storagePath}. */
    public static int countUploaded(List<Item> items) {
        if (items == null) return 0;
        int n = 0;
        for (Item item : items) {
            if (item != null && item.isUploaded()) n++;
        }
        return n;
    }

    /**
     * Computes aggregate 0–100% progress across a multi-item album upload.
     *
     * @param completedItems  number of items already uploaded before the active item
     * @param totalItems      total number of items in the album
     * @param currentItemPct  progress (0–100) of the currently uploading item
     */
    public static int computeAggregateProgress(int completedItems, int totalItems,
                                               int currentItemPct) {
        if (totalItems <= 0) return 0;
        int clampedDone = Math.max(0, Math.min(completedItems, totalItems));
        if (clampedDone >= totalItems) return 100;
        int clampedPct = Math.max(0, Math.min(currentItemPct, 100));
        return Math.min(100, ((clampedDone * 100) + clampedPct) / totalItems);
    }
}
