package com.duoshield.app.util;

/**
 * Pure monotonic state machine for outgoing message delivery & read ticks.
 *
 * <p>Progression order:
 * {@code uploading / pending (0)} &rarr; {@code sent (1)} &rarr;
 * {@code delivered (2)} &rarr; {@code read (3)}.
 *
 * <p>Prevents delayed Firestore snapshots, offline-cache echoes, or sender-side
 * {@code markDeliveredByIds()} batches from regressing a {@code read} tick back to
 * {@code delivered}/{@code sent}, and prevents {@code last_read_<uid>} cutoffs from
 * falsely marking {@code pending}, {@code uploading}, or {@code failed} messages as read.
 */
public final class MessageStatusPolicy {

    private MessageStatusPolicy() {}

    /** Numeric progression rank for receipt states, or -1 for non-receipt/terminal error states. */
    public static int rank(String status) {
        if (status == null) return 0;
        switch (status) {
            case "uploading":
            case "pending":
                return 0;
            case "sent":
                return 1;
            case "delivered":
                return 2;
            case "read":
                return 3;
            default:
                return -1;
        }
    }

    /**
     * Returns {@code true} if transitioning from {@code currentStatus} to {@code nextStatus}
     * is a valid forward progression.
     *
     * <ul>
     *   <li>{@code decrypt_failed} is never overwritten by a receipt status.</li>
     *   <li>{@code failed} may only transition to {@code pending}/{@code uploading}/{@code sent}
     *       (explicit retry), never directly to {@code delivered}/{@code read}.</li>
     *   <li>{@code pending}/{@code uploading} may transition to {@code failed} or {@code sent},
     *       never directly to {@code delivered}/{@code read} via a conversation cutoff.</li>
     *   <li>{@code sent} &rarr; {@code delivered} &rarr; {@code read} is strictly forward-only.</li>
     * </ul>
     */
    public static boolean canAdvance(String currentStatus, String nextStatus) {
        if (nextStatus == null || nextStatus.isEmpty()) return false;
        if ("decrypt_failed".equals(currentStatus)) return false;
        if (nextStatus.equals(currentStatus)) return false;

        if ("failed".equals(nextStatus)) {
            return currentStatus == null
                    || "pending".equals(currentStatus)
                    || "uploading".equals(currentStatus);
        }
        if ("failed".equals(currentStatus)) {
            return "pending".equals(nextStatus)
                    || "uploading".equals(nextStatus)
                    || "sent".equals(nextStatus);
        }

        int curRank = rank(currentStatus);
        int nextRank = rank(nextStatus);
        if (curRank < 0 || nextRank < 0) return false;
        return nextRank > curRank;
    }

    /**
     * Returns {@code true} when a conversation-level {@code last_read_<partnerUid>} cutoff
     * may advance an outgoing message to {@code read}. Only messages already on the server
     * ({@code sent} or {@code delivered}) qualify — never {@code pending}, {@code uploading},
     * or {@code failed}.
     */
    public static boolean canAdvanceByReadCutoff(String currentStatus) {
        return "sent".equals(currentStatus) || "delivered".equals(currentStatus);
    }
}
