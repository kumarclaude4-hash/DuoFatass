"use strict";

const fs = require("node:fs");
const path = require("node:path");
const SERVER_SOURCE = fs.readFileSync(path.join(__dirname, "..", "index.js"), "utf8");

const test = require("node:test");
const assert = require("node:assert/strict");

const source = fs.readFileSync(path.join(__dirname, "..", "index.js"), "utf8");

test("every Firebase ID-token verification rejects revoked tokens", () => {
  const allCalls = [...source.matchAll(/verifyIdToken\s*\(/g)];
  const checkedCalls = [...source.matchAll(/verifyIdToken\s*\(\s*[^,]+,\s*true\s*\)/g)];
  assert.ok(allCalls.length > 0, "expected at least one verifyIdToken call site");
  assert.equal(checkedCalls.length, allCalls.length,
    "every verifyIdToken call must pass checkRevoked=true");
});

test("public liveness routes do not expose push delivery counters", () => {
  const statusStart = source.indexOf('if (parsedUrl === "/status")');
  const statusEnd = source.indexOf("// ── GET / —", statusStart);
  assert.ok(statusStart >= 0 && statusEnd > statusStart, "could not locate /status handler");
  const statusHandler = source.slice(statusStart, statusEnd);
  assert.match(statusHandler, /status:\s*"running"/);
  assert.doesNotMatch(statusHandler, /delivered|groupDelivered|skippedMissingToken|skippedOld|failed|uptime|startedAt/i);

  const rootStart = source.indexOf("// ── GET / — static service liveness page");
  const rootEnd = source.indexOf("// ── /linkPreviewImage", rootStart);
  assert.ok(rootStart >= 0 && rootEnd > rootStart, "could not locate root handler");
  const rootHandler = source.slice(rootStart, rootEnd);
  assert.doesNotMatch(rootHandler, /stats\.|delivered|groupDelivered|skippedMissingToken|skippedOld|failed|uptime|startedAt/i);
});
test("Signal pre-key append persists and advances a server-owned high-water mark", () => {
  const appendStart = SERVER_SOURCE.indexOf('req.url === "/signal/appendPreKeys"');
  const claimStart = SERVER_SOURCE.indexOf('req.url === "/signal/claimPreKey"');
  assert.ok(appendStart > 0 && claimStart > appendStart, "Signal append/claim route markers missing");
  const appendHandler = SERVER_SOURCE.slice(appendStart, claimStart);
  assert.match(appendHandler, /appendPreKeysWithHighWaterMark/);
  assert.match(appendHandler, /current\.oneTimePreKeyIdHighWaterMark/);
  assert.match(appendHandler, /firstPreKeyId/);
  assert.match(appendHandler, /oneTimePreKeyIdHighWaterMark:\s*merged\.highWaterMark/);
  const claimHandler = SERVER_SOURCE.slice(claimStart, SERVER_SOURCE.indexOf('req.url === "/turnCredentials"', claimStart));
  assert.match(claimHandler, /oneTimePreKeyIdHighWaterMark:/);
  assert.match(claimHandler, /getPreKeyHighWaterMark/);
});



test("isAccountLocked is enforced across all authenticated business endpoints", () => {
  const fs = require("fs");
  const path = require("path");
  const src = fs.readFileSync(path.join(__dirname, "..", "index.js"), "utf8");
  const routes = [
    'req.url === "/createChat"',
    'req.url === "/mediaToken"',
    'req.url === "/turnCredentials"',
    'req.url === "/linkPreview"',
    'req.url === "/removeGroupMember"',
    'req.url === "/sealed-relay"',
  ];
  for (const route of routes) {
    const start = src.indexOf(route);
    assert.ok(start !== -1, `Route not found: ${route}`);
    const slice = src.slice(start, start + 2500);
    assert.ok(
      slice.includes("isAccountLocked("),
      `Expected isAccountLocked() check inside ${route}`
    );
  }
});

test("/createChat runs transactionally with acceptedBy and blocks self-chats", () => {
  const fs = require("fs");
  const path = require("path");
  const src = fs.readFileSync(path.join(__dirname, "..", "index.js"), "utf8");
  const start = src.indexOf('req.url === "/createChat"');
  assert.ok(start !== -1);
  const slice = src.slice(start, start + 6000);
  assert.ok(slice.includes("myUid === partnerUid"), "Must reject self-chat creation");
  assert.ok(slice.includes("db.runTransaction("), "Must use Firestore transaction");
  assert.ok(slice.includes("acceptedBy"), "Must record per-caller acceptedBy");
  assert.ok(slice.includes("!existing.exists"), "Must not overwrite partnerName_<myUid> on existing chat");
});

test("firestore.rules enforces hardened authorization and duress invariants", () => {
  const fs = require("fs");
  const path = require("path");
  const rules = fs.readFileSync(path.join(__dirname, "..", "..", "firestore.rules"), "utf8");
  assert.ok(rules.includes("allow create: if false;\n        allow update: if false;\n        allow delete: if false;"),
    "public_keys must deny all direct client mutations");
  assert.ok(rules.includes("acceptedBy") && rules.includes("request.resource.data.calleeId in"),
    "calls create must require bilateral acceptedBy");
  assert.ok(rules.includes("request.resource.data.callerId == resource.data.callerId"),
    "calls update must pin callerId immutable");
  assert.ok(rules.includes("request.resource.data.senderId == request.auth.uid"),
    "calls/chat create must authenticate senderId");
  assert.ok(rules.includes("affectedKeys().hasOnly(['lastActivity'])"),
    "non-creator group updates must be restricted to lastActivity");
});

test("server/index.js initializes adminSecret before MEDIA_TOKEN_SECRET and guards admin CSRF, /sealed-relay, and Cache-Control", () => {
  const fs = require("fs");
  const path = require("path");
  const src = fs.readFileSync(path.join(__dirname, "..", "index.js"), "utf8");

  const adminSecretAt = src.indexOf('const adminSecret = require("./lib/adminSecret")');
  const mediaSecretAt = src.indexOf("const MEDIA_TOKEN_SECRET =");
  assert.ok(adminSecretAt !== -1 && mediaSecretAt !== -1, "Both declarations must exist");
  assert.ok(adminSecretAt < mediaSecretAt, "adminSecret must be declared before MEDIA_TOKEN_SECRET to avoid TDZ ReferenceError");

  for (const route of ['requestPath === "/admin/login"', 'requestPath === "/admin/logout"']) {
    const start = src.indexOf(route);
    assert.ok(start !== -1, `Route not found: ${route}`);
    const slice = src.slice(start, start + 600);
    assert.ok(slice.includes("isCrossSiteAdminPost("), `Expected CSRF guard in ${route}`);
  }

  const relayStart = src.indexOf('req.url === "/sealed-relay"');
  assert.ok(relayStart !== -1);
  const relaySlice = src.slice(relayStart, relayStart + 4500);
  assert.ok(relaySlice.includes(".create("), "/sealed-relay must use atomic .create() to prevent overwriting existing messages");
  assert.ok(relaySlice.includes("isAllowedMediaKey("), "/sealed-relay must validate mediaPath with isAllowedMediaKey");

  for (const route of ['req.url === "/mediaToken"', 'req.url === "/turnCredentials"']) {
    const start = src.indexOf(route);
    assert.ok(start !== -1, `Route not found: ${route}`);
    const slice = src.slice(start, start + 9000);
    assert.ok(slice.includes('"Cache-Control": "no-store"'), `Expected Cache-Control: no-store in ${route}`);
  }

  const rules = fs.readFileSync(path.join(__dirname, "..", "..", "firestore.rules"), "utf8");
  assert.ok(rules.includes("match /{document=**}"), "firestore.rules must include explicit catch-all deny");
});

test("/sealed-relay binds media paths to the target conversation and sets Cache-Control: no-store", () => {
  const relayStart = SERVER_SOURCE.indexOf('req.url === "/sealed-relay"');
  assert.ok(relayStart !== -1);
  const relaySlice = SERVER_SOURCE.slice(relayStart, relayStart + 4500);
  assert.ok(
    relaySlice.includes("isMediaPathForConversation("),
    "/sealed-relay must verify media path scope matches conversationId"
  );
  assert.ok(
    relaySlice.includes('"Cache-Control": "no-store"'),
    "/sealed-relay must set Cache-Control: no-store on responses"
  );
});

test("non-admin UID-taking routes enforce validAdminUid and safe JSON object parsing", () => {
  const routes = [
    'req.url === "/mintChallenge"',
    'req.url === "/migrateUid"',
    'req.url === "/acknowledgeRotation"',
    'req.url === "/createChat"',
    'req.url === "/signal/claimPreKey"',
  ];
  for (const route of routes) {
    const start = SERVER_SOURCE.indexOf(route);
    assert.ok(start !== -1, `Route not found: ${route}`);
    const slice = SERVER_SOURCE.slice(start, start + 2600);
    assert.ok(slice.includes("pure.parseJsonObject("), `Expected parseJsonObject in ${route}`);
    assert.ok(slice.includes("validAdminUid("), `Expected validAdminUid in ${route}`);
  }

  const mintRouteSource = fs.readFileSync(path.join(__dirname, "mintTokenRoute.js"), "utf8");
  assert.ok(mintRouteSource.includes("pure.parseJsonObject("), "mintTokenRoute must use parseJsonObject");
  assert.ok(mintRouteSource.includes("pure.validAdminUid("), "mintTokenRoute must validate userId with validAdminUid");
});

test("firestore.rules enforces schema bounds, membership on group keys, and append-only ICE candidates", () => {
  const rules = fs.readFileSync(path.join(__dirname, "..", "..", "firestore.rules"), "utf8");

  assert.ok(
    rules.includes("request.resource.data.conversationId == chatId"),
    "chats/messages create rule must bind optional conversationId to chatId"
  );
  assert.ok(
    rules.includes("request.resource.data.thumb.size() <= 40000"),
    "message create rules must cap thumb size"
  );

  const groupKeysStart = rules.indexOf("match /keys/{memberUid}");
  assert.ok(groupKeysStart !== -1, "groups/keys rule block not found");
  const groupKeysSlice = rules.slice(groupKeysStart, groupKeysStart + 1400);
  assert.ok(
    groupKeysSlice.includes("get(/databases/$(database)/documents/groups/$(groupId)).data.members"),
    "groups/keys read rule must verify active group membership"
  );
  assert.ok(
    groupKeysSlice.includes("request.resource.data.encryptedKey.size() <= 16384"),
    "groups/keys write rule must cap encryptedKey size"
  );

  for (const subcol of ["match /callerCandidates/{candId}", "match /calleeCandidates/{candId}"]) {
    const start = rules.indexOf(subcol);
    assert.ok(start !== -1, `Missing ${subcol}`);
    const slice = rules.slice(start, start + 2200);
    assert.ok(
      slice.includes("allow update: if false;"),
      `${subcol} must be append-only (allow update: if false)`
    );
    assert.ok(
      slice.includes("'candidate', 'sdpMid', 'sdpMLineIndex'"),
      `${subcol} must allow-list candidate fields`
    );
  }
});

test("AndroidManifest and Android intent/FileProvider security invariants hold", () => {
  const manifest = fs.readFileSync(
    path.join(__dirname, "..", "..", "app", "src", "main", "AndroidManifest.xml"),
    "utf8"
  );
  assert.ok(manifest.includes('android:allowBackup="false"'), "allowBackup must be false");
  assert.ok(manifest.includes('android:usesCleartextTraffic="false"'), "usesCleartextTraffic must be false");

  // Only SplashActivity (launcher) and AddContactActivity (duoshield://add deep link) may be exported.
  const exportedMatches = [...manifest.matchAll(/android:name="([^"]+)"[^>]*android:exported="true"/g)]
    .map((m) => m[1])
    .sort();
  assert.deepEqual(exportedMatches, [".SplashActivity", ".ui.AddContactActivity"]);

  const shareHelper = fs.readFileSync(
    path.join(__dirname, "..", "..", "app", "src", "main", "java", "com", "duoshield", "app", "util", "SecureShareHelper.java"),
    "utf8"
  );
  assert.ok(shareHelper.includes("isBlockedDocument("), "SecureShareHelper must block dangerous documents");
  assert.ok(
    shareHelper.includes("application/vnd.android.package-archive"),
    "SecureShareHelper must block APK package-archive MIME"
  );

  const messageAdapter = fs.readFileSync(
    path.join(__dirname, "..", "..", "app", "src", "main", "java", "com", "duoshield", "app", "ui", "MessageAdapter.java"),
    "utf8"
  );
  assert.ok(
    messageAdapter.includes("Intent.CATEGORY_BROWSABLE"),
    "MessageAdapter link preview launch must restrict to CATEGORY_BROWSABLE http(s) links"
  );
});
