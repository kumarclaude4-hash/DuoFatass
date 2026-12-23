# DuoShield Architecture

DuoShield uses a 4-tier architecture where all user content is encrypted and decrypted exclusively on the Android client. Backend components authenticate users, route ciphertext, enforce rate limits, and store opaque encrypted blobs.

## System Tiers

1. **Android Client (`app/`)**
   - Java/XML application (`com.duoshield.app`, `minSdk 26`, `targetSdk 34`, `compileSdk 34`).
   - Performs all Signal Protocol key management, AES-256-GCM media encryption/decryption, video transcoding, WebRTC media transport, and local encrypted SQLCipher storage.
2. **Auth, Push & Token Server (`server/`)**
   - Node.js Express service hosted on Render.
   - Handles identity proof-of-possession challenge/verification, Firebase custom token minting, invite redemption, FCM wake pushes, TURN credential issuance, duress account locking, and short-lived scoped media capability tokens (`PUT`/`GET`/`DELETE`).
3. **Tiered Media Storage Worker (`worker/`)**
   - Cloudflare Worker sitting in front of Cloudflare R2 (hot cache) and Backblaze B2 (cold object store).
   - Verifies per-object capability tokens minted by `server/`, validates strict object key regexes, serves HTTP `Range` requests for chunked video streaming, and enforces per-holder daily upload budgets via Durable Objects (`MAX_DAILY_MEDIA_UPLOADS_PER_HOLDER`, default `100`).
4. **Firebase Firestore & FCM (`firestore.rules`)**
   - Real-time message relay and signaling transport.
   - Enforces participant membership and a strict document field allow-list. Firestore never receives plaintext message text, plaintext `lastMessage` previews, plaintext `replyPreview` snippets, raw media keys, or document filenames.

## End-to-End Encryption Flows

### 1. Text Messages (1:1 & Group)
- **1:1 Chats:** Messages are encrypted with the vendored Signal library (`app/libs/libsignal-client-0.54.1-stripped.jar`) using X3DH + Double Ratchet. Ciphertext is written to `chats/{conversationId}/messages/{msgId}` and simultaneously persisted to the local SQLCipher Room database (`AppDatabase`).
- **Offline & Retry Reliability:** Both `ChatMediaActivity` and `MessageBuilder` (used by notification quick-reply via `MessageReplyReceiver.goAsync()`) enqueue outgoing ciphertext into `OutboxMessage` and schedule `MessageOutboxWorker`. Once Firestore accepts the write, the outbox entry is deleted and `chats/{conversationId}` metadata is updated with a static `"Encrypted message"` placeholder.
- **Local Conversation Previews:** `ConversationListActivity` reads the latest decrypted message per conversation from local `MessageDao.getLatestMessages(conversationId, 1)` rather than displaying a server-stored preview.

### 2. Photos, Videos & Albums
- **Encryption:** Every photo and video is encrypted client-side with a fresh 256-bit AES-GCM key (`B2StorageHelper`).
  - Photos are EXIF-orientation corrected and compressed in `ChatMediaActivity.compressImage()`, then uploaded as whole-blob encrypted `.jpg` objects.
  - Large videos are transcoded (`VideoTranscoder`, with temporary cache files cleaned in `finally`) and encrypted in 1 MiB chunks (`chunked = true`), allowing ExoPlayer (`Media3`) to stream and seek immediately via `ChunkedMediaDataSource` without writing full plaintext to disk.
- **Key & Caption Sealing:** The AES media key and optional caption are serialized into `SealedMediaEnvelope` and Signal-encrypted into the Firestore message's `text` field.
- **Swipeable Gallery (`MediaGalleryActivity`):** Tapping any photo, video, or album grid item opens a unified horizontal `RecyclerView` + `PagerSnapHelper` gallery covering all photos and videos in the conversation (including album items beyond the 4th grid slot). Gallery sessions are held strictly in process memory (`MediaGalleryItem.Store`) referenced by a UUID token so decrypted media keys never cross Binder IPC. Only one `ExoPlayer` instance runs at a time, and decrypted scratch files (`vid_view_*.mp4`) are deleted immediately on page swipe and activity teardown.
- **Lifecycle & Cleanup:** `B2CleanupWorker` schedules encrypted object deletion 24 hours after upload. If a cached Worker read token expires (`HTTP 401`) during chunked streaming, `B2StorageHelper` evicts the token and automatically mints a fresh one on retry.

### 3. End-to-End Encrypted Documents
- **Upload:** Users pick any document via Android's Storage Access Framework (`ActivityResultContracts.OpenDocument`). `ChatMediaActivity.uploadDocument()` streams the file through AES-256-GCM encryption into a temporary file, uploads it as `media/{conversationId}/{uuid}.bin` (`application/octet-stream`), and seals `displayName|mimeType|formattedSize` alongside the AES key inside `SealedMediaEnvelope`.
- **Backend Validation:** Both `server/index.js` (`MEDIA_KEY_FORMAT`) and `worker/src/index.js` (`KEY_FORMAT`) allow `.jpg`, `.mp4`, `.m4a`, `.3gp`, and `.bin` under `media/` and `voice/`.
- **Receiving & Opening:** `MessageAdapter` renders `"file"`/`"document"` bubbles with the decrypted filename, file size, and an **Open** button. Tapping **Open** invokes `SecureShareHelper.openDocument()`, which downloads and decrypts the `.bin` object into `SharedCacheDir.media()` and hands a `FileProvider` URI to Android's `ACTION_VIEW` chooser (falling back to `ACTION_SEND` if no viewer is installed).

### 4. Voice & Video Calls
- **Signaling & Media:** Call offers, answers, and ICE candidates travel over Firestore `calls/{callId}` encrypted via `CallSignalingCrypto`, with WebRTC peer media encrypted via DTLS-SRTP.
- **Audio Routing (`AudioRouteController`):** Automatically prioritizes connected Bluetooth headsets/earbuds as the default audio output, with clean switching between Bluetooth, speaker, and earpiece.
- **Call Lifecycle & Notifications:** Managed by `CallForegroundService`, `CallManager`, `CallSession`, and `IncomingCallWatcher` with call-ID deduplication to prevent duplicate incoming-call notifications or ghost calls after hang-up.

## Android Package Map

| Package | Responsibility |
| :--- | :--- |
| `com.duoshield.app` | Core activities (`ChatMediaActivity`, `ConversationListActivity`, `GroupChatActivity`, `MediaGalleryActivity`, `FullScreenImageActivity`, `MediaViewerActivity`, `LockScreenActivity`) |
| `com.duoshield.app.call` | WebRTC call engine, foreground service, `AudioRouteController`, call signaling crypto, in-call chat |
| `com.duoshield.app.crypto` | `SealedMediaEnvelope`, `SealedSenderEnvelope`, `GroupCipherHelper`, `BackupCryptoHelper`, `SeedPhraseHelper`, Signal store & session management (`crypto.signal`) |
| `com.duoshield.app.db` | SQLCipher `AppDatabase`, DAOs (`MessageDao`, `OutboxDao`, `ContactDao`, `GroupDao`, `SignalSessionDao`, `CallHistoryDao`), cleanup workers |
| `com.duoshield.app.notifications` | FCM service (`DuoShieldMessagingService`), quick-reply (`MessageReplyReceiver`), notification styling |
| `com.duoshield.app.security` | PIN/duress key gate (`PinKeyGate`, `DuressManager`, `AccountLockWorker`, `SessionKeyHolder`) |
| `com.duoshield.app.ui` | Adapters (`MessageAdapter`, `ConversationAdapter`, `MediaGalleryItem`), settings screens, custom views |
| `com.duoshield.app.util` | `B2StorageHelper`, `ChunkedMediaDataSource`, `MessageBuilder`, `MessageOutboxWorker`, `ForwardMessageHelper`, `SecureShareHelper`, `ConversationMetaUpdater`, `LogRedact`, `MediaStoreWipeHelper` |
