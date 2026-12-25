package com.duoshield.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.duoshield.app.util.DevicePerformanceTier;

import org.junit.Test;

/**
 * Unit tests for {@link VideoTranscoder}'s tier-aware resolution, frame rate, and
 * bitrate ceilings (Poco C51 / Helio G36 optimization).
 */
public class VideoTranscoderPolicyTest {

    @Test
    public void lowTierUses480p24FpsAnd2MbpsCeiling() {
        assertEquals(854, VideoTranscoder.targetLongEdgePx(DevicePerformanceTier.LOW));
        assertEquals(24, VideoTranscoder.targetFrameRate(DevicePerformanceTier.LOW));
        assertEquals(2_000_000, VideoTranscoder.maxVideoBitrateBps(DevicePerformanceTier.LOW));
    }

    @Test
    public void midAndHighTiersKeep720p30FpsAnd6MbpsCeiling() {
        for (DevicePerformanceTier tier : new DevicePerformanceTier[]{
                DevicePerformanceTier.MID, DevicePerformanceTier.HIGH}) {
            assertEquals(1280, VideoTranscoder.targetLongEdgePx(tier));
            assertEquals(30, VideoTranscoder.targetFrameRate(tier));
            assertEquals(6_000_000, VideoTranscoder.maxVideoBitrateBps(tier));
        }
    }

    @Test
    public void budgetVideoBitrateRespectsTierCeiling() {
        int lowBps = VideoTranscoder.budgetVideoBitrate(
                25L * 1024 * 1024, 5_000L, true,
                VideoTranscoder.maxVideoBitrateBps(DevicePerformanceTier.LOW));
        int highBps = VideoTranscoder.budgetVideoBitrate(
                25L * 1024 * 1024, 5_000L, true,
                VideoTranscoder.maxVideoBitrateBps(DevicePerformanceTier.HIGH));
        assertEquals(2_000_000, lowBps);
        assertEquals(6_000_000, highBps);
        assertTrue(highBps > lowBps);
    }
}
