package com.duoshield.app.security;

import android.app.Activity;
import android.content.Intent;

import com.duoshield.app.KeyFingerprintActivity;
import com.duoshield.app.util.VerificationStore;

/**
 * Shared pre-call Signal safety-number guardrail used across every outgoing call entry
 * point ({@code ChatMediaActivity}, {@code ContactDetailActivity}, {@code CallHistoryActivity}).
 *
 * <p>Prompts the user to verify the contact's safety number before placing a voice or video
 * call when the contact has an unresolved identity-key change or QR verification mismatch.
 */
public final class SafetyNumberCallGuard {

    private SafetyNumberCallGuard() {}

    /**
     * Runs {@code proceed} immediately if the contact has no unresolved safety-number
     * warning; otherwise shows a confirmation dialog offering "Verify now" or "Call anyway".
     */
    public static void guardOutgoingCall(Activity activity, String partnerUid, Runnable proceed) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || proceed == null) {
            return;
        }
        if (partnerUid == null || partnerUid.isEmpty()) {
            proceed.run();
            return;
        }
        SafetyNumberSendPolicy.Action action = SafetyNumberSendPolicy.evaluate(
                VerificationStore.isMismatch(activity, partnerUid),
                VerificationStore.isSafetyNumberChanged(activity, partnerUid),
                false);
        if (action == SafetyNumberSendPolicy.Action.ALLOW) {
            proceed.run();
            return;
        }

        boolean isMismatch = (action == SafetyNumberSendPolicy.Action.CONFIRM_MISMATCH);
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                .setTitle(isMismatch ? "Safety number mismatch" : "Safety number changed")
                .setMessage(isMismatch
                        ? "Your last QR verification with this contact failed to match. Verify their safety number before calling."
                        : "This contact\u2019s encryption key has changed. Verify their safety number before placing a call.")
                .setPositiveButton("Verify now", (d, w) -> activity.startActivity(
                        new Intent(activity, KeyFingerprintActivity.class)
                                .putExtra("partner_uid", partnerUid)
                                .putExtra("clear_safety_num_on_match", true)))
                .setNegativeButton("Call anyway", (d, w) -> proceed.run())
                .setNeutralButton("Cancel", null)
                .show();
    }
}
