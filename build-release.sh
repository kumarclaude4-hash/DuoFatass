#!/bin/bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

echo "=== DuoShield Signed Release Build ==="

# Write google-services.json safely via Python (avoids shell escaping issues)
python3 -c "import os; open('app/google-services.json','w').write(os.environ['GOOGLE_SERVICES_JSON'])"
echo "google-services.json OK"

# S08-C1: Do NOT write service-account.json into app/src/main/assets. The FCM
# Admin private key must never be packaged into the APK — anyone can unzip a
# released build and extract assets, giving them full push/admin authority.
# FCM sends are performed server-side (server/index.js + the notifyOnMessage
# Cloud Function), which is the only component that holds
# GOOGLE_APPLICATION_CREDENTIALS_JSON. The Android client only writes to
# Firestore and lets the server deliver the push; it never reads
# service-account.json (see ChatMediaActivity.notifyPartner).
#
# Guard: fail the build if the file was reintroduced by any other path.
if [ -f app/src/main/assets/service-account.json ]; then
  echo "❌ app/src/main/assets/service-account.json exists — admin credentials must never be packaged into the APK (S08-C1)." >&2
  exit 1
fi
echo "no admin service-account.json packaged (S08-C1) OK"

# Decode keystore into app/duoshield-release.keystore (read by app/build.gradle via env vars,
# avoiding passing secrets on the Gradle CLI) and always delete it on exit.
trap 'rm -f app/duoshield-release.keystore' EXIT
umask 077
python3 -c "import os,base64; open('app/duoshield-release.keystore','wb').write(base64.b64decode(os.environ['KEYSTORE_BASE64']))"
echo "Keystore decoded OK"

# Build signed release APKs (app/build.gradle reads KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD from env)
ANDROID_HOME="${ANDROID_HOME:-/home/runner/android-sdk}" ./gradlew :app:assembleRelease --no-daemon 2>&1

echo ""
echo "✅ Signed APKs ready in: app/build/outputs/apk/release/"
ls -lh app/build/outputs/apk/release/*.apk 2>/dev/null || true
