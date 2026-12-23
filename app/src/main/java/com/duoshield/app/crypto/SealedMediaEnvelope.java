package com.duoshield.app.crypto;

import org.json.JSONObject;

/**
 * End-to-end encrypted envelope for media decryption keys, captions, and album
 * descriptors (Signal/WhatsApp parity).
 *
 * <p>Rather than placing raw AES-256 {@code mediaKey}, album {@code mediaItems}
 * JSON, or plaintext {@code caption} fields in Firestore message documents,
 * senders pack them into this compact JSON envelope and encrypt it through the
 * exact same E2EE channel as message text:
 * <ul>
 *   <li>1:1 chats: Signal Protocol Double Ratchet ({@code SessionCipher.encrypt}),
 *       providing forward secrecy and post-compromise security for every media key.</li>
 *   <li>Group chats: AES-256-GCM under the group key with per-message AAD
 *       ({@code groupId|sender|msgId}).</li>
 * </ul>
 *
 * <p>Receivers inspect decrypted plaintext with {@link #parse(String)}. Normal
 * text messages (without the {@link #PREFIX} marker) return {@code null}, and
 * legacy unencrypted media documents remain backward-compatible.
 */
public final class SealedMediaEnvelope {

    public static final String PREFIX = "__DS_MEDIA_V1__:";

    private static final String KEY_MEDIA_KEY   = "k";
    private static final String KEY_CAPTION     = "c";
    private static final String KEY_MEDIA_ITEMS = "i";

    private SealedMediaEnvelope() {}

    public static final class Payload {
        public final String mediaKey;
        public final String caption;
        public final String mediaItems;

        public Payload(String mediaKey, String caption, String mediaItems) {
            this.mediaKey   = mediaKey;
            this.caption    = caption;
            this.mediaItems = mediaItems;
        }
    }

    /**
     * Packs optional media metadata into a versioned JSON string ready for E2EE.
     * Null or empty fields are omitted to minimize ciphertext size.
     */
    public static String encode(String mediaKey, String caption, String mediaItems) {
        try {
            JSONObject obj = new JSONObject();
            if (mediaKey != null && !mediaKey.isEmpty()) {
                obj.put(KEY_MEDIA_KEY, mediaKey);
            }
            if (caption != null && !caption.isEmpty()) {
                obj.put(KEY_CAPTION, caption);
            }
            if (mediaItems != null && !mediaItems.isEmpty()) {
                obj.put(KEY_MEDIA_ITEMS, mediaItems);
            }
            return PREFIX + obj.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encode sealed media envelope", e);
        }
    }

    /**
     * Parses a decrypted plaintext string if it carries the {@link #PREFIX} marker.
     *
     * @return decoded {@link Payload}, or {@code null} if {@code plaintext} is a
     *         regular text message or malformed.
     */
    public static Payload parse(String plaintext) {
        if (plaintext == null || !plaintext.startsWith(PREFIX)) {
            return null;
        }
        try {
            JSONObject obj = new JSONObject(plaintext.substring(PREFIX.length()));
            String k = obj.has(KEY_MEDIA_KEY) && !obj.isNull(KEY_MEDIA_KEY)
                    ? obj.optString(KEY_MEDIA_KEY, null) : null;
            String c = obj.has(KEY_CAPTION) && !obj.isNull(KEY_CAPTION)
                    ? obj.optString(KEY_CAPTION, null) : null;
            String i = obj.has(KEY_MEDIA_ITEMS) && !obj.isNull(KEY_MEDIA_ITEMS)
                    ? obj.optString(KEY_MEDIA_ITEMS, null) : null;
            return new Payload(k, c, i);
        } catch (Exception e) {
            return null;
        }
    }
}
