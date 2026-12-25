package com.duoshield.app.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import javax.crypto.AEADBadTagException;

public class DownloadResumePolicyTest {

    @Test
    public void formatRangeHeader_formatsValidOffset() {
        assertEquals("bytes=0-", DownloadResumePolicy.formatRangeHeader(0L));
        assertEquals("bytes=1048576-", DownloadResumePolicy.formatRangeHeader(1048576L));
    }

    @Test(expected = IllegalArgumentException.class)
    public void formatRangeHeader_rejectsNegativeOffset() {
        DownloadResumePolicy.formatRangeHeader(-1L);
    }

    @Test
    public void parseContentRange_parsesSatisfiedAndUnsatisfiableHeaders() {
        DownloadResumePolicy.ContentRange sat =
                DownloadResumePolicy.parseContentRange("bytes 1000-1999/2000");
        assertNotNull(sat);
        assertFalse(sat.unsatisfiable);
        assertEquals(1000L, sat.start);
        assertEquals(1999L, sat.end);
        assertEquals(2000L, sat.total);

        DownloadResumePolicy.ContentRange unsat =
                DownloadResumePolicy.parseContentRange("bytes */2000");
        assertNotNull(unsat);
        assertTrue(unsat.unsatisfiable);
        assertEquals(2000L, unsat.total);
    }

    @Test
    public void parseContentRange_rejectsMalformedAndInvalidRanges() {
        assertNull(DownloadResumePolicy.parseContentRange(null));
        assertNull(DownloadResumePolicy.parseContentRange(""));
        assertNull(DownloadResumePolicy.parseContentRange("items 0-10/20"));
        assertNull(DownloadResumePolicy.parseContentRange("bytes 10-5/20"));
        assertNull(DownloadResumePolicy.parseContentRange("bytes 0-20/20"));
        assertNull(DownloadResumePolicy.parseContentRange("bytes 0-10/*"));
        assertNull(DownloadResumePolicy.parseContentRange("bytes -5/10"));
    }

    @Test
    public void evaluateResponse_handles200FreshAndFallback() {
        DownloadResumePolicy.ResumeDecision d = DownloadResumePolicy.evaluateResponse(
                200, 0L, null, 4096L, null, "\"etag1\"");
        assertEquals(DownloadResumePolicy.Action.WRITE_FULL, d.action);
        assertEquals(4096L, d.expectedTotalBytes);
        assertEquals("\"etag1\"", d.normalizedEtag);

        // Server ignored Range and returned full 200 -> overwrite from byte 0
        DownloadResumePolicy.ResumeDecision fallback = DownloadResumePolicy.evaluateResponse(
                200, 1024L, null, 4096L, "\"etag1\"", "\"etag2\"");
        assertEquals(DownloadResumePolicy.Action.WRITE_FULL, fallback.action);
        assertEquals(4096L, fallback.expectedTotalBytes);
        assertEquals("\"etag2\"", fallback.normalizedEtag);
    }

    @Test
    public void evaluateResponse_handles206ValidResumeAndDetectsMismatches() {
        DownloadResumePolicy.ResumeDecision ok = DownloadResumePolicy.evaluateResponse(
                206, 1024L, "bytes 1024-4095/4096", 3072L, "\"etag1\"", "\"etag1\"");
        assertEquals(DownloadResumePolicy.Action.APPEND_RANGE, ok.action);
        assertEquals(4096L, ok.expectedTotalBytes);
        assertEquals("\"etag1\"", ok.normalizedEtag);

        // Mismatched start offset -> must reset, never splice!
        DownloadResumePolicy.ResumeDecision badOffset = DownloadResumePolicy.evaluateResponse(
                206, 1024L, "bytes 512-4095/4096", 3584L, "\"etag1\"", "\"etag1\"");
        assertEquals(DownloadResumePolicy.Action.RESET_AND_RETRY, badOffset.action);

        // Missing Content-Range on 206 -> reset
        DownloadResumePolicy.ResumeDecision missingCr = DownloadResumePolicy.evaluateResponse(
                206, 1024L, null, 3072L, "\"etag1\"", "\"etag1\"");
        assertEquals(DownloadResumePolicy.Action.RESET_AND_RETRY, missingCr.action);

        // ETag changed between attempts -> reset
        DownloadResumePolicy.ResumeDecision badEtag = DownloadResumePolicy.evaluateResponse(
                206, 1024L, "bytes 1024-4095/4096", 3072L, "\"etag1\"", "\"etag2\"");
        assertEquals(DownloadResumePolicy.Action.RESET_AND_RETRY, badEtag.action);

        // Unexpected 206 when requestedOffset == 0 -> reset
        DownloadResumePolicy.ResumeDecision unrequested = DownloadResumePolicy.evaluateResponse(
                206, 0L, "bytes 0-4095/4096", 4096L, null, "\"etag1\"");
        assertEquals(DownloadResumePolicy.Action.RESET_AND_RETRY, unrequested.action);
    }

    @Test
    public void evaluateResponse_handles416CompleteVsCorruptPartial() {
        DownloadResumePolicy.ResumeDecision done = DownloadResumePolicy.evaluateResponse(
                416, 4096L, "bytes */4096", 0L, "\"etag1\"", null);
        assertEquals(DownloadResumePolicy.Action.ALREADY_COMPLETE, done.action);
        assertEquals(4096L, done.expectedTotalBytes);

        // Local partial file is larger than remote object -> reset and redownload
        DownloadResumePolicy.ResumeDecision corrupt = DownloadResumePolicy.evaluateResponse(
                416, 5000L, "bytes */4096", 0L, "\"etag1\"", null);
        assertEquals(DownloadResumePolicy.Action.RESET_AND_RETRY, corrupt.action);

        // 416 without Content-Range -> reset
        DownloadResumePolicy.ResumeDecision noCr = DownloadResumePolicy.evaluateResponse(
                416, 4096L, null, 0L, null, null);
        assertEquals(DownloadResumePolicy.Action.RESET_AND_RETRY, noCr.action);
    }

    @Test
    public void evaluateResponse_classifiesErrorsCorrectly() {
        assertEquals(DownloadResumePolicy.Action.NON_RETRYABLE_ERROR,
                DownloadResumePolicy.evaluateResponse(404, 1024L, null, 0L, null, null).action);
        assertEquals(DownloadResumePolicy.Action.NON_RETRYABLE_ERROR,
                DownloadResumePolicy.evaluateResponse(403, 1024L, null, 0L, null, null).action);
        assertEquals(DownloadResumePolicy.Action.RETRYABLE_ERROR,
                DownloadResumePolicy.evaluateResponse(429, 1024L, null, 0L, null, null).action);
        assertEquals(DownloadResumePolicy.Action.RETRYABLE_ERROR,
                DownloadResumePolicy.evaluateResponse(503, 1024L, null, 0L, null, null).action);
    }

    @Test
    public void isCompleteDownload_detectsTruncation() {
        assertTrue(DownloadResumePolicy.isCompleteDownload(4096L, 4096L));
        assertTrue(DownloadResumePolicy.isCompleteDownload(1234L, -1L));
        assertFalse(DownloadResumePolicy.isCompleteDownload(4000L, 4096L));
        assertFalse(DownloadResumePolicy.isCompleteDownload(5000L, 4096L));
    }

    @Test
    public void partialFileName_isDeterministicSafeAndDistinct() {
        String a1 = DownloadResumePolicy.partialFileName("media/conv1/uuid-1.bin");
        String a2 = DownloadResumePolicy.partialFileName("media/conv1/uuid-1.bin");
        String b  = DownloadResumePolicy.partialFileName("media/conv1/uuid-2.bin");

        assertEquals(a1, a2);
        assertNotEquals(a1, b);
        assertTrue(a1.startsWith(DownloadResumePolicy.PARTIAL_PREFIX));
        assertTrue(a1.endsWith(DownloadResumePolicy.PARTIAL_SUFFIX));
        assertFalse(a1.contains("/"));
    }

    @Test
    public void isCryptoIntegrityFailure_detectsDirectAndWrappedSecurityExceptions() {
        assertTrue(DownloadResumePolicy.isCryptoIntegrityFailure(new AEADBadTagException("tag")));
        assertTrue(DownloadResumePolicy.isCryptoIntegrityFailure(
                new IOException("wrapped", new AEADBadTagException("tag"))));
        assertFalse(DownloadResumePolicy.isCryptoIntegrityFailure(new IOException("timeout")));
        assertFalse(DownloadResumePolicy.isCryptoIntegrityFailure(null));
    }
}
