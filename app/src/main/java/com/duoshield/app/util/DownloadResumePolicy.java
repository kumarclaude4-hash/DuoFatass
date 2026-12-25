package com.duoshield.app.util;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure, framework-free RFC 9110 HTTP byte-range download resume policy.
 *
 * <p>Decides how {@link B2StorageHelper#downloadFileToDisk} should handle a response
 * when resuming an encrypted media download from an existing partial ciphertext file
 * on disk. Enforces strict {@code Content-Range} offset matching, {@code ETag}
 * consistency across retries, {@code 416 Range Not Satisfiable} EOF recognition,
 * and final byte-count verification so a truncated or mismatched stream can never
 * be spliced into a partial ciphertext blob.
 */
public final class DownloadResumePolicy {

    /** Prefix for deterministic resumable ciphertext scratch files. */
    public static final String PARTIAL_PREFIX = "dl_";

    /** Suffix for deterministic resumable ciphertext scratch files. */
    public static final String PARTIAL_SUFFIX = ".enc.part";

    /** Orphan partial ciphertext files older than 24 hours are swept by {@link TempFileCleaner}. */
    public static final long MAX_PARTIAL_AGE_MS = 24L * 60 * 60 * 1000;

    private static final Pattern CONTENT_RANGE_SATISFIED =
            Pattern.compile("^bytes\\s+(\\d+)-(\\d+)/(\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTENT_RANGE_UNSATISFIED =
            Pattern.compile("^bytes\\s+\\*/(\\d+)$", Pattern.CASE_INSENSITIVE);

    private DownloadResumePolicy() {}

    /** Parsed {@code Content-Range} header. */
    public static final class ContentRange {
        public final long start;
        public final long end;
        public final long total;
        public final boolean unsatisfiable;

        public ContentRange(long start, long end, long total, boolean unsatisfiable) {
            this.start = start;
            this.end = end;
            this.total = total;
            this.unsatisfiable = unsatisfiable;
        }
    }

    /** Action {@link B2StorageHelper} must take for an HTTP download response. */
    public enum Action {
        /** HTTP 200: truncate destination and stream full body from byte 0. */
        WRITE_FULL,
        /** HTTP 206: validated Content-Range & ETag; append body to existing partial file. */
        APPEND_RANGE,
        /** HTTP 416 with total == requestedOffset: existing partial file is already complete. */
        ALREADY_COMPLETE,
        /** Stale/corrupt partial file, offset mismatch, or ETag changed: delete partial and retry. */
        RESET_AND_RETRY,
        /** Permanent 4xx failure (e.g. 401/403/404): do not retry. */
        NON_RETRYABLE_ERROR,
        /** Transient failure (5xx, 429, etc.): preserve partial file and retry. */
        RETRYABLE_ERROR
    }

    /** Result of {@link #evaluateResponse}. */
    public static final class ResumeDecision {
        public final Action action;
        /** Expected final file length on disk after streaming, or {@code -1} if unknown. */
        public final long expectedTotalBytes;
        /** Normalized ETag to carry forward across retries, or {@code null} if absent. */
        public final String normalizedEtag;
        /** Human-readable reason (used for diagnostic exception messages, never sensitive). */
        public final String reason;

        public ResumeDecision(Action action, long expectedTotalBytes,
                              String normalizedEtag, String reason) {
            this.action = action;
            this.expectedTotalBytes = expectedTotalBytes;
            this.normalizedEtag = normalizedEtag;
            this.reason = reason;
        }
    }

    /** Formats a single open-ended HTTP byte-range header ({@code bytes=<offset>-}). */
    public static String formatRangeHeader(long offsetBytes) {
        if (offsetBytes < 0) {
            throw new IllegalArgumentException("offsetBytes must be >= 0");
        }
        return "bytes=" + offsetBytes + "-";
    }

    /**
     * Parses a strict single-range {@code Content-Range} header.
     *
     * @return parsed {@link ContentRange}, or {@code null} if missing, malformed, or unknown-total.
     */
    public static ContentRange parseContentRange(String header) {
        if (header == null) return null;
        String trimmed = header.trim();
        if (trimmed.isEmpty()) return null;

        Matcher mSat = CONTENT_RANGE_SATISFIED.matcher(trimmed);
        if (mSat.matches()) {
            try {
                long start = Long.parseLong(mSat.group(1));
                long end   = Long.parseLong(mSat.group(2));
                long total = Long.parseLong(mSat.group(3));
                if (start < 0 || end < start || total <= end) return null;
                return new ContentRange(start, end, total, false);
            } catch (NumberFormatException e) {
                return null;
            }
        }

        Matcher mUnsat = CONTENT_RANGE_UNSATISFIED.matcher(trimmed);
        if (mUnsat.matches()) {
            try {
                long total = Long.parseLong(mUnsat.group(1));
                if (total < 0) return null;
                return new ContentRange(-1L, -1L, total, true);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** Normalizes an ETag header value (strips surrounding whitespace; returns null if empty). */
    public static String normalizeEtag(String etag) {
        if (etag == null) return null;
        String trimmed = etag.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Evaluates an HTTP response for a resumable streaming download.
     *
     * @param statusCode         HTTP status code.
     * @param requestedOffset    Existing bytes on disk before this request ({@code >= 0}).
     * @param contentRangeHeader Raw {@code Content-Range} header, or {@code null}.
     * @param contentLength      {@code Content-Length} from response body ({@code -1} if unknown).
     * @param previousEtag       ETag observed on an earlier attempt for this partial file, or {@code null}.
     * @param responseEtag       ETag header on this response, or {@code null}.
     */
    public static ResumeDecision evaluateResponse(int statusCode,
                                                  long requestedOffset,
                                                  String contentRangeHeader,
                                                  long contentLength,
                                                  String previousEtag,
                                                  String responseEtag) {
        String prev = normalizeEtag(previousEtag);
        String curr = normalizeEtag(responseEtag);
        String nextEtag = (curr != null) ? curr : prev;

        if (statusCode == 200) {
            long expected = (contentLength >= 0) ? contentLength : -1L;
            return new ResumeDecision(Action.WRITE_FULL, expected, curr, "HTTP 200 full body");
        }

        if (statusCode == 206) {
            if (requestedOffset <= 0) {
                return new ResumeDecision(Action.RESET_AND_RETRY, -1L, null,
                        "Unexpected HTTP 206 without Range offset");
            }
            if (prev != null && curr != null && !prev.equals(curr)) {
                return new ResumeDecision(Action.RESET_AND_RETRY, -1L, null,
                        "ETag mismatch during Range resume");
            }
            ContentRange cr = parseContentRange(contentRangeHeader);
            if (cr == null || cr.unsatisfiable || cr.start != requestedOffset) {
                return new ResumeDecision(Action.RESET_AND_RETRY, -1L, null,
                        "Invalid or mismatched Content-Range on HTTP 206");
            }
            return new ResumeDecision(Action.APPEND_RANGE, cr.total, nextEtag,
                    "HTTP 206 resume from offset " + requestedOffset);
        }

        if (statusCode == 416) {
            ContentRange cr = parseContentRange(contentRangeHeader);
            if (cr != null && cr.unsatisfiable && requestedOffset > 0 && cr.total == requestedOffset) {
                return new ResumeDecision(Action.ALREADY_COMPLETE, cr.total, nextEtag,
                        "HTTP 416 confirms partial file already complete");
            }
            return new ResumeDecision(Action.RESET_AND_RETRY, -1L, null,
                    "HTTP 416 offset exceeds remote object size");
        }

        if (statusCode == 408 || statusCode == 429) {
            return new ResumeDecision(Action.RETRYABLE_ERROR, -1L, prev,
                    "HTTP " + statusCode + " transient throttle/timeout");
        }

        if (statusCode >= 400 && statusCode < 500) {
            return new ResumeDecision(Action.NON_RETRYABLE_ERROR, -1L, null,
                    "HTTP " + statusCode + " client error");
        }

        return new ResumeDecision(Action.RETRYABLE_ERROR, -1L, prev,
                "HTTP " + statusCode + " server error");
    }

    /**
     * Checks whether the file on disk reached the expected total size after streaming.
     * Returns {@code true} if the server did not advertise a total length ({@code < 0})
     * or if {@code actualBytesOnDisk == expectedTotalBytes}.
     */
    public static boolean isCompleteDownload(long actualBytesOnDisk, long expectedTotalBytes) {
        if (expectedTotalBytes < 0) return true;
        return actualBytesOnDisk == expectedTotalBytes;
    }

    /**
     * Produces a deterministic, filesystem-safe partial ciphertext filename for {@code objectKey}.
     * Uses the first 24 hex chars (96 bits) of SHA-256 so the filename never leaks object key
     * structure while still letting subsequent retries resume the same partial blob.
     */
    public static String partialFileName(String objectKey) {
        String key = (objectKey == null) ? "" : objectKey;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(PARTIAL_PREFIX.length() + 24 + PARTIAL_SUFFIX.length());
            sb.append(PARTIAL_PREFIX);
            for (int i = 0; i < 12; i++) {
                sb.append(String.format(Locale.US, "%02x", digest[i] & 0xFF));
            }
            sb.append(PARTIAL_SUFFIX);
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is guaranteed on every JVM and Android runtime.
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Returns {@code true} if {@code t} (or any cause in its chain) represents a cryptographic
     * authentication/integrity failure (e.g. {@code AEADBadTagException} or
     * {@code GeneralSecurityException}), meaning any persisted partial ciphertext file should
     * be discarded so the next attempt downloads cleanly from byte 0.
     */
    public static boolean isCryptoIntegrityFailure(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 12) {
            if (cur instanceof GeneralSecurityException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }
}
