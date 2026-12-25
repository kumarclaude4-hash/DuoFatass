package com.duoshield.app.security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.duoshield.app.util.VerificationStore;

import org.junit.Test;

public class SafetyNumberSendPolicyTest {

    @Test
    public void allowsNormalSendWhenNoWarningExists() {
        assertEquals(SafetyNumberSendPolicy.Action.ALLOW,
                SafetyNumberSendPolicy.evaluate(false, false, false));
        assertEquals(SafetyNumberSendPolicy.Action.ALLOW,
                SafetyNumberSendPolicy.evaluate(false, false, true));
    }

    @Test
    public void confirmsKeyChangeUntilAcknowledgedInSession() {
        assertEquals(SafetyNumberSendPolicy.Action.CONFIRM_CHANGED,
                SafetyNumberSendPolicy.evaluate(false, true, false));
        assertEquals(SafetyNumberSendPolicy.Action.ALLOW,
                SafetyNumberSendPolicy.evaluate(false, true, true));
    }

    @Test
    public void qrMismatchAlwaysRequiresConfirmationEvenIfSessionAcknowledged() {
        assertEquals(SafetyNumberSendPolicy.Action.CONFIRM_MISMATCH,
                SafetyNumberSendPolicy.evaluate(true, true, false));
        assertEquals(SafetyNumberSendPolicy.Action.CONFIRM_MISMATCH,
                SafetyNumberSendPolicy.evaluate(true, true, true));
        assertEquals(SafetyNumberSendPolicy.Action.CONFIRM_MISMATCH,
                SafetyNumberSendPolicy.evaluate(true, false, true));
    }

    @Test
    public void verificationStoreRecognizesExactPartnerSafetyNumberPrefKeys() {
        assertTrue(VerificationStore.isSafetyNumberKey("safety_num_changed_alice", "alice"));
        assertTrue(VerificationStore.isSafetyNumberKey("safety_num_mismatch_alice", "alice"));
        assertTrue(VerificationStore.isSafetyNumberKey("verified_at_alice", "alice"));
        assertTrue(VerificationStore.isSafetyNumberKey("verified_fp_alice", "alice"));

        assertFalse(VerificationStore.isSafetyNumberKey("safety_num_changed_bob", "alice"));
        assertFalse(VerificationStore.isSafetyNumberKey("theme_mode", "alice"));
        assertFalse(VerificationStore.isSafetyNumberKey(null, "alice"));
        assertFalse(VerificationStore.isSafetyNumberKey("safety_num_changed_alice", null));
    }

    @Test
    public void evaluateBadgeReturnsExpectedTrustBadgeForDirectAndGroupChats() {
        assertEquals(SafetyNumberSendPolicy.BadgeState.NONE,
                SafetyNumberSendPolicy.evaluateBadge(false, false, false));
        assertEquals(SafetyNumberSendPolicy.BadgeState.KEY_CHANGED,
                SafetyNumberSendPolicy.evaluateBadge(false, false, true));
        assertEquals(SafetyNumberSendPolicy.BadgeState.QR_MISMATCH,
                SafetyNumberSendPolicy.evaluateBadge(false, true, true));
        assertEquals(SafetyNumberSendPolicy.BadgeState.QR_MISMATCH,
                SafetyNumberSendPolicy.evaluateBadge(false, true, false));
        // Group chats never show a 1:1 safety-number badge
        assertEquals(SafetyNumberSendPolicy.BadgeState.NONE,
                SafetyNumberSendPolicy.evaluateBadge(true, true, true));
    }

    @Test
    public void verificationStoreRecognizesAnySafetyNumberPrefKey() {
        assertTrue(VerificationStore.isAnySafetyNumberKey("safety_num_changed_alice"));
        assertTrue(VerificationStore.isAnySafetyNumberKey("safety_num_mismatch_bob"));
        assertTrue(VerificationStore.isAnySafetyNumberKey("verified_at_carol"));
        assertTrue(VerificationStore.isAnySafetyNumberKey("verified_fp_dave"));
        assertFalse(VerificationStore.isAnySafetyNumberKey("theme_mode"));
        assertFalse(VerificationStore.isAnySafetyNumberKey(""));
        assertFalse(VerificationStore.isAnySafetyNumberKey(null));
    }

    @Test
    public void evaluateBackgroundSendEnforcesTrustAndAppLockPrecedence() {
        assertEquals(SafetyNumberSendPolicy.BackgroundSendDecision.ALLOW,
                SafetyNumberSendPolicy.evaluateBackgroundSend(false, false, false));
        assertEquals(SafetyNumberSendPolicy.BackgroundSendDecision.BLOCK_APP_LOCKED,
                SafetyNumberSendPolicy.evaluateBackgroundSend(true, false, false));
        assertEquals(SafetyNumberSendPolicy.BackgroundSendDecision.BLOCK_KEY_CHANGED,
                SafetyNumberSendPolicy.evaluateBackgroundSend(false, false, true));
        assertEquals(SafetyNumberSendPolicy.BackgroundSendDecision.BLOCK_KEY_CHANGED,
                SafetyNumberSendPolicy.evaluateBackgroundSend(true, false, true));
        assertEquals(SafetyNumberSendPolicy.BackgroundSendDecision.BLOCK_QR_MISMATCH,
                SafetyNumberSendPolicy.evaluateBackgroundSend(true, true, true));
        assertEquals(SafetyNumberSendPolicy.BackgroundSendDecision.BLOCK_QR_MISMATCH,
                SafetyNumberSendPolicy.evaluateBackgroundSend(false, true, false));
    }
}
