package com.duoshield.app.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Guards the explicit LOW resource contract without depending on Android runtime probes. */
public class DevicePerformanceTierPolicyTest {

    @Test
    public void lowTierUsesStrictBoundedBudgets() {
        DevicePerformanceTier low = DevicePerformanceTier.LOW;

        assertEquals(250, low.initialChatWindow());
        assertEquals(12, low.recyclerViewCacheSize());
        assertEquals(8, low.recyclerViewPrefetchCount());
        assertEquals(2, low.mediaConcurrency());
        assertEquals(12, low.mediaPreviewCount());
        assertEquals(1080, low.listImageEdgePx());
        assertTrue(low.shortCpuWorkerCount() >= 2 && low.shortCpuWorkerCount() <= 3);
        assertEquals(3, low.shortIoWorkerCount());
        assertEquals(128, low.shortJobQueueCapacity());
        assertEquals(1, low.linkPreviewConcurrency());
        assertEquals(24, low.linkPreviewCacheEntries());
        assertEquals(32L * 1024L * 1024L, low.firestoreCacheBytes());
        assertEquals(8L * 1024L * 1024L, low.glideBitmapPoolBytes());
        assertEquals(6L * 1024L * 1024L, low.glideMemoryCacheBytes());
        assertEquals(50L * 1024L * 1024L, low.glideDiskCacheBytes());
    }

    @Test
    public void strongerTiersRetainLargerExistingBehavior() {
        DevicePerformanceTier low = DevicePerformanceTier.LOW;
        DevicePerformanceTier mid = DevicePerformanceTier.MID;

        assertTrue(mid.initialChatWindow() > low.initialChatWindow());
        assertTrue(mid.mediaConcurrency() > low.mediaConcurrency());
        assertTrue(mid.listImageEdgePx() > low.listImageEdgePx());
        assertTrue(mid.glideMemoryCacheBytes() > low.glideMemoryCacheBytes());
        assertEquals(DevicePerformanceTier.LOW, DevicePerformanceTier.LOW.demoted());
        assertEquals(DevicePerformanceTier.LOW, DevicePerformanceTier.MID.demoted());
        assertEquals(DevicePerformanceTier.MID, DevicePerformanceTier.HIGH.demoted());
    }

    @Test
    public void pocoC51AndBudgetHelioSocsMatchKnownLowTierSoc() {
        assertTrue(DevicePerformanceTier.isKnownLowTierSoc("MT6765V/XB", "mt6765", "water"));
        assertTrue(DevicePerformanceTier.isKnownLowTierSoc("MediaTek Helio G36", "qcom", "poco"));
        assertTrue(DevicePerformanceTier.isKnownLowTierSoc("", "mt6762", "dandelion"));
        assertTrue(!DevicePerformanceTier.isKnownLowTierSoc("SM8550", "qcom", "kalama"));
        assertTrue(!DevicePerformanceTier.isKnownLowTierSoc("Tensor G3", "zuma", "husky"));
    }

    @Test
    public void lowTierTightensB2CachesAndPrefetchCap() {
        DevicePerformanceTier low = DevicePerformanceTier.LOW;
        DevicePerformanceTier mid = DevicePerformanceTier.MID;

        assertEquals(12 * 1024 * 1024, low.b2MediaCacheBytes());
        assertEquals(3 * 1024 * 1024, low.b2ThumbCacheBytes());
        assertEquals(2, low.mediaPrefetchLimit());
        assertTrue(mid.b2MediaCacheBytes() > low.b2MediaCacheBytes());
        assertTrue(mid.b2ThumbCacheBytes() > low.b2ThumbCacheBytes());
        assertTrue(mid.mediaPrefetchLimit() > low.mediaPrefetchLimit());
    }
}
