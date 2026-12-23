# DuoShield

DuoShield (`com.duoshield.app`, v1.6) is a private, end-to-end encrypted Android messenger built around a single principle: **zero privacy trade-offs**. It focuses on doing five core things reliably — **1:1 & group chat, photos, videos, documents, and voice/video calls** — while keeping message content, media keys, captions, filenames, and conversation previews unreadable to any server or database.

## Core Capabilities

- **End-to-End Encrypted Messaging:** 1:1 chats use Signal Protocol (`libsignal-client 0.54.1`, X3DH + Double Ratchet + Sealed Sender); group chats use authenticated per-group symmetric keys. Messages are stored locally in an encrypted SQLCipher Room database with an automatic background retry outbox (`MessageOutboxWorker`).
- **Encrypted Photos, Videos & Swipeable Gallery:** Client-side AES-256-GCM encryption before upload (whole-blob for photos/documents, 1 MiB chunked v2 streaming for large videos), automatic EXIF orientation correction, and a unified swipeable full-screen gallery (`MediaGalleryActivity`) across single media messages and multi-item albums.
- **End-to-End Encrypted Documents:** Any file type is encrypted client-side into an opaque `.bin` object (`application/octet-stream`), with its filename, MIME type, and size sealed inside the Signal-encrypted envelope so storage and Firestore never see document metadata.
- **Voice & Video Calls:** WebRTC calls with TURN relay support, encrypted call signaling, in-call encrypted chat, single-notification foreground call service, and automatic Bluetooth earbud audio routing (`AudioRouteController`).
- **Zero Plaintext Metadata in Firestore:** Conversation list previews are rendered locally from encrypted SQLCipher storage (`"Encrypted message"` placeholder in Firestore); reply previews, media keys, and captions are never written in plaintext to Firestore.
- **Device & Duress Protection:** Primary PIN gate, duress PIN wipe/lock flow, `MediaStore` export tracking for clean wipes, and a compile-time AST privacy policy (`scripts/AndroidReleaseLogPrivacyPolicy.java`) blocking sensitive data from release logs.

## Repository Layout

| Path | Description |
| :--- | :--- |
| `app/` | Android Java/XML client (`minSdk 26`, `targetSdk 34`, `compileSdk 34`) |
| `server/` | Node.js auth, invite, push notification (FCM), and scoped media-token server (Render) |
| `worker/` | Cloudflare Worker tiered media storage proxy (R2 hot / B2 cold) + Durable Object rate limiters |
| `firestore.rules` | Firestore security rules and strict message schema allow-list |
| `firestore-tests/` | Firestore security rules and App Check test suite |
| `functions/` | Firebase Cloud Functions |
| `scripts/` | Build, SDK setup, libsignal stripping, and AST release-log privacy scanner |
| `docs/` | Technical architecture and setup/deployment documentation |

## Documentation

- **[Architecture & Cryptography](docs/ARCHITECTURE.md)** — 4-tier system design, E2EE message/media/document/call flows, and Android package map.
- **[Setup, Build & Deployment](docs/SETUP_AND_DEPLOY.md)** — Local environment setup, Android APK builds, Render server, Cloudflare Worker, Firestore rules, and CI pipeline.
- **[Security Policy](SECURITY.md)** — Trust boundaries, supply-chain controls, and vulnerability disclosure.
- **Component Guides:** [Server](server/README.md) · [Storage Worker](worker/README.md) · [Firestore Tests](firestore-tests/README.md) · [Cloud Functions](functions/README.md)

## Quick Start

```bash
# 1. Android debug build & unit tests (requires JDK 17 + Android SDK 34)
./gradlew testDebugUnitTest assembleDebug

# 2. Run AST release-log privacy check
java scripts/AndroidReleaseLogPrivacyPolicy.java app/src/main/java

# 3. Run Server tests (Node.js 20+)
cd server && npm ci && npm test

# 4. Run Cloudflare Worker tests (Node.js 20+)
cd worker && npm ci && npm test
```
