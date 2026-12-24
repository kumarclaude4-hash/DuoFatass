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
}
