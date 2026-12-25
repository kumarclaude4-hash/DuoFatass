package com.duoshield.app.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

public class MediaUploadPolicyTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void computeBackoffScalesExponentiallyAndCapsAtSixHours() {
        assertEquals(TimeUnit.SECONDS.toMillis(30), MediaUploadPolicy.computeBackoffMs(0));
        assertEquals(TimeUnit.SECONDS.toMillis(30), MediaUploadPolicy.computeBackoffMs(1));
        assertEquals(TimeUnit.SECONDS.toMillis(60), MediaUploadPolicy.computeBackoffMs(2));
        assertEquals(TimeUnit.SECONDS.toMillis(120), MediaUploadPolicy.computeBackoffMs(3));
        assertTrue(MediaUploadPolicy.computeBackoffMs(8) <= MediaUploadPolicy.MAX_BACKOFF_MS);
        assertTrue(MediaUploadPolicy.computeBackoffMs(20) <= MediaUploadPolicy.MAX_BACKOFF_MS);
    }

    @Test
    public void permanentHttpErrorsTerminateImmediatelyWhileTransientRetry() {
        assertTrue(MediaUploadPolicy.isPermanentError("Upload failed [400] bad request"));
        assertTrue(MediaUploadPolicy.isPermanentError("Upload failed [401] unauthorized"));
        assertTrue(MediaUploadPolicy.isPermanentError("Upload failed [403] forbidden"));
        assertTrue(MediaUploadPolicy.isPermanentError("Upload failed [404] not found"));
        assertTrue(MediaUploadPolicy.isPermanentError("Upload failed [413] too large"));

        assertFalse(MediaUploadPolicy.isPermanentError("Upload failed [503] service unavailable"));
        assertFalse(MediaUploadPolicy.isPermanentError("Unable to resolve host"));
        assertFalse(MediaUploadPolicy.isPermanentError(null));

        assertTrue(MediaUploadPolicy.isTerminalFailure(1, "HTTP [413] file too large"));
        assertFalse(MediaUploadPolicy.isTerminalFailure(1, "SocketTimeoutException"));
        assertFalse(MediaUploadPolicy.isTerminalFailure(7, "SocketTimeoutException"));
        assertTrue(MediaUploadPolicy.isTerminalFailure(8, "SocketTimeoutException"));
    }

    @Test
    public void pendingUploadFileNameSanitizesAndAppendsEncSuffix() {
        assertEquals("abc-123_def.enc", MediaUploadPolicy.pendingUploadFileName("abc-123_def"));
        assertEquals(".._.._etc_passwd.enc", MediaUploadPolicy.pendingUploadFileName("../../etc/passwd"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void pendingUploadFileNameRejectsBlankId() {
        MediaUploadPolicy.pendingUploadFileName("   ");
    }

    @Test
    public void isValidStagedEncFileEnforcesStagingDirContainmentAndSuffix() throws IOException {
        File stagingDir = tmp.newFolder("pending_uploads");
        File siblingDir = tmp.newFolder("other");

        File validEnc = new File(stagingDir, "msg-1.enc");
        assertTrue(validEnc.createNewFile());
        assertTrue(MediaUploadPolicy.isValidStagedEncFile(stagingDir, validEnc));

        File wrongSuffix = new File(stagingDir, "msg-1.mp4");
        assertTrue(wrongSuffix.createNewFile());
        assertFalse(MediaUploadPolicy.isValidStagedEncFile(stagingDir, wrongSuffix));

        File outsideFile = new File(siblingDir, "msg-1.enc");
        assertTrue(outsideFile.createNewFile());
        assertFalse(MediaUploadPolicy.isValidStagedEncFile(stagingDir, outsideFile));

        File traversal = new File(stagingDir, "../other/msg-1.enc");
        assertFalse(MediaUploadPolicy.isValidStagedEncFile(stagingDir, traversal));
    }

    @Test
    public void multipartThresholdAndChunkMathAreExact() {
        long partSize = MediaUploadPolicy.MULTIPART_PART_SIZE_BYTES;
        assertFalse(MediaUploadPolicy.shouldUseMultipart(MediaUploadPolicy.MULTIPART_THRESHOLD_BYTES));
        assertTrue(MediaUploadPolicy.shouldUseMultipart(MediaUploadPolicy.MULTIPART_THRESHOLD_BYTES + 1));

        assertEquals(0, MediaUploadPolicy.totalPartCount(0));
        assertEquals(1, MediaUploadPolicy.totalPartCount(partSize));
        assertEquals(2, MediaUploadPolicy.totalPartCount(partSize + 1));
        assertEquals(3, MediaUploadPolicy.totalPartCount(20L * 1024L * 1024L));

        assertEquals(0L, MediaUploadPolicy.partOffset(1));
        assertEquals(partSize, MediaUploadPolicy.partOffset(2));
        assertEquals(partSize, MediaUploadPolicy.partLength(20L * 1024L * 1024L, 1));
        assertEquals(partSize, MediaUploadPolicy.partLength(20L * 1024L * 1024L, 2));
        assertEquals(4L * 1024L * 1024L, MediaUploadPolicy.partLength(20L * 1024L * 1024L, 3));
    }
}
