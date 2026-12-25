# Security Hardening & Poco C51 Performance Reference (PRs #331–#362)

This document summarizes the end-to-end security invariants, media transport architecture, and low-RAM / Poco C51 (`Helio G36` / Android 13 Go) performance budgets merged across PRs #331–#362.

## 1. Full-Stack Security Perimeter

| Tier | Primary Files | Enforced Invariants | Verification |
|---|---|---|---|
| **Android Manifest, Intents & FileProvider** (PR #360) | `AndroidManifest.xml`, `SecureShareHelper.java`, `AddContactActivity.java`, `AccountIdValidator.java`, `MessageAdapter.java`, `ChatExportHelper.java` | Only `SplashActivity` and `AddContactActivity` exported; `allowBackup="false"`, `usesCleartextTraffic="false"`; `SecureShareHelper` blocks `.apk`/`.apks`/`.xapk`/`.aab`/executable/active-web `ACTION_VIEW` launches despite `REQUEST_INSTALL_PACKAGES`; `AddContactActivity` redirects unauthenticated external launches to `SplashActivity` and enforces `(ACTION_VIEW, duoshield, add, /<canonicalId>)`; link previews allow `http`/`https` + `CATEGORY_BROWSABLE` only; share choosers attach `ClipData` + read-only grants. | `SecureShareHelperTest`, `AccountIdValidatorTest`, `SecurityFindingWiringTest`, `server/lib/securityRegression.test.js` |
| **Signal Trust & Safety-Number UX** (PRs #340, #344, #348–#351) | `ChatMediaActivity.java`, `ConversationListActivity.java`, `NotificationStyler.java`, `MessageReplyReceiver.java`, `CallActivity.java`, `IncomingCallActivity.java`, `InCallChatActivity.java`, `ForwardMessageHelper.java` | Live safety-number change badges/banners across chat, conversation list, incoming/outgoing/active calls, and in-call chat; inline notification reply suppressed when locked or unverified; outgoing sends, forwards, and calls guarded until re-verified. | Unit + Espresso suites |
| **Cipher Wire Bounds & Key Zeroization** (PRs #352–#356) | `SignalCipherHelper.java`, `SignalKeyManager.java`, `SealedSenderEnvelope.java`, `GroupCipherHelper.java`, `CallSignalingCrypto.java`, `InCallChatCrypto.java`, `BackupCrypto.java`, `BackupManager.java` | Strict wire-size caps (64 KiB SDP, 256 KiB messages, zip-bomb cap on backup decompression); strict 32-byte key & `sigType` checks; `finally`-block zeroization of plaintext, session/chat keys, backup keys, and private-key protobuf buffers; encrypted local post-wipe contact backup. | `SignalCipherHelperBoundsTest`, backup & crypto unit tests |
| **Cloudflare Worker R2/B2 Storage** (PRs #341, #357) | `worker/src/index.js` | Uploader ownership check on multipart abort; bounded/deduplicated part lists on completion; streaming part-size caps; single-pass XML entity unescaping (CodeQL #4). | `Server + Worker tests` CI job |
| **Render Node.js Server** (PR #358) | `server/index.js`, `server/lib/sealedRelay.js`, `server/lib/pure.js`, `server/lib/mintTokenRoute.js` | `/sealed-relay` binds media paths to the target `conversationId` (`isMediaPathForConversation`) and sets `Cache-Control: no-store`; POST routes parse via `pure.parseJsonObject()`; UID-taking routes enforce `validAdminUid()` path-traversal guards. | `server/lib/securityRegression.test.js` |
| **Firestore Security Rules** (PR #359) | `firestore.rules`, `firestore-tests/rules.test.js` | `chats/*/messages` binds optional `id`/`conversationId` and caps `path`/`thumb`/`caption`/`replyPreview`; `groups/*/messages` enforces field allow-list + size caps; `groups/*/keys` requires active membership on read and creator schema bounds on write; `calls/*/callerCandidates` and `calleeCandidates` are append-only (`allow update: if false;`) with schema/size caps. | `Test Firestore Rules and server transactions` (Firestore Emulator) |

## 2. Resumable Media Transport Pipeline (PRs #337–#347)

- **Background Uploads (`MediaUploadWorker`)**: Handles single images/videos, voice notes, documents, group media, and multi-item albums (1:1 and group) with automatic cold-start recovery from Room (`PendingMediaUpload`, Room schema v35). Large files upload via resumable 8 MiB multipart chunks through the Cloudflare Worker.
- **Resumable Downloads & Prefetching**: Large encrypted media downloads resume via HTTP `Range` requests; incoming recent photos and voice notes on unmetered Wi-Fi prefetch strictly into `B2StorageHelper`'s bounded in-memory `LruCache` (never plaintext on disk).

## 3. Poco C51 (`Helio G36` / Android 13 Go) Performance Budgets (PRs #361–#362)

Target hardware profile: MediaTek Helio G36 (`MT6765V/XB`, 8× in-order Cortex-A53), IMG PowerVR GE8320 GPU, 720×1600 60 Hz LCD, eMMC 5.1 storage, 4–6 GB RAM, Android 13 Go Edition.

| Subsystem | `DevicePerformanceTier.LOW` (Poco C51) | `MID` / `HIGH` | Where Configured |
|---|---|---|---|
| **SoC Detection** | Guaranteed via `isKnownLowTierSoc()` (`MT6765`/`Helio G36`) even if `/proc/cpuinfo` is masked | Out-of-order CPU + RAM thresholds | `DevicePerformanceTier.java` |
| **B2 In-Memory Media Cache** | `12 MB` (`3 MB` max entry) + `3 MB` thumb cache; trimmed on `onTrimMemory()` | `48–96 MB` + `8 MB` thumb cache | `B2StorageHelper.java`, `DuoShieldApp.java` |
| **Glide Cache & Decode** | `8 MB` bitmap pool, `6 MB` mem cache, `50 MB` disk, `RGB_565` + `AT_MOST` | `32 MB` pool, `16 MB` mem, `150 MB` disk, `ARGB_8888` | `DuoShieldGlideModule.java` |
| **Firestore Persistent Cache** | `32 MB` | `100 MB` | `DuoShieldApp.java` |
| **Deferred Cold-Start Work** | Post-first-frame `IdleHandler` dispatches `WorkManager` init & periodic schedules to `SharedExecutors.executeIo(...)` (zero main-thread eMMC stall) | Same | `DuoShieldApp.java` |
| **Chat & List Scroll Formatting** | `ThreadLocal` locale/timezone-keyed `SimpleDateFormat` + `Calendar` reuse (zero per-row ICU allocations) | Same | `TimeFormatter.java`, `DateHeaderHelper.java`, `MessageAdapter.java` |
| **RecyclerView Updates** | `setSupportsChangeAnimations(false)` across all 4 chat/conversation lists (no double-ViewHolder cross-fade on ticks/receipts) | Same | `ChatMediaActivity.java`, `GroupChatActivity.java`, `ConversationListActivity.java`, `InCallChatActivity.java` |
| **Wi-Fi Media Prefetch** | Max `2` recent incoming items per chat session | Max `6` items | `MediaPrefetchPolicy.java`, `DevicePerformanceTier.java` |
| **Outgoing Video Transcode** | `854px` (480p), `24 fps`, `2 Mbps` max bitrate | `1280px` (720p), `30 fps`, `6 Mbps` max bitrate | `VideoTranscoder.java` |
