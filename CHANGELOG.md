# Changelog

All notable changes to DuoShield are documented here.  
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

---

## [Unreleased]

## [1.7.2] - 2026-12-26

### Fixed (Room v30 → v35 Upgrade Migration)
- **Fixed Room `validateMigration()` crash when upgrading from v1.6 (`version = 30`) to v1.7+ (`version = 35`)**: rebuilt `messages` in `MIGRATION_30_31` when `caption` is nullable (as created by fresh v1.6 installs) to match `@NonNull caption TEXT NOT NULL DEFAULT ''`, declared `indices = {@Index(value = "nextAttemptAt")}` on `PendingMediaUpload` to match `MIGRATION_30_31`'s index, and added a full real-v30-to-v35 SQLCipher upgrade test on the CI Android Emulator.

## [1.7.1] - 2026-12-26

### Fixed (Upgrade Startup Crash)
- **Seamless in-place rekeying of legacy v1.6 SQLCipher databases (`AppDatabase`)**: v1.6 zeroed the passphrase array before `SupportFactory` opened SQLCipher, leaving existing installs encrypted with all-zero bytes; when v1.7 stopped premature zeroing, upgrading over v1.6 failed to open the existing database and crashed on launch. `AppDatabase.getInstance()` now detects legacy zero-key databases, atomically rekeys them in-place to the real Keystore-backed passphrase with zero data loss, and is verified on the Android Emulator via `AppLaunchAndDbUpgradeInstrumentedTest`.

## [1.7] - 2026-12-25

### Fixed (Delivery & Read Ticks)
- **Monotonic delivery & read ticks + zero-flicker partial rebinds** (PRs #364–#365): added `MessageStatusPolicy` across `MessageAdapter`, `MessageDao.advanceStatus()`, `ChatMediaActivity` (including overlapping Firestore `ADDED` snapshots), and `firestore.rules` so delayed snapshots or `markDeliveredByIds()` can never downgrade `read` → `delivered`/`sent` or `delivered` → `sent`; guarded `last_read_<partnerUid>` cutoffs so `pending`/`uploading`/`failed` rows never falsely show read ticks; persisted `delivered` ticks monotonically to Room; rendered `ic_timer` (0.75 alpha) for `pending` messages; switched `MessageAdapter.batchUpdateStatus()` to `PAYLOAD_STATUS` partial rebinds; and added on-emulator `DeliveryTicksInstrumentedTest`.

### Security
- **Android Manifest, Intent, and FileProvider hardening** (PR #360): `SecureShareHelper.openDocument()` now blocks Android installers (`.apk`, `.apks`, `.xapk`, `.apkm`, `.aab`, `application/vnd.android.package-archive`), executables, scripts, and active web content (`.html`, `.svg`, `.js`) from launching via `ACTION_VIEW` so chat documents cannot bypass `AppUpdateHelper` verification; share choosers attach `ClipData.newRawUri` + `FLAG_GRANT_READ_URI_PERMISSION`; `AddContactActivity` gates unauthenticated external deep-link launches, enforces strict `(ACTION_VIEW, duoshield, add, /<canonicalId>)` validation, and canonicalizes QR payloads; `MessageAdapter` restricts link-preview `ACTION_VIEW` launches to `http`/`https` + `CATEGORY_BROWSABLE`.
- **Firestore Rules schema, membership, and append-only bounds** (PR #359): bound optional `id`/`conversationId` and capped `path`/`thumb`/`caption`/`replyPreview` on 1:1 and group messages; added explicit field allow-list on `groups/*/messages`; required active membership on `groups/*/keys` reads and creator-only schema bounds on writes; locked `calls/*/callerCandidates` and `calleeCandidates` to append-only with schema/size caps + emulator tests.
- **Render server route hardening** (PR #358): bound `/sealed-relay` media paths to the target conversation (`isMediaPathForConversation`) with `Cache-Control: no-store`, enforced strict JSON object parsing (`pure.parseJsonObject`) across POST routes, and extended `validAdminUid()` path-traversal guards across UID-taking routes.
- **Cloudflare Worker multipart storage hardening** (PR #357): enforced uploader ownership on multipart abort, bounded/deduplicated part lists on completion, and enforced streaming part-size caps.
- **Cipher wire-bounds and key/plaintext zeroization** (PRs #354–#356): enforced wire-size caps and `finally`-block buffer zeroization across `CallSignalingCrypto`, `InCallChatCrypto`, `SealedSenderEnvelope`, `GroupCipherHelper`, `SignalCipherHelper`, and `SignalKeyManager` (all 5 private-key deserializers), plus debug UID redaction.
- **Backup crypto & encrypted local contact backup** (PRs #352–#353): hardened backup decompression zip-bomb limits and strict HMAC verification, preserved rich-media metadata on restore, encrypted post-wipe local contact backups, and zeroed backup key buffers in `finally`.
- **Signal safety-number verification perimeter** (PRs #340, #344, #348–#351): surfaced live safety-number change alerts across chat, conversation list, outgoing/incoming/active calls, and in-call chat; suppressed inline notification replies when locked or unverified; guarded outgoing sends, forwards, and calls on unverified identity changes.
- **Full audit wave P0–P3 fixes** (PRs #331–#336): resolved SQLCipher/Room P0s, `MEDIA_TOKEN_SECRET` startup ordering, B2 XML entity unescaping (CodeQL #4, PR #341), and added cross-tier security regression tests.

### Performance (Poco C51 / Helio G36 / Android Go)
- **Guaranteed `LOW`-tier SoC detection & RAM trimming** (PR #361): matched Poco C51 (`MT6765V/XB` / `Helio G36`) and sibling all-A53 Helio SoCs in `DevicePerformanceTier.isKnownLowTierSoc()`; scaled `B2StorageHelper` caches to 12 MB (`MEDIA_CACHE`) / 3 MB (`THUMB_CACHE`) on `LOW` tier and wired `B2StorageHelper.trimMemory(level)` into `DuoShieldApp.onTrimMemory()`.
- **Cold-start & scroll-jank elimination** (PR #361): moved post-first-frame WorkManager initialization and periodic worker scheduling off the main thread onto `SharedExecutors.executeIo(...)`; replaced per-row `SimpleDateFormat` and `Calendar.getInstance()` allocations in `MessageAdapter`, `TimeFormatter`, and `DateHeaderHelper` with `ThreadLocal` locale/timezone-aware scratch caches; capped `LOW`-tier Wi-Fi media prefetch to 2 items per chat session.
- **Fast `LOW`-tier video transcoding & zero-crossfade RecyclerView updates** (PR #362): scaled `VideoTranscoder` on `LOW` tier (or thermally throttled `MID`) to 480p (`854px`), 24 fps, and 2 Mbps max bitrate; disabled `SimpleItemAnimator.setSupportsChangeAnimations(false)` across `ChatMediaActivity`, `GroupChatActivity`, `ConversationListActivity`, and `InCallChatActivity`.

### Added (Media Pipeline)
- **Resumable WorkManager media pipeline** (PRs #337–#339, #342–#343, #345–#347): migrated single-file, voice-note, document, group, and multi-item album uploads to `MediaUploadWorker` with 8 MiB multipart uploads, resumable HTTP Range streaming downloads, Wi-Fi-only in-memory encrypted prefetching, and cold-start recovery (-646 LOC legacy foreground paths removed).

### Earlier Unreleased Changes
- **Invite redemption account linkage is now pseudonymized** (S05-H2, PR #255): new invite records persist a short keyed UID tag rather than the raw seed-derived UID; the admin list masks legacy values and the UI displays only the tag. A dry-run-first migration script is available for authorized staging cleanup.
- **Call screens were outside the app lock** (`S11-M1`): the lock timer ran for the whole call and returning to a minimised call was never lock-checked. The call screens now count as foreground activities (without overwriting a pending background timestamp), the call screen checks the lock on *return* (never on first start) and raises the lock over the call, and a successful unlock returns to the call
- **App-lock bypass on Android 13+** — `LockScreenActivity` blocked the back button by overriding `onBackPressed()`, which predictive back (`enableOnBackInvokedCallback="true"`) bypasses. Back could finish the lock screen without unlocking, and because `BaseActivity.lockScreenActive` stayed `true` the lock was never re-shown. The same bypass affected the device-PIN gate, PIN setup, forced PIN/duress rotation screens, permissions onboarding and the offline screen. All seven now use `BackPressGuard` (an `OnBackPressedCallback`); a regression test fails if an `onBackPressed()` override is reintroduced. Tracked as `S11-H1`

### Added
- **A call now outlives its screen.** New process-wide `CallSession` owns the call (history row, audio focus, headset and notification-action receivers, teardown); `CallActivity` is a UI that attaches, detaches and adopts. Closing the PiP window with the X, the system reclaiming the screen, or a night-mode change no longer hangs up a connected call; the next screen (notification, PiP, return bar) adopts it
- **"Tap to return to call" bar** on every in-app screen while a call is live (content is pushed down, not covered; image/media viewers opt out). `docs/CALL_MINIMIZE_PIP.md`
- Picture-in-Picture from the **in-call chat** screen (Home on a video call shows the partner's video); shared `CallPip` params for both call screens
- Picture-in-Picture for video calls — back / Home / Recents shrinks the call to a floating window showing the remote video, with Mute and End actions; tapping the window expands it back to the full call screen. Android 12+ uses `setAutoEnterEnabled`; Android 8–11 enters PiP from `onUserLeaveHint()`. See `docs/CALL_MINIMIZE_PIP.md`
- PiP window with no remote video shows a compact avatar and the partner's name; PiP shrink animation uses a source-rect hint
- `CallBackPolicy` + `CallBackPolicyTest`: the back/auto-PiP decision is pure, unit-tested logic, with structural guards that back can never reach `hangup()`

### Fixed
- Swiping away / system-destroying the call screen, or a dark-mode change mid-call, used to hang up the call (connected calls now survive)
- Notification Mute/End and headset re-routing now work when no call screen exists
- Pressing back (system button, gesture, or the on-screen arrow) on the call screen ended the call. Back now minimises the call and keeps it running; only the End button (or the End action in the notification / PiP window) hangs up
- Proximity wake lock stayed held while a voice call was in the background, which could blank the screen in other apps; it is now released on minimise/Home and re-acquired on return
- Tapping the ongoing-call notification now sets `FLAG_ACTIVITY_NEW_TASK` so the call reliably returns to the front from the background

### Changed
- **Chunked encrypted-video playback now fits the Worker per-holder request budget more cleanly** (PR #256): valid syntactically safe single-range GETs cost half a request unit in the same shared minute bucket; ordinary requests still cost one full unit, and the global daily request/mutation guards continue to count/enforce actual requests and mutations.
- `CallActivity` now runs in its own task (`taskAffinity`, launched with `FLAG_ACTIVITY_NEW_TASK`): back on a voice call returns to the screen you came from while the call keeps running, and the call has its own Recents card
- `CallActivity` ends the call through a single `endCall()` path (End button, notification End, PiP End)
- `CallActivity` back handling uses `OnBackPressedCallback` — the manifest opts in to predictive back (`enableOnBackInvokedCallback`), which bypasses `Activity.onBackPressed()` on Android 13+
- `CallActivity` manifest entry declares `supportsPictureInPicture`, `resizeableActivity` and `configChanges` (so PiP resizing does not recreate the activity and its WebRTC renderers)

---

## [1.4.0] — 2026-07-29

### Added
- PQXDH hardening — corrupt-Kyber guard in `SessionBuilder.process()`; `ensureKyberKeyExists()` auto-upgrades legacy accounts to post-quantum keys on first launch
- Large-video streaming upload — files >50 MB stream-encrypt to disk instead of loading into memory; eliminates OOM on large video shares
- Forwarded message flag — `Message.forwarded` Room column (v21); `ForwardMessageHelper` sets the flag without adding a text prefix; forwarded badge rendered in `MessageAdapter`
- In-call text chat (`InCallChatActivity`) — real-time encrypted messaging during a voice/video call
- Cloudflare Worker tiered storage — R2 hot (30-day) → B2 cold (permanent); all media routes through the Worker when `WORKER_URL` is set; no SigV4 signing on device
- Shimmer skeleton loading in conversation list while Firestore data loads
- B2 media request deduplication — concurrent callers waiting on the same path share a single network fetch
- Avatar full-screen viewer (`FullScreenImageActivity`) with local disk cache to skip redundant B2 round-trips
- 500 MB multi-select media picker cap

### Fixed
- Group message delivery ACK — `acknowledgeDelivery()` now routes to `groups/{id}/messages` for `new_group_message` type instead of always writing to `chats/`; group delivered ticks now appear correctly for the sender
- WebRTC one-way audio — `onAddTrack` now explicitly enables the remote `AudioTrack` (some libwebrtc builds deliver it disabled)
- WebRTC 20-second call setup lag — TURN credentials are pre-fetched before `startCall()`; hard 3-second timeout prevents indefinite wait on slow SIM wake
- Video call blank PiP — `prepareEgl()` + `initVideoRenderers()` now run before `startCall()`/`acceptCall()`; renderer was uninitialised on add-sink
- WebRTC AEC/NS/AGC audio constraints now correctly applied to the local audio track
- ICE restart triggered automatically on `DISCONNECTED` → re-establishes calls after WiFi/LTE handover
- Remote `ENDED` call state leaks — `CallManager.release()` now called on `onSignalingChange(CLOSED)` to free native resources
- Audio focus acquired before call start; released after hang-up
- In-call chat Firestore rule — `calls/{callId}/chat` subcollection was missing a security rule (PERMISSION_DENIED); rule added gating on `callerId`/`calleeId` from the parent call doc
- B2 null-stream crash guards — `loadMedia()` null-checks `b2Path` before spawning a thread; `readBytes()` throws `IOException` on a null `InputStream`; async callbacks in viewers check `isDestroyed()`/`isFinishing()` before Glide/ExoPlayer calls
- Camera `TakePicture` contract updated to `ActivityResultContracts.TakePicture` (returns boolean)

### Changed
- Room database migrated to version 21 (`forwarded` column on `messages` table)
- `MessageBuilder` updated with 8-argument overloads for the forwarded-flag parameter

---

## [1.3.0] — 2026-07-14

### Added
- Swipe-to-archive conversations with undo Snackbar
- Animated typing indicator in conversation list rows
- Haptic feedback on message send
- Waveform scrubbing for voice messages (swipe-to-seek)
- Voice message waveform renders in lavender palette (`#9A81FF` played / `#3A3548` unplayed)
- Avatar tap opens full-screen image viewer (`FullScreenImageActivity`)
- Profile photo cached locally to avoid redundant B2 round-trips
- B2 media request deduplication — N callers waiting on the same path share a single network request
- Search executor reuse with Future cancellation to debounce rapid typing
- Bubble fade-in animation cached (one XML parse per session, not per message)
- Voice note temp-file cleanup on new playback and in `onDestroy`

### Fixed
- Black screen when viewing encrypted `b2:` avatar paths in full-screen viewer
- Waveform poll interval 200 ms → 50 ms (eliminates visible stutter)
- Missing `DiffUtil` import in `CreateGroupActivity`

### Changed
- UI accent colour promoted to vivid lavender `#9A81FF`; backgrounds shifted to blue-tinted darks (`#191620`, `#24202E`)
- Signed release build workflow consolidated and simplified

---

## [1.2.0] — 2026-07-12

### Added
- Per-conversation disappearing messages (timer button in chat header)
- Message action sheet (reactions, forward, edit, star, pin, delete locally, delete for everyone)
- Safety number verification banner on identity key change
- Delivery and read receipts via FCM data messages
- Conversation archiving (hidden from list, retrievable)
- Self-destruct sweep via scheduled Cloud Function (purges Firestore + B2 media)
- Settings split into four sub-screens (Account, Privacy, Notifications, Appearance)
- Secondary unlock code two-state UI with guard preventing accidental clear before removal

### Fixed
- Cold-start auto sign-out bypass via force-quit (removed `coldStart` guard from `shouldAutoSignOut`)
- BaseActivity sign-out path no longer calls `onAppForegrounded()` on Firebase-null state
- Send button double-tap guard (`setEnabled(false)` at send start, re-enabled in all three outcome paths)
- Background-thread `Toast` calls in helpers replaced with `Handler(Looper.getMainLooper()).post()`
- Contact backup not called on restore — fixed by wiring `restoreIfNeeded()` in `ConversationListActivity.onCreate()`

### Changed
- `SupabaseStorageHelper` fully retired; all media routed through `B2StorageHelper`
- `VoiceNoteHelper.uploadVoiceNote()` now throws `UnsupportedOperationException` to surface accidental misuse

---

## [1.1.0] — 2026-07-10

### Added
- Group chat — AES-256-GCM shared group key distributed via Signal encryption
- `CreateGroupActivity`, `GroupChatActivity` with DiffUtil-backed adapters
- Room DB v12 — `contacts`, `groups`, `group_members` tables
- `AddContactActivity` with QR gallery scan, deep-link (`duoshield://add/`), clipboard paste, and share sheet
- Backblaze B2 storage — SigV4 signed PUT / DELETE / GET with AES-256-GCM encryption
- PBKDF2-protected encrypted account backup with seed-phrase restore
- Scheduled pre-key rotation via `SignalPreKeyRefresher` (threshold 10, batch 25)
- Daily signed pre-key rotation via WorkManager with grace-period fallback

### Fixed
- Signal pre-key IDs tracked via `signal_prekey_next_id` in `SecurePrefs` to prevent reuse
- `registerIdentity()` called inside `onSuccess` lambda to guarantee UID is available
- `SplashActivity` uses `addAuthStateListener` instead of `getCurrentUser()` to fix cold-start false logout

### Changed
- All encryption migrated from `CryptoHelper`/`ECDH` to `SignalCipherHelper` (libsignal-android 0.54.1)
- `sigType` column added to `messages` table (0 = legacy, 1 = WHISPER, 3 = PREKEY)
- `MODIFIED` Firestore event handler decrypts edited partner messages and persists to Room

---

## [1.0.0] — 2026-07-08

### Added
- Initial release — one-to-one Signal Protocol encrypted messaging
- Custom-token Firebase Auth with seed-phrase-derived UID (HKDF-SHA256)
- SQLCipher-encrypted Room database
- FCM push notifications via Node.js relay server
- OneSignal 5.x coexistence with `FCMBroadcastReceiver`
- App lock with biometric / PIN and configurable auto-lock timeout
- `FirebaseCostGuard` singleton — rate-limits and deduplicates all Firestore listeners
- Firestore security rules with emulator-based test suite
- Signed release APK CI pipeline with ABI splits (arm64-v8a / armeabi-v7a)
