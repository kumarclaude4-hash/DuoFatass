package com.duoshield.app.security;

/**
 * Pure outgoing-send trust policy for Signal safety-number changes and QR verification
 * mismatches. Kept Android-free so JVM unit tests verify every decision branch directly.
 */
public final class SafetyNumberSendPolicy {

    public enum Action {
        /** Normal send — no unresolved safety-number change or mismatch. */
        ALLOW,
        /** Partner's identity key changed and has not yet been acknowledged in this session. */
        CONFIRM_CHANGED,
        /** Last manual QR verification explicitly failed — always confirm before sending. */
        CONFIRM_MISMATCH
    }

    private SafetyNumberSendPolicy() {}

    /**
     * Evaluates whether an outgoing send should proceed immediately or prompt the user
     * to verify the partner's safety number first.
     *
     * @param isMismatch              true if the last manual QR scan explicitly failed
     * @param isSafetyNumberChanged   true if the partner's Signal identity key changed
     * @param acknowledgedInSession   true if the user already tapped "Send anyway" for a
     *                                non-mismatch key change during this chat session
     */
    public static Action evaluate(boolean isMismatch, boolean isSafetyNumberChanged,
                                  boolean acknowledgedInSession) {
        if (isMismatch) {
            return Action.CONFIRM_MISMATCH;
        }
        if (isSafetyNumberChanged && !acknowledgedInSession) {
            return Action.CONFIRM_CHANGED;
        }
        return Action.ALLOW;
    }

    /** Trust warning badge surfaced on conversation-list rows for 1:1 chats. */
    public enum BadgeState {
        /** No warning badge (normal 1:1 chat or group chat). */
        NONE,
        /** Partner's Signal identity key changed and has not yet been re-verified. */
        KEY_CHANGED,
        /** Last manual QR verification explicitly failed — highest-priority warning. */
        QR_MISMATCH
    }

    /**
     * Evaluates which warning badge (if any) should appear on a conversation-list row.
     * Group chats do not have a single 1:1 Signal safety number and always return {@link BadgeState#NONE}.
     */
    public static BadgeState evaluateBadge(boolean isGroup,
                                           boolean isMismatch,
                                           boolean isSafetyNumberChanged) {
        if (isGroup) {
            return BadgeState.NONE;
        }
        if (isMismatch) {
            return BadgeState.QR_MISMATCH;
        }
        if (isSafetyNumberChanged) {
            return BadgeState.KEY_CHANGED;
        }
        return BadgeState.NONE;
    }
}
