package com.duoshield.app.util;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MediaPrefetchPolicyTest {

    private static final long NOW = 1_750_000_000_000L;
    private static final long RECENT = NOW - 60_000L;
    private static final long OLD = NOW - MediaPrefetchPolicy.MAX_PREFETCH_AGE_MS - 1_000L;

    @Test
    public void allowsRecentIncomingImageAndVoiceOnUnmeteredNetwork() {
        assertTrue(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "image", "b2:media/c1/a.jpg", "keyA", false, RECENT, NOW, 0));
        assertTrue(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "voice", "b2:media/c1/v.m4a", "keyV", false, RECENT, NOW, 5));
    }

    @Test
    public void rejectsMeteredOutgoingHeavyOrChunkedMedia() {
        // Metered cellular
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                false, false, "image", "b2:media/c1/a.jpg", "keyA", false, RECENT, NOW, 0));
        // Outgoing self message
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, true, "image", "b2:media/c1/a.jpg", "keyA", false, RECENT, NOW, 0));
        // Heavy types (video / document / album / text)
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "video", "b2:media/c1/v.mp4", "keyV", false, RECENT, NOW, 0));
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "file", "b2:media/c1/d.pdf", "keyD", false, RECENT, NOW, 0));
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "text", "b2:media/c1/a.jpg", "keyA", false, RECENT, NOW, 0));
        // Chunked v2 streaming blob
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "image", "b2:media/c1/a.jpg", "keyA", true, RECENT, NOW, 0));
    }

    @Test
    public void rejectsMissingFieldsStaleHistoryAndSessionBudgetExceeded() {
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "image", null, "keyA", false, RECENT, NOW, 0));
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "image", "b2:media/c1/a.jpg", "", false, RECENT, NOW, 0));
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "image", "b2:media/c1/a.jpg", "keyA", false, 0L, NOW, 0));
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "image", "b2:media/c1/a.jpg", "keyA", false, OLD, NOW, 0));
        assertFalse(MediaPrefetchPolicy.shouldPrefetch(
                true, false, "image", "b2:media/c1/a.jpg", "keyA", false, RECENT, NOW,
                MediaPrefetchPolicy.MAX_PREFETCH_PER_SESSION));
    }
}
