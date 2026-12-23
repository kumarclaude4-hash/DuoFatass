# DuoShield — UX Review

Scope: user-experience review of the Android client, focused on the
security-adjacent flows where confusing UX directly causes security harm
(key loss, unverified contacts, silent failures). This is separate from the
security audit in the rest of `audit/`.

> Note: `FLAG_SECURE` (screenshot/recording blocking) is **intentionally
> disabled for testing** and is deliberately excluded from this review. Do not
> treat its absence as a defect.

---

## Summary

The app is mature and covers the hard flows most E2EE messengers skip: a
dedicated recovery-phrase screen with a save-confirmation gate, a key
fingerprint / safety-number verification screen with QR scanning, duress unlock
codes, and a PIN gate. All UX findings identified in this review (UX-1 through
UX-10) are now implemented in source.

Findings are grouped by severity for UX impact (not security severity).

---

## High impact

### UX-1 — Verification result is ephemeral (no persistent "Verified" state)  (FIXED)
- Status: **fixed** — `VerificationStore` persists `verified_at_<uid>` and
  `verified_fp_<uid>`. Durable verification badges are now surfaced in
  `KeyFingerprintActivity`, `ContactDetailActivity` (tappable status pill linking
  to `KeyFingerprintActivity`), and `ChatMediaActivity` (toolbar verified shield
  synchronized with `VerificationStore`).

### UX-2 — Trust-critical results delivered only as dialogs  (FIXED)
- Status: **fixed** — `VerificationStore.markMismatch()` voids prior
  verification and persists both `safety_num_changed_<uid>` and
  `safety_num_mismatch_<uid>` on a failed QR scan in `KeyFingerprintActivity`.
  `KeyFingerprintActivity` renders a persistent mismatch badge, and
  `ChatMediaActivity` renders a persistent, dismiss-resistant mismatch banner
  requiring explicit confirmation to temporarily hide (returning on `onResume()`
  until a successful QR verification clears it).

---

## Medium impact

### UX-3 — Seed-phrase screen is visually inconsistent with the app  (FIXED)
- Status: **fixed** — migrated `activity_seed_phrase_display.xml` to
  `@color/ds_*` tokens.

### UX-4 — Dead UI on the seed-phrase screen  (FIXED)
- Status: **fixed** — dead Copy button removed from
  `activity_seed_phrase_display.xml`; QR button spans full width.

### UX-5 — Emoji used as icons  (FIXED)
- Status: **fixed** — replaced remaining UI emoji icons (`⚠`/`⚠️`/`🔒`/`✓`)
  with tinted vector drawables (`ic_warning`, `ic_lock`, `ic_check`) across
  `SeedPhraseDisplayActivity`, `ChatMediaActivity`,
  `BackupStorageSettingsActivity`, `CallActivity`, and `KeyFingerprintActivity`.

### UX-6 — Setup failure recovery  (FIXED)
- Status: **fixed** — `MainActivity` and `SignInActivity` pass
  `SetupPinActivity.EXTRA_RESUMED_SETUP` when resuming from
  `pending_pin_setup_<uid>`, and `SetupPinActivity` displays an explicit
  "Resume account setup" heading and reassuring explanation that account keys
  are already saved.

---

## Low impact / polish

- **UX-7 (FIXED)** — Stale comment corrected.
- **UX-8 (FIXED)** — Monospace fingerprint `TextView`s in `KeyFingerprintActivity`
  set group-by-group spoken `contentDescription` strings.
- **UX-9 (FIXED)** — `SeedPhraseDisplayActivity.setStep()` calls
  `announceForAccessibility(label)`, and `tvStep` in
  `activity_seed_phrase_display.xml` and `activity_display_name.xml` sets
  `android:accessibilityLiveRegion="polite"`.
- **UX-10 (FIXED)** — Icon-only header and banner controls (`btnBack`,
  `btnVoiceCall`, `btnVideoCall`, `btnOverflow`, `btnDismissSafetyNumber` in
  `activity_chat_media.xml`, and `contactVerifiedBadge` in
  `activity_contact_detail.xml`) meet the `48dp` minimum touch target.
