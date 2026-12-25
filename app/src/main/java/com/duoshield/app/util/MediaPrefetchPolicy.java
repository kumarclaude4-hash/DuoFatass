package com.duoshield.app.util;

/**
 * Pure, framework-free eligibility policy for Wi-Fi-only in-memory encrypted media
 * prefetching.
 *
 * <p>Prefetched media is stored strictly in {@link B2StorageHelper}'s bounded in-memory
 * {@code LruCache} (never written as plaintext to disk) so incoming photos and voice notes
 * open instantaneously without risking mobile-data overage or disk forensic exposure.
 */
public final class MediaPrefetchPolicy {

    /** Maximum incoming media items prefetched per chat session to bound RAM/bandwidth. */
    public static final int MAX_PREFETCH_PER_SESSION = 6;

    /** Only prefetch recent incoming media (last 24 hours), never historical scrollback. */
    public static final long MAX_PREFETCH_AGE_MS = 24L * 60 * 60 * 1000;

    private MediaPrefetchPolicy() {}

    /** Returns true only for lightweight instant-view media types ({@code image}, {@code voice}). */
    public static boolean isEligibleType(String mediaType) {
        return "image".equals(mediaType) || "voice".equals(mediaType);
    }

    /**
     * Decides whether an incoming decrypted media message should be prefetched in memory.
     *
     * @param isUnmeteredNetwork         true when active network is unmetered (e.g. Wi-Fi)
     * @param isFromMe                   true when the current user sent the message
     * @param mediaType                  message media type ({@code image}, {@code voice}, etc.)
     * @param mediaUrl                   B2/R2 storage path
     * @param mediaKey                   decrypted AES-256-GCM key (Base64)
     * @param chunked                    true for chunked v2 streaming blobs (skipped)
     * @param messageTs                  message creation timestamp in epoch millis
     * @param nowMs                      current wall-clock time in epoch millis
     * @param alreadyPrefetchedInSession number of items already prefetched in this chat session
     */
    public static boolean shouldPrefetch(boolean isUnmeteredNetwork,
                                         boolean isFromMe,
                                         String mediaType,
                                         String mediaUrl,
                                         String mediaKey,
                                         boolean chunked,
                                         long messageTs,
                                         long nowMs,
                                         int alreadyPrefetchedInSession) {
        if (!isUnmeteredNetwork) return false;
        if (isFromMe) return false;
        if (!isEligibleType(mediaType)) return false;
        if (chunked) return false;
        if (mediaUrl == null || mediaUrl.isEmpty()) return false;
        if (mediaKey == null || mediaKey.isEmpty()) return false;
        if (messageTs <= 0L) return false;
        if (nowMs - messageTs > MAX_PREFETCH_AGE_MS) return false;
        return shouldPrefetch(isUnmeteredNetwork, isFromMe, mediaType, mediaUrl, mediaKey,
                chunked, messageTs, nowMs, alreadyPrefetchedInSession, MAX_PREFETCH_PER_SESSION);
    }

    /** Overload allowing callers to supply a device-tier-specific per-session prefetch cap. */
    public static boolean shouldPrefetch(boolean isUnmeteredNetwork,
                                         boolean isFromMe,
                                         String mediaType,
                                         String mediaUrl,
                                         String mediaKey,
                                         boolean chunked,
                                         long messageTs,
                                         long nowMs,
                                         int alreadyPrefetchedInSession,
                                         int maxPerSession) {
        if (!isUnmeteredNetwork) return false;
        if (isFromMe) return false;
        if (!isEligibleType(mediaType)) return false;
        if (chunked) return false;
        if (mediaUrl == null || mediaUrl.isEmpty()) return false;
        if (mediaKey == null || mediaKey.isEmpty()) return false;
        if (messageTs <= 0L) return false;
        if (nowMs - messageTs > MAX_PREFETCH_AGE_MS) return false;
        return alreadyPrefetchedInSession < Math.max(0, maxPerSession);
    }
}
