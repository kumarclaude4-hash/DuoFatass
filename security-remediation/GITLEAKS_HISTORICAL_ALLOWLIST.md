# Gitleaks historical false-positive allowlist

**Scope:** Eight exact historical fingerprints reported by the scheduled full-history scan on 2026-12-14 (run [49390369309](https://github.com/kumarclaude4-hash/DuoFatass/actions/runs/49390369309)). The run scanned 1,777 commits. CodeQL and SBOM jobs passed; Gitleaks failed on these pre-existing historical matches.

These findings were reviewed against their source contexts. They are not credentials:

| Finding | Classification / reason |
|---|---|
| `server/lib/pseudonymizeInviteRedemptionUids.test.js`, 2026-11-07 | Synthetic PEM-shaped Firebase service-account fixture used only by a unit test. No live credential is present. |
| `worker/src/mediaMutationBudget.test.js`, 2026-11-07 (two historical commits) | Deterministic holder identifier passed by the test helper to the in-memory Durable Object budget test. It is not an auth token or provider secret. |
| `.github/workflows/ci.yml`, 2026-11-06 (two historical commits) | Android Virtual Device cache-key labels (API 30/API 35); these identify cache entries and grant no access. |
| `app/src/main/java/com/duoshield/app/security/PinKeyGate.java`, 2026-08-16 | Preference-key name for the wrapped database-key value; the value is a lookup label, not cryptographic key material. |
| `.github/workflows/ci.yml`, 2026-08-10 | Android Virtual Device cache-key label (API 30). |
| `app/src/main/java/com/duoshield/app/db/DatabaseKeyProvider.java`, 2026-07-16 | Preference-key name used to store the generated database cipher key; the literal itself is only a storage label. |

## Why the ignore is fingerprint-specific

The root `.gitleaksignore` lists only the exact commit/path/rule/line fingerprints from the scanner report. It does not ignore any directory, file, rule, or broad pattern. A new finding at another line or in another commit is not covered by these entries. The allowlist therefore preserves full-history secret scanning while documenting the precise historical fixtures and labels that were reviewed.

Do not add real credentials to this list. If any underlying value is later found to be a live credential, remove the corresponding ignore and rotate/revoke that credential immediately.
