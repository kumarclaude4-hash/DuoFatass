package com.duoshield.app.util;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * Pure retry, staging-path, and error-classification policy for background media uploads.
 * Kept free of Android framework dependencies so unit tests can exercise every branch directly.
 */
public final class MediaUploadPolicy {
    public static final int MAX_ATTEMPTS = 8;
    public static final long BASE_BACKOFF_SECONDS = 15L;
    public static final long MAX_BACKOFF_MS = TimeUnit.HOURS.toMillis(6);
    public static final String ENC_SUFFIX = ".enc";

    private MediaUploadPolicy() {}

    /**
     * Computes capped exponential backoff in milliseconds for a failed upload attempt.
     * Attempt 1 -> 30s, Attempt 2 -> 60s, ..., capped at 6 hours.
     */
    public static long computeBackoffMs(int attemptCount) {
        int clamped = Math.min(Math.max(1, attemptCount), 8);
        return Math.min(MAX_BACKOFF_MS, TimeUnit.SECONDS.toMillis(BASE_BACKOFF_SECONDS << clamped));
    }

    /**
     * Returns true for non-retryable client/config errors (HTTP 400, 401, 403, 404, 413)
     * where retrying the exact same payload will never succeed.
     */
    public static boolean isPermanentError(String errorMessage) {
        if (errorMessage == null || errorMessage.isEmpty()) return false;
        return errorMessage.contains("[400]")
                || errorMessage.contains("[401]")
                || errorMessage.contains("[403]")
                || errorMessage.contains("[404]")
                || errorMessage.contains("[413]");
    }

    /** Returns true when the job should be marked permanently failed rather than retried. */
    public static boolean isTerminalFailure(int attemptCount, String errorMessage) {
        return attemptCount >= MAX_ATTEMPTS || isPermanentError(errorMessage);
    }

    /** Builds a safe flat filename inside the ciphertext staging directory. */
    public static String pendingUploadFileName(String msgId) {
        if (msgId == null || msgId.trim().isEmpty()) {
            throw new IllegalArgumentException("msgId must not be empty");
        }
        String sanitized = msgId.replaceAll("[^A-Za-z0-9._-]", "_");
        return sanitized + ENC_SUFFIX;
    }

    /**
     * Verifies that {@code candidate} resides directly inside {@code stagingDir} and uses
     * the ciphertext {@code .enc} suffix, preventing path traversal or accidental upload of
     * arbitrary cache files.
     */
    public static boolean isValidStagedEncFile(File stagingDir, File candidate) {
        if (stagingDir == null || candidate == null) return false;
        String name = candidate.getName();
        if (!name.endsWith(ENC_SUFFIX)) return false;
        try {
            String dirCanon = stagingDir.getCanonicalPath();
            String fileCanon = candidate.getCanonicalPath();
            if (!dirCanon.endsWith(File.separator)) {
                dirCanon = dirCanon + File.separator;
            }
            return fileCanon.startsWith(dirCanon);
        } catch (IOException e) {
            return false;
        }
    }
}
