# Setup, Build & Deployment

## Prerequisites

- **Android Client:** JDK 17, Android SDK Platform 34 (`compileSdk 34`, `targetSdk 34`, `minSdk 26`).
- **Server & Worker:** Node.js 20+, npm, and Wrangler CLI (`npx wrangler`) for Cloudflare Worker deployment.
- **Firebase:** Firebase CLI (`firebase-tools`) for deploying `firestore.rules` and `firestore.indexes.json`.

## 1. Android Client

1. Copy `local.properties.template` to `local.properties` and set your Android SDK path and backend endpoints (`PUSH_SERVER_URL`, `MEDIA_WORKER_URL`).
2. Copy `app/google-services.json.template` to `app/google-services.json` and populate your Firebase project (`duoshield-8caf1`) configuration.
3. Build and test:

```bash
# Run JVM + Robolectric unit tests
./gradlew testDebugUnitTest

# Run Android Lint
./gradlew lintDebug

# Build debug APK
./gradlew assembleDebug

# Build ABI-split release APKs (requires release keystore config)
./build-release.sh
```

> **Dependency Verification:** Gradle dependency checksums are locked in `gradle/verification-metadata.xml`, and `app/libs/libsignal-client-0.54.1-stripped.jar` is verified against `app/libs/libsignal-client-0.54.1-stripped.jar.sha256` in CI.

## 2. Auth & Push Server (`server/`)

```bash
cd server
npm ci
npm test      # Runs syntax checks and unit test suite
npm start     # Starts Express server locally
```

Deploy `server/` to Render (or any Node.js 20 host) with the required Firebase Admin credentials, media token signing secret, TURN credentials, and admin lockout secret configured in the host environment.

## 3. Cloudflare Storage Worker (`worker/`)

```bash
cd worker
npm ci
npm test      # Runs Worker + Durable Object unit tests
```

Configure secrets once with Wrangler (`worker/.dev.vars.template` lists all required keys):

```bash
npx wrangler secret put MEDIA_TOKEN_SECRET
npx wrangler secret put B2_APPLICATION_KEY_ID
npx wrangler secret put B2_APPLICATION_KEY
npx wrangler secret put ADMIN_LOCKOUT_SECRET
```

Deploy to Cloudflare:

```bash
npx wrangler deploy
```

> **Daily Media Upload Cap:** `MAX_DAILY_MEDIA_UPLOADS_PER_HOLDER` defaults to `100` uploads per user per UTC day in `worker/src/index.js` and can be overridden via Worker environment variables in `worker/wrangler.jsonc`.

## 4. Firestore Rules & Indexes

```bash
# Run Firestore rules tests
cd firestore-tests && npm ci && npm test

# Deploy rules and indexes
firebase deploy --only firestore:rules,firestore:indexes
```

## 5. CI/CD Pipeline (`.github/workflows/ci.yml`)

Every push and pull request runs 10 automated jobs:

1. **Server + Worker tests** — Node.js 20 syntax checks, unit tests, and Wrangler dry-run bundle validation.
2. **Verify vendored libsignal JAR (SC-01)** — SHA-256 verification of `libsignal-client-0.54.1-stripped.jar`.
3. **Validate Gradle wrapper JAR (SC-07)** — Official Gradle wrapper checksum verification.
4. **Android release-log privacy (AST)** — Runs `scripts/AndroidReleaseLogPrivacyPolicy.java` over all `app/src/main/java` files to block raw sensitive interpolation or stack traces in `Log.w`/`Log.e`/`Log.wtf`.
5. **Lint** — Android Lint with elevated security error checks (`app/lint.xml`).
6. **Unit tests** — `./gradlew testDebugUnitTest` using cached Robolectric SDK JARs and Google's Maven Central mirror.
7. **Build debug APK** — Verifies full debug assembly.
8. **Minified release R8 build** — Verifies ProGuard/R8 shrinking and obfuscation.
9. **Instrumented tests (Espresso)** — Runs device PIN gate instrumented tests on an Android emulator.
10. **Predictive-back dispatch (API 35)** — Verifies predictive back navigation behavior on API 35.
