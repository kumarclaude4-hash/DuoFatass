package com.duoshield.app.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Unit tests for allocation-light {@link TimeFormatter} and {@link DateHeaderHelper}
 * (Poco C51 scroll optimization).
 */
public class TimeFormatterAndDateHeaderTest {

    @Test
    public void timeFormatterHandlesZeroAndValidTimestamps() {
        assertEquals("", TimeFormatter.format(0L));
        assertEquals("", TimeFormatter.formatTimeOnly(-1L));
        assertEquals("", TimeFormatter.formatFull(0L));

        long now = System.currentTimeMillis();
        String hhmm = TimeFormatter.formatTimeOnly(now);
        assertEquals(5, hhmm.length());
        assertEquals(':', hhmm.charAt(2));
        assertEquals(hhmm, TimeFormatter.format(now));
        assertEquals("Yesterday", TimeFormatter.format(now - 24L * 60 * 60 * 1000));
        assertFalse(TimeFormatter.formatFull(now).isEmpty());
    }

    @Test
    public void dateHeaderHelperDetectsDayBoundariesAndLabels() {
        long now = System.currentTimeMillis();
        assertTrue(DateHeaderHelper.needsHeader(0L, now));
        assertFalse(DateHeaderHelper.needsHeader(now, now));
        assertTrue(DateHeaderHelper.needsHeader(now - 25L * 60 * 60 * 1000, now));
        assertEquals("Today", DateHeaderHelper.getLabel(now));
        assertEquals("Yesterday", DateHeaderHelper.getLabel(now - 24L * 60 * 60 * 1000));
    }
}
