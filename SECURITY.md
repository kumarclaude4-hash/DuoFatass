# Security Policy

## Trust Boundaries

DuoShield is designed so that compromising the backend servers, object storage, or Firestore database does not expose user communications:

| Component | Can See | Cannot See |
| :--- | :--- | :--- |
| **Android Client** | Decrypted messages, media, documents, and contacts (protected at rest by SQLCipher + PIN gate) | — |
| **Firestore** | Conversation membership, message timestamps, opaque ciphertext, static `"Encrypted message"` preview | Message text, reply previews, media keys, captions, document filenames/MIME types |
| **Cloudflare Worker / R2 / B2** | Opaque encrypted blobs (`.jpg`, `.mp4`, `.m4a`, `.3gp`, `.bin`) and per-object capability tokens | Decrypted photos, videos, voice notes, documents, or filenames |
| **Render Server (`server/`)** | User auth challenges, FCM push tokens, scoped token minting requests | Message plaintext, Signal session keys, media decryption keys |

## Automated Security Controls

- **Zero-Leak Release Logging:** `scripts/AndroidReleaseLogPrivacyPolicy.java` inspects every `Log.w`, `Log.e`, and `Log.wtf` call across the Android source tree in CI, failing the build on raw exception messages, stack traces, or tainted variables (errors must pass through `LogRedact.error(e)`).
- **Supply-Chain Integrity:** Vendored `libsignal-client` JAR SHA-256 pinning, Gradle wrapper checksum validation, and Gradle dependency verification metadata.
- **Secret Scanning:** Gitleaks runs in `.github/workflows/security-scan.yml`.
- **Duress & Wipe:** Entering the configured duress PIN triggers local SQLCipher database wipe, `MediaStore` exported-file cleanup (`MediaStoreWipeHelper`), and backend account lock (`AccountLockWorker`).

## Reporting a Vulnerability

Please **do not** open a public GitHub issue for security vulnerabilities. Report suspected security issues privately to the repository maintainers with reproduction steps and affected component(s) so a fix can be prepared and verified before public disclosure.
