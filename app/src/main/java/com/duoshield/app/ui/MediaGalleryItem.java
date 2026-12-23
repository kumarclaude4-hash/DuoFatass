package com.duoshield.app.ui;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Immutable descriptor for a single photo or video shown inside
 * {@link com.duoshield.app.MediaGalleryActivity}.
 *
 * <p>Gallery sessions are held in-process via {@link Store} and referenced across
 * the activity launch Intent by an opaque UUID token so decrypted AES media keys
 * never cross Binder IPC and large chats never hit {@code TransactionTooLargeException}.
 */
public final class MediaGalleryItem {

    public final String  url;
    public final String  mediaKey;
    public final String  type;       // "image" or "video"
    public final boolean chunked;
    public final String  senderName;
    public final long    timestamp;
    public final String  caption;
    public final String  messageId;

    public MediaGalleryItem(String url, String mediaKey, String type, boolean chunked,
                            String senderName, long timestamp, String caption, String messageId) {
        this.url        = url;
        this.mediaKey   = mediaKey;
        this.type       = "video".equals(type) ? "video" : "image";
        this.chunked    = chunked;
        this.senderName = senderName;
        this.timestamp  = timestamp;
        this.caption    = caption;
        this.messageId  = messageId;
    }

    public boolean isVideo() {
        return "video".equals(type);
    }

    public static final class Session {
        public final String token;
        public final List<MediaGalleryItem> items;
        public final int startIndex;

        Session(String token, List<MediaGalleryItem> items, int startIndex) {
            this.token = token;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.startIndex = Math.max(0, Math.min(startIndex, Math.max(0, items.size() - 1)));
        }
    }

    public static final class Store {
        private static volatile Session current;

        public static synchronized String put(List<MediaGalleryItem> items, int startIndex) {
            String token = UUID.randomUUID().toString();
            current = new Session(token, items, startIndex);
            return token;
        }

        public static synchronized Session get(String token) {
            if (token == null || current == null) return null;
            return token.equals(current.token) ? current : null;
        }

        public static synchronized void clear(String token) {
            if (token != null && current != null && token.equals(current.token)) {
                current = null;
            }
        }
    }
}
