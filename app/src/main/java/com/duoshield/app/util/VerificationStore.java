package com.duoshield.app.util;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Durable record of manual safety-number (key fingerprint) verifications.
 *
 * <p>UX-1 fix: before this existed, a successful QR fingerprint match showed a one-shot
 * {@code AlertDialog}, cleared {@code safety_num_changed_<uid>}, and left no trace. Users
 * had no way to tell whether they had ever verified a contact, so the app's highest-trust
 * action produced nothing durable. This class persists the outcome so a "Verified" badge
 * can be surfaced on the fingerprint screen and contact detail screen.
 *
 * <p>Two values are stored per contact:
 * <ul>
 *   <li>{@code verified_at_<uid>} — epoch millis of the successful match.</li>
 *   <li>{@code verified_fp_<uid>} — the fingerprint hex that was verified, so a later
 *       identity-key change can be detected as invalidating that verification rather than
 *       silently leaving a stale "Verified" badge on a key nobody ever checked.</li>
 * </ul>
 *
 * <p>Stored in the {@code duoshield_prefs} file — the same file as
 * {@code safety_num_changed_<uid>} — so the "changed" flag and the "verified" record can be
 * written and cleared together and stay consistent with each other.
 *
 * <p>These are trust-state booleans and timestamps, not secrets: a fingerprint is the hash
 * of a <em>public</em> key and is designed to be read aloud or shown as a QR code, so
 * plain {@code SharedPreferences} is appropriate here and {@code SecurePrefs} is not needed.
 */
public final class VerificationStore {

    private static final String PREFS_NAME  = "duoshield_prefs";
    private static final String KEY_AT_PREFIX = "verified_at_";
    private static final String KEY_FP_PREFIX = "verified_fp_";
    /** Written by DuoShieldSignalStore when a partner's identity key changes. */
    private static final String KEY_CHANGED_PREFIX  = "safety_num_changed_";
    /** Written when a manual QR fingerprint scan explicitly fails to match (UX-2). */
    private static final String KEY_MISMATCH_PREFIX = "safety_num_mismatch_";

    /** Optional seam for plain-JVM unit tests; always null in production. */
    private static volatile SharedPreferences testPrefsOverride;

    private VerificationStore() {}

    static void setPrefsOverrideForUnitTests(SharedPreferences override) {
        testPrefsOverride = override;
    }

    static void clearPrefsOverrideForUnitTests() {
        testPrefsOverride = null;
    }

    private static SharedPreferences prefs(Context ctx) {
        SharedPreferences override = testPrefsOverride;
        if (override != null) return override;
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /**
     * Records a successful fingerprint match for {@code uid} and clears both the
     * safety-number-changed and QR-mismatch warnings in the same commit.
     *
     * @param fingerprintHex the full fingerprint hex that matched, or {@code null} if
     *                       unavailable (the verification is still recorded).
     */
    public static void markVerified(Context ctx, String uid, String fingerprintHex) {
        if ((ctx == null && testPrefsOverride == null) || uid == null) return;
        SharedPreferences.Editor e = prefs(ctx).edit()
                .putLong(KEY_AT_PREFIX + uid, System.currentTimeMillis())
                .remove(KEY_CHANGED_PREFIX + uid)
                .remove(KEY_MISMATCH_PREFIX + uid);
        if (fingerprintHex != null) {
            e.putString(KEY_FP_PREFIX + uid, fingerprintHex.toLowerCase(Locale.ROOT));
        }
        e.apply();
    }

    /**
     * Records a failed manual QR fingerprint verification (UX-2): voids any prior
     * verification for {@code uid} and persists both {@code safety_num_changed_<uid>}
     * and {@code safety_num_mismatch_<uid>} so the conversation displays a persistent,
     * dismiss-resistant warning banner until the user successfully re-verifies.
     */
    public static void markMismatch(Context ctx, String uid) {
        if ((ctx == null && testPrefsOverride == null) || uid == null) return;
        prefs(ctx).edit()
                .remove(KEY_AT_PREFIX + uid)
                .remove(KEY_FP_PREFIX + uid)
                .putBoolean(KEY_CHANGED_PREFIX + uid, true)
                .putBoolean(KEY_MISMATCH_PREFIX + uid, true)
                .apply();
    }

    /** @return true when the most recent QR fingerprint scan for {@code uid} failed to match. */
    public static boolean isMismatch(Context ctx, String uid) {
        if ((ctx == null && testPrefsOverride == null) || uid == null) return false;
        return prefs(ctx).getBoolean(KEY_MISMATCH_PREFIX + uid, false);
    }

    /**
     * @return true when {@code uid} has an unresolved key-change or QR-mismatch warning.
     */
    public static boolean isSafetyNumberChanged(Context ctx, String uid) {
        if ((ctx == null && testPrefsOverride == null) || uid == null) return false;
        SharedPreferences p = prefs(ctx);
        return p.getBoolean(KEY_CHANGED_PREFIX + uid, false)
                || p.getBoolean(KEY_MISMATCH_PREFIX + uid, false);
    }

    /**
     * Drops any verification record for {@code uid}. Called when the partner's identity key
     * changes: the key the user verified is no longer the key in use, so the badge must not
     * survive. Leaves {@code safety_num_changed_<uid>} alone — that flag is owned by
     * {@code DuoShieldSignalStore}, which sets it on the same event.
     */
    public static void clearVerification(Context ctx, String uid) {
        if ((ctx == null && testPrefsOverride == null) || uid == null) return;
        prefs(ctx).edit()
                .remove(KEY_AT_PREFIX + uid)
                .remove(KEY_FP_PREFIX + uid)
                .apply();
    }

    /**
     * Returns true when {@code prefKey} in {@code duoshield_prefs} represents a trust or
     * verification state change for {@code uid}, enabling live UI observers without
     * duplicating key prefix constants.
     */
    public static boolean isSafetyNumberKey(String prefKey, String uid) {
        if (prefKey == null || uid == null || uid.isEmpty()) return false;
        return prefKey.equals(KEY_CHANGED_PREFIX + uid)
                || prefKey.equals(KEY_MISMATCH_PREFIX + uid)
                || prefKey.equals(KEY_AT_PREFIX + uid)
                || prefKey.equals(KEY_FP_PREFIX + uid);
    }

    /**
     * Returns true when {@code prefKey} in {@code duoshield_prefs} represents a safety-number
     * trust or verification state change for any contact (used by {@code ConversationListActivity}
     * to refresh row warning badges in real time).
     */
    public static boolean isAnySafetyNumberKey(String prefKey) {
        if (prefKey == null || prefKey.isEmpty()) return false;
        return prefKey.startsWith(KEY_CHANGED_PREFIX)
                || prefKey.startsWith(KEY_MISMATCH_PREFIX)
                || prefKey.startsWith(KEY_AT_PREFIX)
                || prefKey.startsWith(KEY_FP_PREFIX);
    }

    /** @return true when this contact has a recorded successful fingerprint verification. */
    public static boolean isVerified(Context ctx, String uid) {
        return getVerifiedAt(ctx, uid) > 0L;
    }

    /** @return epoch millis of the verification, or {@code 0} if never verified. */
    public static long getVerifiedAt(Context ctx, String uid) {
        if ((ctx == null && testPrefsOverride == null) || uid == null) return 0L;
        return prefs(ctx).getLong(KEY_AT_PREFIX + uid, 0L);
    }

    /** @return the fingerprint hex that was verified, or {@code null}. */
    public static String getVerifiedFingerprint(Context ctx, String uid) {
        if ((ctx == null && testPrefsOverride == null) || uid == null) return null;
        return prefs(ctx).getString(KEY_FP_PREFIX + uid, null);
    }

    /**
     * True when a verification exists but the fingerprint now on file differs from the one
     * that was verified — i.e. the badge is stale and must not be shown as trusted.
     */
    public static boolean isStale(Context ctx, String uid, String currentFingerprintHex) {
        String verified = getVerifiedFingerprint(ctx, uid);
        if (verified == null || currentFingerprintHex == null) return false;
        return !verified.equalsIgnoreCase(currentFingerprintHex);
    }

    /**
     * Localised short date for display in the badge, e.g. "Verified on 16 Aug 2026".
     * Uses the device locale and format via {@link DateFormat} rather than a hardcoded
     * pattern so it reads correctly outside en-US.
     */
    public static String formatVerifiedOn(Context ctx, String uid) {
        long at = getVerifiedAt(ctx, uid);
        if (at <= 0L) return null;
        return DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(at));
    }
}
