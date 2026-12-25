import { AwsClient } from 'aws4fetch';
import { AdminLockoutCounter } from './adminLockoutDurableObject.js';
import { MediaMutationBudget } from './mediaMutationBudget.js';

// Durable Object classes must be exported from this entry module for the
// `durable_objects` binding in wrangler.jsonc to resolve them — see
// adminLockoutDurableObject.js for what this class does and why it exists.
export { AdminLockoutCounter, MediaMutationBudget };

// ─── Hard limits ──────────────────────────────────────────────────────────────
// R2 free tier: 10 GB-month storage, 1 M Class A ops/month, 10 M Class B ops/month.
// Use 9.0 decimal GB (90%) so binary GiB conversion cannot cross the 10 GB cap.
const MAX_R2_BYTES = 9_000_000_000;

// Workers Free hard allowance: 100,000 requests/day. Keep an 80% early-stop
// target so KV/DO/storage overhead and measurement error retain headroom.
const MAX_DAILY_REQUESTS = 80_000;

// B2 free tier: 10 GB (decimal). Keep a 10% safety margin for accounting
// drift and objects written outside this Worker. Tiering stops before 9 GB.
const MAX_B2_BYTES = 9_000_000_000;

// Workers Free allows 50 external subrequests per invocation. The scheduled
// path makes one B2 list request per inventory page, one B2 PUT per migration,
// and may make one compensating B2 DELETE per raced migration. Bound both sides
// so the worst-case external request count stays below 50.
const MAX_MIGRATIONS_PER_RUN = 15;
const MAX_B2_LIST_PAGES_PER_RUN = 10;
// R2.list + the Class A reservation each consume one internal subrequest.
// 400 pages plus 15 migrations × 3 R2 operations stays below 1,000 internal calls.
const MAX_R2_LIST_PAGES_PER_RUN = 400;

// ─── Tier config ──────────────────────────────────────────────────────────────
function hotTierMs(env)  { return safeInt(env.HOT_TIER_DAYS || '30', 30) * 86_400_000; }
function maxFileSize(env){ return safeInt(env.MAX_FILE_SIZE  || '95000000', 95_000_000); }
function rateLimit(env)  { return safeInt(env.RATE_LIMIT_PER_MIN || '120', 120); }

// ─── Safe integer parsing ─────────────────────────────────────────────────────
// Guards against KV returning null/undefined/'NaN', which would poison all
// arithmetic and permanently corrupt counters.
function safeInt(val, fallback = 0) {
  const n = parseInt(val, 10);
  return Number.isFinite(n) ? n : fallback;
}

// Reserve one R2 Class A operation in the existing SQLite Durable Object.
// The stable global object ID makes monthly reservations atomic across edge
// locations and all app users. Fail closed if the budget service is unavailable.
async function reserveR2ClassA(env) {
  if (!env.ADMIN_LOCKOUT_DO) {
    throw new Error('R2 operation budget Durable Object is not configured');
  }
  const id = env.ADMIN_LOCKOUT_DO.idFromName('duoshield-r2-class-a-budget-v1');
  const stub = env.ADMIN_LOCKOUT_DO.get(id);
  const response = await stub.fetch('https://r2-budget.internal/reserve', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({
      action: 'reserveR2ClassA',
      monthKey: new Date().toISOString().slice(0, 7),
      amount: 1,
    }),
  });
  if (!response.ok) {
    throw new Error(`R2 operation budget returned HTTP ${response.status}`);
  }
  const result = await response.json();
  if (!result || typeof result.allowed !== 'boolean') {
    throw new Error('R2 operation budget returned a malformed response');
  }
  return result;
}

// ─── B2 S3-compatible client ──────────────────────────────────────────────────
function getB2Client(env) {
  return new AwsClient({
    accessKeyId:     env.B2_ACCESS_KEY_ID,
    secretAccessKey: env.B2_SECRET_ACCESS_KEY,
    region:          env.B2_REGION,
    service:         's3',
  });
}

function b2Url(env, key) {
  const encoded = key.split('/').map(encodeURIComponent).join('/');
  return `${env.B2_ENDPOINT}/${env.B2_BUCKET}/${encoded}`;
}

// ─── Object key format allow-list ─────────────────────────────────────────────
// DuoShield paths: media/<chatId|groupId>/<uuid>.<ext> | voice/<chatId|groupId>/<uuid>.<ext>
// Must stay byte-identical to MEDIA_KEY_FORMAT in server/index.js.
const KEY_FORMAT = /^(media|voice)\/[a-zA-Z0-9-]{16,80}\/[a-zA-Z0-9._-]{1,100}\.(jpg|mp4|m4a|3gp|bin)$/;

// Profile photos: avatars/<ownerUid>_<millis>.jpg (SettingsActivity). This is a
// TWO-segment key, so it never matched KEY_FORMAT and every avatar PUT/GET was
// rejected 400 here, exactly as /mediaToken rejected it upstream — the
// user-visible "Upload failed: mediaToken denied [400]: Invalid key format".
// Kept as its own anchored pattern rather than by loosening the prefix above,
// so an avatar can only ever be a JPEG and media keys stay just as strict.
// Must stay byte-identical to AVATAR_KEY_FORMAT in server/lib/mediaScope.js:
// the two tiers accepting different key sets is what produced this bug.
const AVATAR_KEY_FORMAT = /^avatars\/[A-Za-z0-9-]{8,64}_\d{10,17}\.jpg$/;

/** Every key shape this Worker serves. Mirrors isAllowedMediaKey() on the server. */
function isAllowedKey(key) {
  return KEY_FORMAT.test(key) || AVATAR_KEY_FORMAT.test(key);
}

// ─── S03-M1: response Content-Type is derived from the key, never trusted ────
// The key extension is already tightly allow-listed by KEY_FORMAT, but before
// this fix the *declared* Content-Type header (fully attacker-controlled —
// nothing validates it against the extension) was stored verbatim at PUT time
// and replayed unmodified on every GET, with no `X-Content-Type-Options` and
// no `Content-Disposition`. A `write`-token holder could store an object at
// `…/x.jpg` served as `text/html` or `image/svg+xml` with attacker-chosen
// bytes; combined with permissive CORS and any future browser/WebView
// consumer of these URLs, that is a stored-content-type confusion, not just
// a cosmetic mismatch. Deriving the served type purely from the (immutable,
// allow-listed) extension — for both storage and serving, on both tiers —
// removes the client header from the trust boundary entirely, including for
// objects that were already stored with an attacker-chosen type before this
// fix shipped, since GET no longer reads the stored value.
const CONTENT_TYPE_BY_EXT = {
  jpg: 'image/jpeg',
  mp4: 'video/mp4',
  m4a: 'audio/mp4',
  '3gp': 'video/3gpp',
  bin: 'application/octet-stream',
};

function contentTypeForKey(key) {
  // Derive the extension from the allow-listed pattern that actually matched.
  // Reading KEY_FORMAT's capture group alone would return null for an avatar
  // key and serve every profile photo as application/octet-stream, which Glide
  // would refuse to decode — a silently broken image rather than an error.
  // AVATAR_KEY_FORMAT permits only `.jpg`, so the type is fixed for that branch.
  if (AVATAR_KEY_FORMAT.test(key)) return CONTENT_TYPE_BY_EXT.jpg;
  const match = KEY_FORMAT.exec(key);
  const ext = match?.[2];
  return CONTENT_TYPE_BY_EXT[ext] || 'application/octet-stream';
}

// ─── Range requests ──────────────────────────────────────────────────────────
// Chunked media playback (format v2 — see B2StorageHelper.CHUNKED_FORMAT_VERSION)
// fetches a 16-byte header and then one 1 MiB chunk at a time, so the client can
// start playing and seek without pulling the whole object down. That only works
// if this Worker honours `Range`; before this it always streamed the full body
// from whichever tier held the object, and a "range" GET silently returned
// everything.
//
// Deliberately narrow: only a single `bytes=start-end` (or `bytes=start-`) range
// is supported. Multipart ranges would mean emitting a multipart/byteranges body
// that no client here asks for, and suffix ranges (`bytes=-N`) likewise have no
// caller — anything unrecognised is reported as such so the caller sees a clear
// 416 instead of a full-body 200 it would then mistake for its requested slice.
//
// Returns:
//   null                — no Range header; serve the whole object as before.
//   'invalid'           — header present but unusable, or start beyond EOF.
//   { start, end, length } — inclusive byte offsets, clamped to `size`.
function isSyntacticallyValidSingleByteRange(header) {
  const match = /^bytes=(\d+)-(\d*)$/.exec(String(header || '').trim());
  if (!match) return false;
  const start = Number(match[1]);
  const end = match[2] === '' ? null : Number(match[2]);
  return Number.isSafeInteger(start) && start >= 0
    && (end === null || (Number.isSafeInteger(end) && end >= start));
}

function parseByteRange(header, size) {
  if (!header) return null;
  const match = /^bytes=(\d*)-(\d*)$/.exec(header.trim());
  if (!match) return 'invalid';
  const [, rawStart, rawEnd] = match;
  // A suffix range has an empty start; not supported (see above).
  if (rawStart === '') return 'invalid';
  const start = Number(rawStart);
  if (!Number.isSafeInteger(start) || start < 0) return 'invalid';
  // An empty end means "to the last byte". Clamp an over-long end rather than
  // rejecting it — RFC 9110 requires the server to satisfy what it can.
  const end = rawEnd === '' ? size - 1 : Math.min(Number(rawEnd), size - 1);
  if (!Number.isSafeInteger(end) || end < start) return 'invalid';
  // `start === size` is unsatisfiable even for a zero-length object, which is
  // the one case where there is no valid first byte to serve.
  if (start >= size) return 'invalid';
  return { start, end, length: end - start + 1 };
}

// ─── Response helpers ─────────────────────────────────────────────────────────
// S03-L4 fix: json() always merges in whatever CORS headers apply to this
// request, so quota/rate-limit rejections (429/507/etc.) are just as
// readable to a browser client as the success paths already were — a future
// browser client no longer sees every failure as an opaque network error.
const SECURITY_HEADERS = {
  'Strict-Transport-Security': 'max-age=63072000; includeSubDomains',
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Referrer-Policy': 'no-referrer',
  'Cache-Control': 'no-store',
};

function json(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json', ...SECURITY_HEADERS, ...extraHeaders },
  });
}

// S08-I3 fix: no wildcard Access-Control-Allow-Origin. The Android client
// never sends an `Origin` header and ignores CORS entirely — dropping the
// wildcard breaks nothing for it today. `Access-Control-Allow-Origin` is
// only ever set to a specific, explicitly allow-listed origin (never `*`),
// removing the "ACAO: * + Authorization" combination that reads as
// credential-bearing CORS and would otherwise be copied as a template.
// Configure via CORS_ALLOWED_ORIGINS (comma-separated) if a browser client
// is added later; until then every field below is present except ACAO.
function corsHeaders(request, env) {
  const headers = {
    'Access-Control-Allow-Methods': 'GET, POST, PUT, DELETE, OPTIONS',
    'Access-Control-Allow-Headers': 'Authorization, Content-Type, X-Client-ID',
  };
  const allowList = (env?.CORS_ALLOWED_ORIGINS || '')
    .split(',')
    .map((o) => o.trim())
    .filter(Boolean);
  const origin = request?.headers.get('Origin');
  if (origin && allowList.includes(origin)) {
    headers['Access-Control-Allow-Origin'] = origin;
    headers['Vary'] = 'Origin';
  }
  return headers;
}

// ─── Operator /stats authentication ─────────────────────────────────────────
// Set via: npx wrangler secret put STATS_SECRET
// The operator-only /stats view requires:
//   Authorization: Bearer <STATS_SECRET>
// Health check is intentionally unauthenticated.
//
// S08-H1: this gate deliberately consumes STATS_SECRET, NOT the historical
// WORKER_SECRET. WORKER_SECRET was compiled into every released APK
// (app/build.gradle BuildConfig), so any published release leaked it and it
// must be treated as a public value. It no longer authorizes anything: the
// media data plane moved to per-object capability tokens (verifyMediaToken,
// SEC-A01), and /stats — the last consumer — now requires a distinct
// operator-only secret that was never shipped to a client. A value recovered
// from any APK therefore opens nothing here, independent of whether the
// operator has rotated the old WORKER_SECRET yet (that rotation is still a
// tracked runbook item; this change means the leak is dead even if it lags).
//
// FAIL CLOSED if STATS_SECRET is unset — a missing secret must never widen
// access. (Previously the shared secret fell back to "open mode", silently
// exposing the stats view; that is gone.) Local dev should set a throwaway
// STATS_SECRET via `.dev.vars` / `wrangler secret put` rather than relying on
// any open mode.
async function isStatsAuthorized(request, env) {
  if (!env.STATS_SECRET) {
    console.error('STATS_SECRET is not configured — denying /stats (fail closed)');
    return false;
  }
  const supplied = request.headers.get('Authorization') ?? '';
  const expected = `Bearer ${env.STATS_SECRET}`;
  // Use constant-time comparison to prevent timing-oracle attacks that could
  // recover the secret byte-by-byte. JS string === short-circuits on the first
  // differing character, leaking secret length and content via response time.
  const enc = new TextEncoder();
  const [ha, hb] = await Promise.all([
    crypto.subtle.digest('SHA-256', enc.encode(supplied)),
    crypto.subtle.digest('SHA-256', enc.encode(expected)),
  ]);
  return crypto.subtle.timingSafeEqual(ha, hb);
}

// ─── /adminLockout authentication ───────────────────────────────────────────
// Set via: npx wrangler secret put ADMIN_LOCKOUT_SECRET
// Render (the ONLY intended caller — see server/lib/adminLockoutWorkerClient.js)
// authenticates with:
//   Authorization: Bearer <ADMIN_LOCKOUT_SECRET>
//
// Same fail-closed, constant-time-comparison shape as isStatsAuthorized
// above, deliberately kept as a separate secret rather than reusing
// STATS_SECRET: /adminLockout and /stats are different trust boundaries
// (one server-to-server credential meant only for Render, one operator
// bearer token), and a leak of one must not also grant the other.
async function isAdminLockoutAuthorized(request, env) {
  if (!env.ADMIN_LOCKOUT_SECRET) {
    console.error('ADMIN_LOCKOUT_SECRET is not configured — denying /adminLockout (fail closed)');
    return false;
  }
  const supplied = request.headers.get('Authorization') ?? '';
  const expected = `Bearer ${env.ADMIN_LOCKOUT_SECRET}`;
  const enc = new TextEncoder();
  const [ha, hb] = await Promise.all([
    crypto.subtle.digest('SHA-256', enc.encode(supplied)),
    crypto.subtle.digest('SHA-256', enc.encode(expected)),
  ]);
  return crypto.subtle.timingSafeEqual(ha, hb);
}

// ─── Scoped capability tokens (SEC-A01) ───────────────────────────────────────
// The data plane (GET/PUT/DELETE on an object key) is authorized per object, not
// by a shared bearer secret. The Android app never holds a long-lived credential:
// it exchanges its Firebase ID token at the push server's POST /mediaToken for a
// token bound to exactly one (key, operation) pair with a short expiry, and the
// server only issues one after confirming the caller participates in that chat
// or group.
//
// Why the old model was inadequate: WORKER_SECRET was compiled into every APK,
// so it was extractable by any user, and it authenticated "a copy of the app"
// rather than authorizing "this user for this object". Combined with object keys
// that legitimately travel through Firestore chat documents, a holder could
// read, overwrite or DELETE another user's media. Signing per object closes
// that: the signature covers the key, so a token stolen for one object grants
// nothing anywhere else.
//
// Set the same value here and on the push server:
//   npx wrangler secret put MEDIA_TOKEN_SECRET
//
// Wire format: v1.<op>.<expiresAt>.<uidTag>.<jti>.<base64url-hmac-sha256>
// Signed payload: `v1|<op>|<expiresAt>|<uidTag>|<jti>|<key>`
//
// S03-M3: `jti` (added alongside the pre-existing fields, not replacing any
// of them) is a random per-mint identifier. It exists so `delete` tokens —
// the one verb with no undo — can be marked single-use in KV once consumed
// (see isTokenAlreadyUsed/markTokenUsed below); `read`/`write` tokens still
// carry a jti for wire-format uniformity but are not tracked for reuse,
// since re-fetching or re-uploading the same object within a short TTL is
// normal client behavior, not something to block.
const METHOD_TO_OP = { GET: 'read', POST: 'write', PUT: 'write', DELETE: 'delete' };
const MAX_MULTIPART_PARTS = 10000;
const MAX_MULTIPART_PART_BYTES = 50 * 1024 * 1024;
const MAX_MULTIPART_COMPLETE_BODY_BYTES = 128 * 1024;
const MAX_MULTIPART_ETAG_LENGTH = 256;

function b64urlToBytes(s) {
  const b64 = s.replace(/-/g, '+').replace(/_/g, '/');
  const pad = b64.length % 4 === 0 ? '' : '='.repeat(4 - (b64.length % 4));
  const bin = atob(b64 + pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

async function hmacSha256(secret, message) {
  const enc = new TextEncoder();
  const cryptoKey = await crypto.subtle.importKey(
    'raw', enc.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign'],
  );
  return new Uint8Array(await crypto.subtle.sign('HMAC', cryptoKey, enc.encode(message)));
}

/**
 * Verifies the capability token for this exact request.
 *
 * @returns {Promise<{ok: true, holder: string} | {ok: false, status: number, error: string}>}
 */
async function verifyMediaToken(request, env, key) {
  if (!env.MEDIA_TOKEN_SECRET) {
    console.error('MEDIA_TOKEN_SECRET is not configured — denying (fail closed)');
    return { ok: false, status: 503, error: 'Storage auth not configured' };
  }

  const expectedOp = METHOD_TO_OP[request.method];
  if (!expectedOp) return { ok: false, status: 405, error: 'Method not allowed' };

  const header = request.headers.get('Authorization') ?? '';
  if (!header.startsWith('Bearer ')) {
    return { ok: false, status: 401, error: 'Missing capability token' };
  }
  const token = header.slice(7).trim();
  const parts = token.split('.');
  // S03-M3: wire format grew a 6th segment (jti). A 5-part token is the
  // pre-fix shape — rejecting it as malformed (rather than tolerating both
  // shapes) means a captured old-format token cannot be replayed forever;
  // the server and Worker deploy together (same invariant already relied on
  // for other wire-format fields here), so no legitimate client ever sends one.
  if (parts.length !== 6 || parts[0] !== 'v1') {
    return { ok: false, status: 401, error: 'Malformed capability token' };
  }

  const [, op, expRaw, holder, jti, sig] = parts;

  // Bind the token to this verb. A read token must not be replayable as a delete.
  if (op !== expectedOp) {
    return { ok: false, status: 403, error: 'Token not valid for this operation' };
  }

  if (!/^\d+$/.test(expRaw)) {
    return { ok: false, status: 401, error: 'Malformed capability token' };
  }
  const expiresAt = Number(expRaw);
  if (!Number.isSafeInteger(expiresAt) || expiresAt <= 0 || Date.now() > expiresAt) {
    return { ok: false, status: 401, error: 'Capability token expired' };
  }

  if (!jti) {
    return { ok: false, status: 401, error: 'Malformed capability token' };
  }

  // Recompute over the key from the request path — this is what scopes the
  // token to a single object.
  const payload  = `v1|${op}|${expiresAt}|${holder}|${jti}|${key}`;
  const expected = await hmacSha256(env.MEDIA_TOKEN_SECRET, payload);

  let supplied;
  try { supplied = b64urlToBytes(sig); }
  catch { return { ok: false, status: 401, error: 'Malformed token signature' }; }

  if (supplied.byteLength !== expected.byteLength) {
    return { ok: false, status: 403, error: 'Invalid capability token' };
  }
  if (!(await crypto.subtle.timingSafeEqual(supplied, expected))) {
    return { ok: false, status: 403, error: 'Invalid capability token' };
  }

  return { ok: true, holder, jti, expiresAt };
}

// ─── Single-use tracking for delete tokens (S03-M3) ───────────────────────────
// A capability token is otherwise a stateless bearer credential valid for its
// entire TTL — anything that observes one (a proxy log, a crash report) can
// replay it for as long as it remains unexpired. That is tolerable for
// `read`/`write` (re-fetching or re-uploading the same object is normal), but
// not for `delete`, the one verb with no undo. Marking a delete token's `jti`
// used in KV the first time it is actually consumed closes the replay window
// without touching the read/write paths at all.
//
// Fail-closed replay protection: DELETE is irreversible, so if `RATE_KV`
// is unconfigured or errors, `isTokenAlreadyUsed` throws and rejects the
// request rather than allowing a delete token to be replayed.
async function isTokenAlreadyUsed(env, jti) {
  if (!env.RATE_KV || !jti) {
    // DELETE is irreversible. If the replay store is unavailable, fail closed
    // rather than silently turning a single-use capability into a reusable one.
    throw new Error('Delete-token replay protection is unavailable');
  }
  try {
    return (await env.RATE_KV.get(`token:used:${jti}`)) !== null;
  } catch (err) {
    console.error('Delete-token replay lookup failed:', err?.name || 'Error');
    throw new Error('Delete-token replay protection is unavailable');
  }
}

async function markTokenUsed(env, jti, ttlSeconds) {
  if (!env.RATE_KV || !jti) throw new Error('Delete-token replay protection is unavailable');
  try {
    await env.RATE_KV.put(`token:used:${jti}`, '1', {
      expirationTtl: Math.max(60, ttlSeconds),
    });
  } catch (err) {
    console.error('Delete-token replay write failed:', err?.name || 'Error');
    throw new Error('Delete-token replay protection is unavailable');
  }
}

// ─── KV helpers ───────────────────────────────────────────────────────────────
function dayKey() {
  const d = new Date();
  return `global:req:${d.getUTCFullYear()}-${String(d.getUTCMonth() + 1).padStart(2, '0')}-${String(d.getUTCDate()).padStart(2, '0')}`;
}

async function kvGet(env, key, fallback = '0') {
  if (!env.RATE_KV) return fallback;
  return (await env.RATE_KV.get(key)) ?? fallback;
}

async function kvSet(env, key, value, opts = {}) {
  if (!env.RATE_KV) return;
  try {
    await env.RATE_KV.put(key, String(value), opts);
  } catch (err) {
    // KV write quota exhausted (1K writes/day free tier) or transient error.
    // Safety controls degrade gracefully — log and continue rather than crashing.
    console.error(`KV write failed (${err?.name || 'Error'})`);
  }
}

// ─── Daily request gate ───────────────────────────────────────────────────────
// Workers Free permits 100K requests/day. The app-level early-stop target is
// 80K/day; sampled telemetry is approximate and Cloudflare's own hard limit
// remains authoritative. Request counts sample 1 in 500 and add 500, using
// about 160 KV writes/day at the 80K target (sampling error can be up to 499).
async function reserveDailyMediaMutation(env, cors, operation, holder) {
  // A global SQLite-backed Durable Object serializes mutation reservations
  // across all Worker locations. KV cannot safely do this: it is eventually
  // consistent and its free tier permits only 1K writes/day.
  if (!env.MEDIA_QUOTA_DO) {
    console.error('MEDIA_QUOTA_DO is not configured — denying media mutation (fail closed)');
    return json({ error: 'Media quota service unavailable' }, 503, cors);
  }
  if (operation !== 'upload' && operation !== 'delete') {
    return json({ error: 'Invalid media mutation operation' }, 400, cors);
  }
  const defaultLimit = operation === 'upload' ? 120 : 150;
  const configuredLimit = operation === 'upload'
    ? safeInt(env.MAX_DAILY_MEDIA_UPLOADS || String(defaultLimit), defaultLimit)
    : safeInt(env.MAX_DAILY_MEDIA_DELETES || String(defaultLimit), defaultLimit);
  const limit = configuredLimit >= 1 && configuredLimit <= 10_000 ? configuredLimit : defaultLimit;
  const configuredHolderLimit = operation === 'upload'
    ? safeInt(env.MAX_DAILY_MEDIA_UPLOADS_PER_HOLDER || '20', 20)
    : safeInt(env.MAX_DAILY_MEDIA_DELETES_PER_HOLDER || '60', 60);
  const holderLimit = configuredHolderLimit >= 1 && configuredHolderLimit <= limit
    ? configuredHolderLimit : Math.min(20, limit);
  if (typeof holder !== 'string' || !holder) {
    return json({ error: 'Media quota identity unavailable' }, 503, cors);
  }
  const holderKey = await holderBucketKey(holder);
  try {
    const id = env.MEDIA_QUOTA_DO.idFromName('duoshield-global-daily-media-mutations');
    const stub = env.MEDIA_QUOTA_DO.get(id);
    const response = await stub.fetch('https://media-quota.internal/reserve', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action: 'reserve', operation, limit, holderKey, holderLimit }),
    });
    let result;
    try { result = await response.json(); } catch { result = null; }
    if (response.status === 429 && result?.allowed === false) {
      return json({
        error: result.scope === 'holder'
          ? `This account reached its daily media ${operation} budget. Try again after the UTC reset.`
          : `Daily media ${operation} budget reached. Try again after the UTC reset.`,
        operation: result.operation,
        scope: result.scope,
        count: result.count,
        limit: result.limit,
        reset_at: result.resetAt,
      }, 429, cors);
    }
    if (!response.ok || result?.allowed !== true) {
      console.error('Media quota service returned an invalid reservation response');
      return json({ error: 'Media quota service unavailable' }, 503, cors);
    }
    return null;
  } catch (err) {
    console.error(`Media quota reservation failed (${err?.name || 'Error'})`);
    return json({ error: 'Media quota service unavailable' }, 503, cors);
  }
}

async function checkDailyRequestLimit(env, cors) {
  if (!env.RATE_KV) {
    return json({ error: 'Daily usage counter unavailable' }, 503, cors);
  }
  const key   = dayKey();
  const count = safeInt(await kvGet(env, key));
  if (count >= MAX_DAILY_REQUESTS) {
    return json({
      error: 'Daily request safety threshold reached (80K/day). Resets at midnight UTC.',
      count,
      limit: MAX_DAILY_REQUESTS,
    }, 429, cors);
  }
  // Sampled write: fires ~0.2% of the time, adds 500 to preserve the expected value.
  if (Math.random() < 1 / 500) {
    await kvSet(env, key, count + 500, { expirationTtl: 2 * 86_400 }); // 48h TTL
  }
  return null;
}

// ─── Per-isolate in-memory rate limiter ───────────────────────────────────────
// Uses a module-level Map that persists for the lifetime of the Worker isolate
// (typically minutes to hours on a given Cloudflare edge node).
//
// This is advisory — it is not globally consistent across edge locations — but
// it prevents burst abuse within a single PoP without consuming KV writes.
// Cross-location mutation volume is separately bounded by the atomic
// MediaMutationBudget Durable Object on the Workers Free plan.
//
// The bucket key is derived from the verified capability holder's UID and
// hashed before being kept in memory. Client-controlled IDs and per-operation
// capability-token strings are never used as the rate-limit identity.
const perUserCounts = new Map();

async function holderBucketKey(holder) {
  // Capability tokens are unique per object/operation. Hash the verified UID
  // from the signed token instead, otherwise a caller can evade the limiter by
  // requesting fresh tokens for every operation.
  const identity = typeof holder === 'string' && holder.length > 0 ? holder : 'unknown';
  const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(identity));
  // Take the first 8 bytes (64 bits) as a hex string — enough entropy for
  // bucket identity, short enough to avoid memory blowup in the Map.
  return Array.from(new Uint8Array(hash).slice(0, 8))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');
}

async function checkPerUserRateLimit(env, cors, holder, isValidRangeGet = false) {
  const limit = rateLimit(env);
  // Keep one combined bucket so a caller cannot add a second range-only
  // allowance on top of the normal allowance. A valid single-range GET costs
  // half a request unit because chunked playback uses one request per 1 MiB;
  // PUT, DELETE, full GET and malformed/multipart ranges cost one full unit.
  // The daily 80K request gate still counts every actual Worker invocation.
  const requestCostUnits = isValidRangeGet ? 1 : 2;
  const limitUnits = limit * 2;
  const bucketId = await holderBucketKey(holder);
  const minuteKey = `${bucketId}:${Math.floor(Date.now() / 60_000)}`;
  const usedUnits = perUserCounts.get(minuteKey) ?? 0;
  if (usedUnits + requestCostUnits > limitUnits) {
    return json({
      error: `Rate limit exceeded (${limit} request units/min; valid single-range GETs count as 0.5)`,
    }, 429, cors);
  }
  perUserCounts.set(minuteKey, usedUnits + requestCostUnits);
  // Prune stale minute buckets to prevent unbounded memory growth within the isolate.
  const nowMinute = Math.floor(Date.now() / 60_000);
  for (const [k] of perUserCounts) {
    const keyMinute = safeInt(k.split(':').at(-1), nowMinute);
    if (nowMinute - keyMinute > 2) perUserCounts.delete(k);
  }
  return null;
}

// ─── R2 storage tracking ──────────────────────────────────────────────────────
// Authoritative R2 bytes are written by the nightly cron (full object scan).
// Per-request writes keep the counter timely between cron runs.
// B2 bytes are reconciled by the scheduled job before and after tiering.
// The cron tracks projected bytes in memory to preserve the free KV write budget.
async function getR2Bytes(env) {
  return safeInt(await kvGet(env, 'global:storage:r2'));
}

async function adjustR2(env, deltaBytes) {
  if (!env.RATE_KV || deltaBytes === 0) return;
  const cur = safeInt(await kvGet(env, 'global:storage:r2'));
  const next = Math.max(0, cur + deltaBytes);
  await kvSet(env, 'global:storage:r2', next);
  // Best-effort observability only: concurrent uploads can both pass the
  // pre-check in the PUT handler and land here before either write is visible.
  // The operation-count Durable Object does not make this byte counter atomic;
  // this remains a best-effort KV delta reconciled by the nightly bucket scan.
  if (next > MAX_R2_BYTES) {
    console.warn(`R2 usage (${next} B) exceeds cap (${MAX_R2_BYTES} B) — likely concurrent uploads racing the pre-check`);
  }
}

// ─── Per-user storage quota (S03-H3) ───────────────────────────────────��──────
// The global MAX_R2_BYTES cap alone lets one uploader (~19 uploads at the
// default 500 MB file size) fill the entire 9 GB free-tier budget and stop
// uploads for every user for weeks (objects only leave R2 via the 30-day
// cron). This adds a second, per-holder ceiling — keyed on `cap.holder` from
// the capability token (SEC-A01), never on a client-supplied header — that
// is checked in the PUT path *before* `HOT_BUCKET.put`, alongside the
// existing global check, not instead of it.
//
// Same non-atomic, best-effort KV accounting model as `adjustR2` above.
// The Durable Object protects mutation counts, not exact byte reservations — concurrent uploads from the
// same holder can overshoot slightly, but the exhaustion attack this closes
// needs dozens of sequential uploads, not a tight race.
function maxUserBytes(env) { return safeInt(env.MAX_USER_BYTES || '1073741824', 1_073_741_824); } // 1 GB default

async function getUserBytes(env, holder) {
  return safeInt(await kvGet(env, `user:storage:${holder}`));
}

async function adjustUserBytes(env, holder, deltaBytes) {
  if (!env.RATE_KV || !holder || deltaBytes === 0) return;
  const key  = `user:storage:${holder}`;
  const cur  = safeInt(await kvGet(env, key));
  const next = Math.max(0, cur + deltaBytes);
  await kvSet(env, key, next);
}

// ─── B2 ListObjectsV2 → authoritative byte total ──────────────────────────────
// Used during the scheduled cron to reconcile the B2 storage counter.
// Returns null on error so the caller can skip the KV update rather than
// overwriting a valid counter with 0.
const XML_ENTITY_MAP = {
  '&amp;': '&',
  '&lt;': '<',
  '&gt;': '>',
  '&quot;': '"',
  '&apos;': "'",
};

/**
 * Single-pass XML entity unescaping so literal sequences like `&amp;lt;`
 * decode to `&lt;` instead of being double-unescaped into `<` (CodeQL js/double-escaping).
 */
export function unescapeXmlEntities(value) {
  if (!value) return '';
  return String(value).replace(/&(amp|lt|gt|quot|apos);/g, (entity) => XML_ENTITY_MAP[entity]);
}

async function getB2TotalBytes(b2, env) {
  let total             = 0;
  let continuationToken = '';
  let pages             = 0;
  do {
    pages++;
    if (pages > MAX_B2_LIST_PAGES_PER_RUN) {
      console.warn(`B2 inventory exceeds the ${MAX_B2_LIST_PAGES_PER_RUN}-page free-tier scan budget; skipping tiering until inventory can be scanned safely`);
      return null;
    }
    const url = new URL(`${env.B2_ENDPOINT}/${env.B2_BUCKET}`);
    url.searchParams.set('list-type', '2');
    url.searchParams.set('max-keys', '1000');
    if (continuationToken) url.searchParams.set('continuation-token', continuationToken);

    const resp = await b2.fetch(url.toString());
    if (!resp.ok) {
      console.error(`B2 ListObjectsV2 failed: ${resp.status}`);
      return null;
    }
    const xml = await resp.text();
    // Simple regex — <Size> values in S3 XML are guaranteed to be plain integers.
    for (const m of xml.matchAll(/<Size>(\d+)<\/Size>/g)) {
      total += safeInt(m[1]);
    }
    const isTruncated = /<IsTruncated>\s*true\s*<\/IsTruncated>/i.test(xml);
    const rawToken = xml.match(/<NextContinuationToken>([^<]+)<\/NextContinuationToken>/)?.[1] ?? '';
    if (isTruncated && !rawToken) {
      console.error('B2 ListObjectsV2 truncated without NextContinuationToken');
      return null;
    }
    continuationToken = unescapeXmlEntities(rawToken);
  } while (continuationToken);
  return total;
}

// ─── Main fetch handler ───────────────────────────────────────────────────────
export default {
  async fetch(request, env, ctx) {
    // Computed once per request: S08-I3 narrows this to a specific
    // allow-listed origin (never `*`); S03-L4 requires every response below
    // — success or rejection — to carry it.
    const cors    = corsHeaders(request, env);
    const respond = (data, status) => json(data, status, cors);

    // CORS preflight — no auth, no quota.
    if (request.method === 'OPTIONS') {
      return new Response(null, { headers: cors });
    }

    const url = new URL(request.url);

    // ── Health check — unauthenticated, does not count against quota ──────────
    if (url.pathname === '/' || url.pathname === '/health') {
      return respond({ status: 'ok', service: 'duoshield-storage' });
    }

    // ── Stats endpoint (admin view) — gated by the operator-only STATS_SECRET ─
    // /stats is an operator-only view, not a per-user object operation, so it
    // keeps a shared-secret bearer check — but against STATS_SECRET, a secret
    // that was never shipped to a client, NOT the APK-leaked WORKER_SECRET
    // (S08-H1). The data plane (GET/PUT/DELETE on an object key) does NOT use
    // any shared secret — it requires a per-object capability token
    // (verifyMediaToken) minted by the push server. See SEC-A01 below.
    if (url.pathname === '/stats') {
      if (!await isStatsAuthorized(request, env)) {
        return new Response(JSON.stringify({ error: 'Unauthorized' }), {
          status:  401,
          headers: { 'Content-Type': 'application/json', ...cors, ...SECURITY_HEADERS },
        });
      }
      const [r2Raw, b2Raw, reqRaw] = await Promise.all([
        kvGet(env, 'global:storage:r2'),
        kvGet(env, 'global:storage:b2'),
        kvGet(env, dayKey()),
      ]);
      const r2Bytes  = safeInt(r2Raw);
      const b2Bytes  = safeInt(b2Raw);
      const reqCount = safeInt(reqRaw);
      return respond({
        r2: {
          used_bytes:      r2Bytes,
          limit_bytes:     MAX_R2_BYTES,
          used_pct:        parseFloat((r2Bytes  / MAX_R2_BYTES  * 100).toFixed(2)),
          remaining_bytes: Math.max(0, MAX_R2_BYTES - r2Bytes),
          note:            'Capped at 9 GB (90% of 10 GB free tier). Reconciled nightly by cron.',
        },
        b2: {
          used_bytes:  b2Bytes,
          limit_bytes: MAX_B2_BYTES,
          used_pct:    parseFloat((b2Bytes / MAX_B2_BYTES * 100).toFixed(2)),
          note:        'Permanent storage (no auto-expiry). Reconciled nightly via B2 ListObjectsV2.',
        },
        requests: {
          today_approx:     reqCount,
          limit_per_day:    MAX_DAILY_REQUESTS,
          remaining_approx: Math.max(0, MAX_DAILY_REQUESTS - reqCount),
          note:             'Sampled estimate (one request sample per 500 operations); not an exact counter. Resets at midnight UTC.',
        },
      });
    }

    // ── /adminLockout — atomic fixed-window counters for the Render server ──
    // Includes admin brute-force lockout and namespaced authenticated API
    // rate-limit buckets; gated by ADMIN_LOCKOUT_SECRET (server-to-server
    // only, not an operator-facing view like /stats). See adminLockoutDurableObject.js
    // for why this is a Durable Object rather than a KV counter, and
    // server/lib/adminLockoutWorkerClient.js for the caller.
    //
    // Request shape: POST /adminLockout, JSON body
    //   { action: 'record' | 'status' | 'reset', key: '<normalized-ip>', windowMs?, maxFails? }
    // `key` is opaque to this Worker — it is whatever
    // pure.normalizeIpForRateLimit produced on the Render side (S04-M1's
    // /64-collapsed IPv6 form or a plain IPv4 literal) and is used only as
    // the Durable Object instance name, never parsed or validated as an IP
    // here. Bounded length only, to keep `idFromName` inputs sane.
    if (url.pathname === '/adminLockout') {
      if (!await isAdminLockoutAuthorized(request, env)) {
        return respond({ error: 'Unauthorized' }, 401);
      }
      if (request.method !== 'POST') {
        return respond({ error: 'Method not allowed' }, 405);
      }
      if (!env.ADMIN_LOCKOUT_DO) {
        // Fail closed on the Worker's own response (the caller's fallback
        // is Render-side — see adminLockoutStore.js) rather than throwing
        // an unhandled error that could produce an ambiguous 5xx.
        return respond({ error: 'Admin lockout Durable Object not configured' }, 503);
      }

      let body;
      try {
        body = await request.json();
      } catch {
        return respond({ error: 'Malformed request body' }, 400);
      }
      const { action, key, windowMs, maxFails } = body ?? {};
      if (typeof key !== 'string' || key.length === 0 || key.length > 128) {
        return respond({ error: 'Missing or invalid key' }, 400);
      }
      if (!['record', 'status', 'reset'].includes(action)) {
        return respond({ error: 'Missing or invalid action' }, 400);
      }

      const id = env.ADMIN_LOCKOUT_DO.idFromName(`lockout:${key}`);
      const stub = env.ADMIN_LOCKOUT_DO.get(id);
      const doResponse = await stub.fetch('https://admin-lockout.internal/', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ action, windowMs, maxFails }),
      });
      const text = await doResponse.text();
      return new Response(text, {
        status: doResponse.status,
        headers: { 'Content-Type': 'application/json', ...cors, ...SECURITY_HEADERS },
      });
    }

    // Object key: everything after the leading slash.
    // DuoShield paths: media/<chatId|groupId>/<uuid>.<ext> | voice/<chatId|groupId>/<uuid>.<ext>
    //
    // S03-L2: a malformed percent-escape (e.g. a lone `%` or `%zz`) makes
    // `decodeURIComponent` throw `URIError` — previously uncaught, so a
    // request like `GET /media/x/%zz.jpg` fell through to a generic
    // 500/1101 instead of the normal 400 this file returns for every other
    // malformed-input case. No state or information is at stake, but this
    // was the one input-handling step that ran before every other control
    // in this file, unguarded.
    let key;
    try {
      key = decodeURIComponent(url.pathname.slice(1));
    } catch {
      return respond({ error: 'Invalid file key' }, 400);
    }
    if (!key) return respond({ error: 'Missing file key' }, 400);

    // Strict key format allow-list. The Android client only ever generates keys
    // matching this shape (see B2StorageHelper / ChatMediaActivity / GroupChatActivity).
    // Rejecting anything else closes off path traversal ("../"), null bytes, and
    // arbitrary-prefix keys that the shared-secret auth alone does not constrain.
    if (!isAllowedKey(key)) {
      return respond({ error: 'Invalid file key format' }, 400);
    }

    // ── Per-object authorization (SEC-A01) ────────────────────────────────────
    // The data plane is authorized per object, not by a shared secret. The client
    // must present a capability token minted by the push server's POST /mediaToken
    // — bound to exactly this key, this HTTP verb, this user and a short expiry —
    // which the server only issues after confirming the caller participates in the
    // chat/group named by the key's middle segment. A token stolen for one object
    // or verb grants nothing anywhere else.
    //
    // This runs BEFORE the quota/rate-limit gates below so that an unauthenticated
    // flood is rejected cheaply and can never consume the global daily request
    // budget (which would otherwise be a cost/DoS lever available to anyone).
    const cap = await verifyMediaToken(request, env, key);
    if (!cap.ok) {
      return respond({ error: cap.error }, cap.status);
    }

    // ── Daily request gate ────────────────────────────────────────────────────
    const dailyLimited = await checkDailyRequestLimit(env, cors);
    if (dailyLimited) return dailyLimited;

    // ── Per-isolate rate limit ────────────────────────────────────────────────
    const rangeHeaderForRateLimit = request.headers.get('Range') || '';
    const isValidRangeGet = request.method === 'GET'
      && isSyntacticallyValidSingleByteRange(rangeHeaderForRateLimit);
    const rateLimited = await checkPerUserRateLimit(env, cors, cap.holder, isValidRangeGet);
    if (rateLimited) return rateLimited;

    // ── RESUMABLE MULTIPART UPLOAD (INIT / COMPLETE / ABORT) ──────────────────
    if (request.method === 'POST') {
      const isInit = url.searchParams.has('uploads');
      const uploadId = url.searchParams.get('uploadId') || '';
      const isAbort = url.searchParams.get('abort') === '1';

      if (isInit) {
        let existing;
        try {
          existing = await env.HOT_BUCKET.head(key);
        } catch {
          return respond({ error: 'Storage metadata lookup unavailable' }, 503);
        }
        const existingUploader = existing?.customMetadata?.uploader;
        if (existingUploader && existingUploader !== cap.holder) {
          return respond({ error: 'Only the original uploader may overwrite this object' }, 403);
        }

        const r2Bytes = await getR2Bytes(env);
        if (r2Bytes >= MAX_R2_BYTES) {
          return respond({
            error: 'Upload rejected — R2 storage safety limit (9 GB) reached. No new media accepted.',
            r2_used_bytes: r2Bytes,
            r2_limit_bytes: MAX_R2_BYTES,
          }, 507);
        }
        const userBytes = await getUserBytes(env, cap.holder);
        if (userBytes >= maxUserBytes(env)) {
          return respond({
            error: 'Upload rejected — per-user storage quota reached.',
            user_used_bytes: userBytes,
            user_limit_bytes: maxUserBytes(env),
          }, 507);
        }

        let r2Budget;
        try {
          r2Budget = await reserveR2ClassA(env);
        } catch (err) {
          console.error('R2 Class A budget unavailable — rejecting multipart init:', err?.message || 'unknown error');
          return respond({ error: 'Storage operation budget temporarily unavailable. Retry later.' }, 503);
        }
        if (!r2Budget.allowed) {
          return respond({
            error: 'Monthly R2 Class A free-tier safety budget reached. New uploads are paused until next month.',
            used: r2Budget.used,
            limit: r2Budget.limit,
            month: r2Budget.monthKey,
          }, 429);
        }

        const mpu = await env.HOT_BUCKET.createMultipartUpload(key, {
          httpMetadata: { contentType: contentTypeForKey(key) },
          customMetadata: { uploadedAt: Date.now().toString(), uploader: cap.holder },
        });
        return respond({ uploadId: mpu.uploadId, key }, 200);
      }

      if (uploadId && uploadId.length <= 256) {
        if (isAbort) {
          let existing;
          try {
            existing = await env.HOT_BUCKET.head(key);
          } catch {
            return respond({ error: 'Storage metadata lookup unavailable' }, 503);
          }
          const existingUploader = existing?.customMetadata?.uploader;
          if (existingUploader && existingUploader !== cap.holder) {
            return respond({ error: 'Only the original uploader may abort uploads for this object' }, 403);
          }
          try {
            await env.HOT_BUCKET.resumeMultipartUpload(key, uploadId).abort();
          } catch (err) {
            console.warn('Multipart abort failed (non-fatal):', err?.message || 'unknown error');
          }
          return respond({ ok: true, aborted: true, key }, 200);
        }

        // Complete multipart upload — enforce strict body size ceiling before JSON.parse
        const rawCompleteLen = request.headers.get('Content-Length');
        if (rawCompleteLen !== null && rawCompleteLen.trim() !== '') {
          if (!/^\d+$/.test(rawCompleteLen.trim())) {
            return respond({ error: 'Invalid Content-Length header' }, 400);
          }
          const declaredLen = Number(rawCompleteLen.trim());
          if (!Number.isSafeInteger(declaredLen) || declaredLen > MAX_MULTIPART_COMPLETE_BODY_BYTES) {
            return respond({ error: 'Multipart completion body too large' }, 413);
          }
        }
        let rawBody;
        try {
          rawBody = await request.text();
        } catch {
          return respond({ error: 'Malformed multipart completion body' }, 400);
        }
        if (rawBody.length > MAX_MULTIPART_COMPLETE_BODY_BYTES) {
          return respond({ error: 'Multipart completion body too large' }, 413);
        }
        let body;
        try {
          body = JSON.parse(rawBody);
        } catch {
          return respond({ error: 'Malformed multipart completion body' }, 400);
        }
        const rawParts = body?.parts;
        if (!Array.isArray(rawParts) || rawParts.length === 0 || rawParts.length > MAX_MULTIPART_PARTS) {
          return respond({ error: 'Invalid or empty multipart parts list' }, 400);
        }
        const sanitizedParts = [];
        const seenParts = new Set();
        for (const entry of rawParts) {
          const partNumber = Number(entry?.partNumber);
          const etag = typeof entry?.etag === 'string' ? entry.etag.trim() : '';
          if (!Number.isInteger(partNumber) || partNumber < 1 || partNumber > MAX_MULTIPART_PARTS
              || !etag || etag.length > MAX_MULTIPART_ETAG_LENGTH || seenParts.has(partNumber)) {
            return respond({ error: 'Invalid or duplicate part entry in multipart completion' }, 400);
          }
          seenParts.add(partNumber);
          sanitizedParts.push({ partNumber, etag });
        }
        sanitizedParts.sort((a, b) => a.partNumber - b.partNumber);

        let existing;
        try {
          existing = await env.HOT_BUCKET.head(key);
        } catch {
          return respond({ error: 'Storage metadata lookup unavailable' }, 503);
        }
        const existingUploader = existing?.customMetadata?.uploader;
        if (existingUploader && existingUploader !== cap.holder) {
          return respond({ error: 'Only the original uploader may overwrite this object' }, 403);
        }
        const oldSize = existing?.size ?? 0;
        const oldUserSize = (existingUploader && existingUploader === cap.holder) ? oldSize : 0;

        const mutationLimited = await reserveDailyMediaMutation(env, cors, 'upload', cap.holder);
        if (mutationLimited) return mutationLimited;

        let r2Budget;
        try {
          r2Budget = await reserveR2ClassA(env);
        } catch (err) {
          console.error('R2 Class A budget unavailable — rejecting multipart complete:', err?.message || 'unknown error');
          return respond({ error: 'Storage operation budget temporarily unavailable. Retry later.' }, 503);
        }
        if (!r2Budget.allowed) {
          return respond({
            error: 'Monthly R2 Class A free-tier safety budget reached. New uploads are paused until next month.',
            used: r2Budget.used,
            limit: r2Budget.limit,
            month: r2Budget.monthKey,
          }, 429);
        }

        try {
          await env.HOT_BUCKET.resumeMultipartUpload(key, uploadId).complete(sanitizedParts);
        } catch (err) {
          console.error('Multipart complete failed:', err?.message || 'unknown error');
          return respond({ error: 'Multipart upload completion failed' }, 400);
        }

        const meta = await env.HOT_BUCKET.head(key);
        const actualBytes = meta?.size ?? 0;
        if (actualBytes > maxFileSize(env)) {
          let deleted = false;
          try {
            await env.HOT_BUCKET.delete(key);
            deleted = true;
          } catch (err) {
            console.error('R2 rollback delete failed after multipart 413:', err?.message || 'unknown error');
          }
          const r2Delta = deleted ? -oldSize : (actualBytes - oldSize);
          const userDelta = deleted ? -oldUserSize : (actualBytes - oldUserSize);
          if (r2Delta !== 0) ctx.waitUntil(adjustR2(env, r2Delta));
          if (userDelta !== 0) ctx.waitUntil(adjustUserBytes(env, cap.holder, userDelta));
          return respond({
            error: `Upload rejected — actual size (${actualBytes} B) exceeds the ${maxFileSize(env) / 1_048_576} MB limit`,
          }, 413);
        }

        const r2AfterUpload = (await getR2Bytes(env)) - oldSize + actualBytes;
        const userAfterUpload = (await getUserBytes(env, cap.holder)) - oldUserSize + actualBytes;
        if (r2AfterUpload > MAX_R2_BYTES || userAfterUpload > maxUserBytes(env)) {
          let deleted = false;
          try {
            await env.HOT_BUCKET.delete(key);
            deleted = true;
          } catch (err) {
            console.error('R2 rollback delete failed after multipart 507:', err?.message || 'unknown error');
          }
          const r2Delta = deleted ? -oldSize : (actualBytes - oldSize);
          const userDelta = deleted ? -oldUserSize : (actualBytes - oldUserSize);
          if (r2Delta !== 0) ctx.waitUntil(adjustR2(env, r2Delta));
          if (userDelta !== 0) ctx.waitUntil(adjustUserBytes(env, cap.holder, userDelta));
          return respond({ error: 'Upload rejected — storage quota exceeded.' }, 507);
        }

        const r2Delta = actualBytes - oldSize;
        const userDelta = actualBytes - oldUserSize;
        if (r2Delta !== 0) ctx.waitUntil(adjustR2(env, r2Delta));
        if (userDelta !== 0) ctx.waitUntil(adjustUserBytes(env, cap.holder, userDelta));
        return respond({ ok: true, key, size: actualBytes }, 200);
      }

      return respond({ error: 'Method not allowed' }, 405);
    }

    // ── UPLOAD ────────────────────────────────────────────────────────────────
    if (request.method === 'PUT') {
      // Multipart part upload: PUT /<key>?uploadId=<id>&partNumber=<1..10000>
      if (url.searchParams.has('uploadId')) {
        const uploadId = url.searchParams.get('uploadId') || '';
        const rawPart = url.searchParams.get('partNumber') || '';
        if (!uploadId || uploadId.length > 256 || !/^\d+$/.test(rawPart)) {
          return respond({ error: 'Invalid uploadId or partNumber' }, 400);
        }
        const partNumber = Number(rawPart);
        if (!Number.isInteger(partNumber) || partNumber < 1 || partNumber > MAX_MULTIPART_PARTS) {
          return respond({ error: 'partNumber out of range (1..10000)' }, 400);
        }

        const rawPartLen = request.headers.get('Content-Length');
        if (rawPartLen !== null && rawPartLen.trim() !== '') {
          if (!/^\d+$/.test(rawPartLen.trim())) {
            return respond({ error: 'Invalid Content-Length header' }, 400);
          }
          const partBytes = Number(rawPartLen.trim());
          if (!Number.isSafeInteger(partBytes) || partBytes <= 0 || partBytes > MAX_MULTIPART_PART_BYTES) {
            return respond({ error: `Multipart part exceeds ${MAX_MULTIPART_PART_BYTES / 1_048_576} MB limit` }, 413);
          }
        }

        let existing;
        try {
          existing = await env.HOT_BUCKET.head(key);
        } catch {
          return respond({ error: 'Storage metadata lookup unavailable' }, 503);
        }
        const existingUploader = existing?.customMetadata?.uploader;
        if (existingUploader && existingUploader !== cap.holder) {
          return respond({ error: 'Only the original uploader may overwrite this object' }, 403);
        }

        let r2Budget;
        try {
          r2Budget = await reserveR2ClassA(env);
        } catch (err) {
          console.error('R2 Class A budget unavailable — rejecting multipart part:', err?.message || 'unknown error');
          return respond({ error: 'Storage operation budget temporarily unavailable. Retry later.' }, 503);
        }
        if (!r2Budget.allowed) {
          return respond({
            error: 'Monthly R2 Class A free-tier safety budget reached. New uploads are paused until next month.',
            used: r2Budget.used,
            limit: r2Budget.limit,
            month: r2Budget.monthKey,
          }, 429);
        }

        if (!request.body) {
          return respond({ error: 'Missing multipart part body' }, 400);
        }
        let streamedBytes = 0;
        let partTooLarge = false;
        const boundedStream = request.body.pipeThrough(new TransformStream({
          transform(chunk, controller) {
            const n = chunk?.byteLength ?? chunk?.length ?? 0;
            streamedBytes += n;
            if (streamedBytes > MAX_MULTIPART_PART_BYTES) {
              partTooLarge = true;
              controller.error(new Error('PART_TOO_LARGE'));
              return;
            }
            controller.enqueue(chunk);
          },
          flush(controller) {
            if (streamedBytes === 0) {
              controller.error(new Error('PART_EMPTY'));
            }
          },
        }));
        try {
          const uploadedPart = await env.HOT_BUCKET
            .resumeMultipartUpload(key, uploadId)
            .uploadPart(partNumber, boundedStream);
          return respond({ partNumber: uploadedPart.partNumber, etag: uploadedPart.etag }, 200);
        } catch (err) {
          if (partTooLarge) {
            return respond({ error: `Multipart part exceeds ${MAX_MULTIPART_PART_BYTES / 1_048_576} MB limit` }, 413);
          }
          if (streamedBytes === 0 || err?.message === 'PART_EMPTY') {
            return respond({ error: 'Multipart part body must not be empty' }, 400);
          }
          console.error('Multipart uploadPart failed:', err?.message || 'unknown error');
          return respond({ error: 'Multipart part upload failed' }, 400);
        }
      }

      // S03-M2: a capability token only proves the caller participates in the
      // chat/group that owns this key (see SEC-A01 above) — every participant
      // can mint a write token for any key in the conversation, including one
      // another participant already uploaded to. Without this check, any chat
      // member could silently overwrite (swap the bytes of) media someone else
      // sent, using their own valid token — scope-bound, but not uploader-bound.
      // Only the very first write to a key (no existing object, nothing to
      // protect yet) is unrestricted; every write after that is locked to
      // whichever holder's uploader tag was recorded on the object at PUT time.
      let existing;
      try {
        existing = await env.HOT_BUCKET.head(key);
      } catch {
        return respond({ error: 'Storage metadata lookup unavailable' }, 503);
      }
      const existingUploader = existing?.customMetadata?.uploader;
      if (existingUploader && existingUploader !== cap.holder) {
        return respond({ error: 'Only the original uploader may overwrite this object' }, 403);
      }

      // S03-H3 follow-up: the only overwrite this handler allows is a
      // same-holder overwrite (the check above already rejects anyone
      // else's). Both the pre-check below and the post-upload credit at the
      // bottom of this handler must treat that case as a DELTA — the new
      // size minus the size of the object being replaced — not as if the
      // old bytes never existed. Before this fix, a same-holder overwrite
      // added the *entire* new size to both the global R2 counter and the
      // holder's per-user counter every time, on top of whatever the old
      // object had already contributed: N overwrites of a 10 MB file
      // inflated the counters by 10*N MB while R2 itself only ever held
      // 10 MB, permanently and cumulatively — the counter never converges
      // back down on its own. That double-counting could make a holder's
      // own quota (and, through the shared global counter, the whole
      // deployment's free-tier budget) look exhausted without the data to
      // show for it, and — read the other way — meant a *shrinking*
      // replacement never gave back the headroom it should have, since the
      // old, larger size was never subtracted either.
      // `oldSize` is 0 for a brand-new key (no existing object — nothing to
      // subtract, matching the pre-fix behavior for first uploads exactly).
      const oldSize = existing?.size ?? 0;
      // Legacy objects uploaded before `uploader` metadata was recorded were never
      // charged to `cap.holder`'s per-user counter. Only credit back `oldSize` to
      // `cap.holder` when the existing object is explicitly attributed to them.
      const oldUserSize = (existingUploader && existingUploader === cap.holder) ? oldSize : 0;

      // Optimistic pre-check using the client-supplied Content-Length.
      // A spoofed or absent header is caught after the upload via R2 HEAD —
      // see the post-put size verification below.
      const rawContentLength = request.headers.get('Content-Length');
      let declaredBytes = 0;
      if (rawContentLength !== null && rawContentLength.trim() !== '') {
        if (!/^\d+$/.test(rawContentLength.trim())) {
          return respond({ error: 'Invalid Content-Length header' }, 400);
        }
        declaredBytes = Number(rawContentLength.trim());
        if (!Number.isSafeInteger(declaredBytes) || declaredBytes < 0) {
          return respond({ error: 'Invalid Content-Length header' }, 400);
        }
      }

      if (declaredBytes > maxFileSize(env)) {
        return respond({ error: `File too large (max ${maxFileSize(env) / 1_048_576} MB)` }, 413);
      }

      const r2Bytes = await getR2Bytes(env);
      const projectedR2Bytes = r2Bytes - oldSize + declaredBytes;
      if (projectedR2Bytes > MAX_R2_BYTES) {
        return respond({
          error:           'Upload rejected — R2 storage safety limit (9 GB) reached. No new media accepted.',
          r2_used_bytes:   r2Bytes,
          r2_limit_bytes:  MAX_R2_BYTES,
          remaining_bytes: Math.max(0, MAX_R2_BYTES - r2Bytes),
        }, 507);
      }

      // S03-H3: per-holder budget, checked in addition to (not instead of)
      // the global cap above. Without this, one account's uploads alone can
      // exhaust the entire 9 GB global cap and stop uploads platform-wide
      // for weeks (objects only leave R2 via the 30-day tiering cron).
      const userBytes = await getUserBytes(env, cap.holder);
      const projectedUserBytes = userBytes - oldUserSize + declaredBytes;
      if (projectedUserBytes > maxUserBytes(env)) {
        return respond({
          error:            'Upload rejected — per-user storage quota reached.',
          user_used_bytes:  userBytes,
          user_limit_bytes: maxUserBytes(env),
        }, 507);
      }

      // S03-M1: the served/stored Content-Type is derived from the
      // allow-listed key extension, never from the attacker-controllable
      // client header — see contentTypeForKey() above for the full
      // rationale. The client's Content-Type header is intentionally never
      // read here.
      const contentType = contentTypeForKey(key);

      // Bound KV-backed storage-accounting writes globally. Failed attempts
      // consume a slot deliberately so retries cannot bypass the daily budget.
      const mutationLimited = await reserveDailyMediaMutation(env, cors, 'upload', cap.holder);
      if (mutationLimited) return mutationLimited;

      // Cloudflare R2 PutObject is a Class A operation. Reserve before
      // touching storage so concurrent clients cannot overspend the shared
      // monthly free allowance. An unavailable budget service fails closed.
      let r2Budget;
      try {
        r2Budget = await reserveR2ClassA(env);
      } catch (err) {
        console.error('R2 Class A budget unavailable — rejecting upload:', err?.message || 'unknown error');
        return respond({ error: 'Storage operation budget temporarily unavailable. Retry later.' }, 503);
      }
      if (!r2Budget.allowed) {
        return respond({
          error: 'Monthly R2 Class A free-tier safety budget reached. New uploads are paused until next month.',
          used: r2Budget.used,
          limit: r2Budget.limit,
          month: r2Budget.monthKey,
        }, 429);
      }

      await env.HOT_BUCKET.put(key, request.body, {
        httpMetadata:   { contentType },
        // `uploader` records cap.holder for two purposes: storage-quota
        // accounting (so DELETE credits the right holder's quota back) and,
        // as of S03-M2, the ownership check above/in DELETE — the only write
        // this tag doesn't gate is the very first one, when there is nothing
        // to protect yet.
        customMetadata: { uploadedAt: Date.now().toString(), uploader: cap.holder },
      });

      // HEAD the object to get the real stored byte count.
      // This is the only source of truth — the client header is not trusted.
      const meta        = await env.HOT_BUCKET.head(key);
      const actualBytes = meta?.size ?? Math.max(0, declaredBytes);

      // Post-upload size guard: catches missing or lying Content-Length headers.
      if (actualBytes > maxFileSize(env)) {
        let deleted = false;
        try {
          await env.HOT_BUCKET.delete(key);
          deleted = true;
        } catch (err) {
          console.error('R2 rollback delete failed after 413:', err?.message || 'unknown error');
        }
        const r2Delta = deleted ? -oldSize : (actualBytes - oldSize);
        const userDelta = deleted ? -oldUserSize : (actualBytes - oldUserSize);
        if (r2Delta !== 0) {
          ctx.waitUntil(adjustR2(env, r2Delta));
        }
        if (userDelta !== 0) {
          ctx.waitUntil(adjustUserBytes(env, cap.holder, userDelta));
        }
        return respond({
          error: `Upload rejected — actual size (${actualBytes} B) exceeds the ${maxFileSize(env) / 1_048_576} MB limit`,
        }, 413);
      }

      // Post-upload quota re-check. The pre-checks above only bound
      // `declaredBytes` (the client-supplied Content-Length), which — like
      // the file-size guard immediately above — is untrusted: a missing or
      // understated header (e.g. chunked transfer with no Content-Length,
      // safeInt-defaulted to 0) sails through both pre-checks regardless of
      // how large the body actually is, then lands here already stored with
      // its true size unaccounted for. Re-checking `actualBytes` against
      // both caps before crediting anything closes that bypass for the same
      // reason the file-size guard exists — the client header is never
      // trusted for anything that gates a limit. Same delta treatment as
      // the pre-checks above: `oldSize` is subtracted here too, so a
      // same-holder overwrite is re-verified against the same "new minus
      // old" arithmetic, not the object's full new size on top of the old.
      const r2AfterUpload = (await getR2Bytes(env)) - oldSize + actualBytes;
      const userAfterUpload = (await getUserBytes(env, cap.holder)) - oldUserSize + actualBytes;
      if (r2AfterUpload > MAX_R2_BYTES || userAfterUpload > maxUserBytes(env)) {
        let deleted = false;
        try {
          await env.HOT_BUCKET.delete(key);
          deleted = true;
        } catch (err) {
          console.error('R2 rollback delete failed after 507:', err?.message || 'unknown error');
        }
        const r2Delta = deleted ? -oldSize : (actualBytes - oldSize);
        const userDelta = deleted ? -oldUserSize : (actualBytes - oldUserSize);
        if (r2Delta !== 0) {
          ctx.waitUntil(adjustR2(env, r2Delta));
        }
        if (userDelta !== 0) {
          ctx.waitUntil(adjustUserBytes(env, cap.holder, userDelta));
        }
        return respond({
          error: 'Upload rejected — actual size exceeds the available storage quota (Content-Length was missing or understated).',
          bytes: actualBytes,
        }, 507);
      }

      // Increment R2 counter and the uploader's per-user counter by the
      // DELTA (actualBytes - oldSize), not the full actualBytes — a
      // same-holder overwrite's old bytes are no longer double-counted.
      // For a brand-new key oldSize is 0, so this is identical to crediting
      // actualBytes outright, exactly as before this fix. adjustR2/
      // adjustUserBytes already no-op on a zero delta and clamp at 0, so a
      // same-size replacement (delta 0) and a shrinking one (negative
      // delta) are both handled correctly.
      //
      // Residual limitation, not fixed here (documented, not hidden): this
      // is still the same best-effort, non-atomic counter model as the rest
      // of this file's KV-backed storage byte counters.
      // Two concurrent overwrites of the same key can still race between
      // the HEAD above and either write landing — the bound on that race is
      // the same one `adjustR2`'s own comment already describes for
      // concurrent fresh uploads, not a new gap this fix introduces. A
      // rejected overwrite (413/507 above) also cannot roll back to the
      // pre-overwrite bytes — `HOT_BUCKET.put` already replaced them by the
      // time the post-upload checks run, and R2 has no object versioning
      // configured here — so a same-holder overwrite that gets rejected
      // loses the old content as a side effect of the destructive write,
      // not of this accounting fix.
      const r2DeltaBytes = actualBytes - oldSize;
      const userDeltaBytes = actualBytes - oldUserSize;
      ctx.waitUntil(adjustR2(env, r2DeltaBytes));
      ctx.waitUntil(adjustUserBytes(env, cap.holder, userDeltaBytes));

      return respond({ status: 'stored', key, tier: 'hot', bytes: actualBytes });
    }

    // ── DOWNLOAD ──────────────────────────────────────────────────────────────
    if (request.method === 'GET') {
      const rangeHeader = request.headers.get('Range');

      // 1. Hot tier: R2
      //
      // HEAD before GET so a range can be resolved against the real object size
      // (R2 needs an absolute offset+length, and an `end` clamped to EOF is only
      // knowable from the size). Costs one extra metadata lookup on the hot path,
      // which is why it is skipped entirely for a plain full-object GET.
      let r2Range = null;
      if (rangeHeader) {
        const r2Head = await env.HOT_BUCKET.head(key).catch(() => null);
        if (r2Head) {
          const parsed = parseByteRange(rangeHeader, r2Head.size);
          if (parsed === 'invalid') {
            return new Response(null, {
              status:  416,
              headers: new Headers({
                'Content-Range': `bytes */${r2Head.size}`,
                'Accept-Ranges': 'bytes',
                ...cors,
              }),
            });
          }
          r2Range = parsed ? { ...parsed, size: r2Head.size } : null;
        }
      }

      const r2Object = r2Range
        ? await env.HOT_BUCKET.get(key, {
            range: { offset: r2Range.start, length: r2Range.length },
          })
        : await env.HOT_BUCKET.get(key);
      if (r2Object) {
        const headers = new Headers({
          // S03-M1: derived from the key's allow-listed extension, not from
          // whatever was stored in httpMetadata.contentType — an object PUT
          // before this fix (or PUT by any client that spoofed the header
          // when this check didn't exist) may still have an attacker-chosen
          // stored value; reading it here would keep replaying that.
          'Content-Type':           contentTypeForKey(key),
          // r2Object.size is the size of the body actually returned, so it is
          // already the partial length on a ranged get.
          'Content-Length':         String(r2Object.size),
          'ETag':                   r2Object.httpEtag ?? '',
          'Cache-Control':          'private, max-age=3600',
          'X-Storage-Tier':         'hot',
          'Accept-Ranges':          'bytes',
          // S03-M1: a browser/WebView that ever opens this URL directly must
          // not MIME-sniff the body into executing as HTML/SVG/JS, and must
          // not render it inline — this is defense-in-depth today (the
          // Android client only ever fetches-then-decrypts) but the file
          // already ships permissive CORS anticipating a browser client.
          'X-Content-Type-Options': 'nosniff',
          'Content-Disposition':    'attachment',
          ...cors,
        });
        if (r2Range) {
          headers.set('Content-Range',
            `bytes ${r2Range.start}-${r2Range.end}/${r2Range.size}`);
          return new Response(r2Object.body, { status: 206, headers });
        }
        return new Response(r2Object.body, { headers });
      }

      // 2. Cold tier: B2 (transparent fallback — client always uses same URL)
      const b2 = getB2Client(env);
      let b2Response;
      try {
        // Forward the client's Range verbatim and let B2 resolve it — no HEAD needed
        // here, because S3 answers a range GET with the authoritative Content-Range
        // (including the total size) which is passed straight through below. A 416
        // from B2 is also passed through as-is by the !ok branch's status mapping.
        b2Response = await b2.fetch(b2Url(env, key),
          rangeHeader ? { headers: { Range: rangeHeader } } : undefined);
      } catch (err) {
        console.error('B2 fetch failed:', err?.name || 'Error');
        return respond({ error: 'B2 fetch failed' }, 502);
      }

      if (b2Response.status === 416) {
        return new Response(null, {
          status:  416,
          headers: new Headers({
            'Content-Range': b2Response.headers.get('Content-Range') ?? 'bytes */*',
            'Accept-Ranges': 'bytes',
            ...cors,
          }),
        });
      }

      if (b2Response.ok) {
        // Whitelist only safe, client-relevant headers.
        // Internal AWS/B2 headers (x-amz-request-id, x-amz-id-2, etc.) are
        // intentionally excluded — they reveal infrastructure details.
        const headers = new Headers({
          // S03-M1: same reasoning as the R2 branch above — derive from the
          // key, never trust the stored/upstream value (B2's own Content-Type
          // ultimately traces back to the same client-controlled PUT header).
          'Content-Type':           contentTypeForKey(key),
          'Content-Length':         b2Response.headers.get('Content-Length') ?? '',
          'ETag':                   b2Response.headers.get('ETag') ?? '',
          'Cache-Control':          'private, max-age=3600',
          'X-Storage-Tier':         'cold',
          'X-Content-Type-Options': 'nosniff',
          'Content-Disposition':    'attachment',
          'Accept-Ranges':          'bytes',
          ...cors,
        });
        // 206 only when B2 actually honoured the range. If it answered 200 to a
        // range request, say 200 — reporting 206 without a real partial body would
        // make the client treat a full object as the slice it asked for.
        if (b2Response.status === 206) {
          const contentRange = b2Response.headers.get('Content-Range');
          if (contentRange) headers.set('Content-Range', contentRange);
          return new Response(b2Response.body, { status: 206, headers });
        }
        return new Response(b2Response.body, { status: 200, headers });
      }

      if (b2Response.status === 404) return respond({ error: 'File not found', key }, 404);
      return respond({ error: 'B2 error', status: b2Response.status }, 502);
    }

    // ── DELETE ────────────────────────────────────────────────────────────────
    if (request.method === 'DELETE') {
      // S03-M3: `delete` is the one verb with no undo, so its token is
      // single-use — replaying a captured delete token (a proxy log, a
      // crash report, anything that observed the Authorization header)
      // within its TTL must not be able to issue the same destructive
      // operation twice. Checked before touching R2/B2 at all, so a replay
      // never even reaches either tier's ownership check or delete call.
      let alreadyUsed;
      try {
        alreadyUsed = await isTokenAlreadyUsed(env, cap.jti);
      } catch {
        return respond({ error: 'Delete-token replay protection unavailable' }, 503);
      }
      if (alreadyUsed) {
        return respond({ error: 'Capability token already used' }, 403);
      }
      // Reserve before consuming the one-shot token: quota exhaustion must
      // leave the caller's capability retryable after the daily reset.
      const mutationLimited = await reserveDailyMediaMutation(env, cors, 'delete', cap.holder);
      if (mutationLimited) return mutationLimited;

      const remainingTtlSeconds = Math.ceil(Math.max(0, cap.expiresAt - Date.now()) / 1000);
      // Persist the single-use marker BEFORE mutating storage. A failed KV write
      // must not allow deletion without replay protection.
      try {
        await markTokenUsed(env, cap.jti, remainingTtlSeconds);
      } catch {
        return respond({ error: 'Delete-token replay protection unavailable' }, 503);
      }

      // Check R2 first (files < 30 days old live only in R2).
      let r2Head;
      try {
        r2Head = await env.HOT_BUCKET.head(key);
      } catch {
        return respond({ error: 'Storage metadata lookup unavailable' }, 503);
      }

      if (r2Head) {
        // S03-M2: a capability token only proves the caller participates in
        // the chat/group that owns this key (SEC-A01) — every participant can
        // mint a delete token for any key in the conversation, including one
        // another participant uploaded. Enforce uploader binding here: only
        // the holder recorded in customMetadata.uploader at PUT time (or an
        // object with no uploader tag at all — a pre-S3-11 object migrated
        // before this metadata existed) may delete it.
        const r2Uploader = r2Head.customMetadata?.uploader;
        if (r2Uploader && r2Uploader !== cap.holder) {
          return respond({ error: 'Only the original uploader may delete this object' }, 403);
        }

        // File is in R2 — delete it and adjust the R2 counter.
        const r2Size = r2Head.size ?? 0;
        try {
          await env.HOT_BUCKET.delete(key);
        } catch (err) {
          console.error('R2 delete failed:', err?.message || 'unknown error');
          return respond({ error: 'R2 delete failed' }, 502);
        }
        if (r2Size > 0) ctx.waitUntil(adjustR2(env, -r2Size));
        // S03-H3: credit the per-user quota back to whichever holder
        // uploaded the object (recorded at PUT time) — now guaranteed by the
        // ownership check above to be the caller themselves.
        if (r2Uploader && r2Size > 0) ctx.waitUntil(adjustUserBytes(env, r2Uploader, -r2Size));
        // Race guard: the nightly migration PUTs to B2 and THEN deletes from R2
        // as two separate steps. If a client DELETE lands in that gap, the file
        // briefly exists in both tiers and this branch (R2-present) runs, which
        // would otherwise leave an orphaned copy in B2 forever. Fire a best-effort
        // B2 delete alongside — a 404 (object never migrated) is a normal, cheap
        // no-op, so this is safe to do unconditionally without checking B2 first.
        const b2 = getB2Client(env);
        ctx.waitUntil(
          b2.fetch(b2Url(env, key), { method: 'DELETE' }).catch(() => {})
        );
      } else {
        // File is not in R2 → it must have been migrated to B2 (cold tier).
        // B2 counter is reconciled nightly by the cron — no KV write here.
        const b2 = getB2Client(env);

        // S03-M2: same ownership rule as the R2 branch above. The migration
        // cron carries `x-amz-meta-uploader` across to B2 (see `scheduled()`
        // below), so a HEAD here can enforce it the same way R2's `head()`
        // metadata does. A HEAD miss (404) means there is nothing to protect
        // — fall through to the DELETE below, which will itself no-op 404.
        let headResp;
        try {
          headResp = await b2.fetch(b2Url(env, key), { method: 'HEAD' });
        } catch (err) {
          console.error(`B2 HEAD network error (${err?.name || 'Error'})`);
          return respond({ error: 'B2 delete failed (network error)', key }, 502);
        }
        if (headResp.ok) {
          const b2Uploader = headResp.headers.get('x-amz-meta-uploader');
          if (b2Uploader && b2Uploader !== cap.holder) {
            return respond({ error: 'Only the original uploader may delete this object' }, 403);
          }
        } else if (headResp.status !== 404) {
          return respond({ error: 'B2 delete failed', status: headResp.status, key }, 502);
        }

        let delResp;
        try {
          delResp = await b2.fetch(b2Url(env, key), { method: 'DELETE' });
        } catch (err) {
          console.error(`B2 delete network error (${err?.name || 'Error'})`);
          // Surface the failure — returning a false 200 here would tell the
          // Android client the file is gone when it isn't, making it
          // impossible to retry and leaving orphaned cold-tier objects forever.
          return respond({ error: 'B2 delete failed (network error)', key }, 502);
        }
        if (!delResp.ok && delResp.status !== 404) {
          console.warn(`B2 delete non-OK: ${delResp.status}`);
          return respond({ error: 'B2 delete failed', status: delResp.status, key }, 502);
        }
      }

      return respond({ status: 'deleted', key });
    }

    return respond({ error: 'Method not allowed' }, 405);
  },

  // ─── Scheduled: daily R2→B2 tiering + full storage reconciliation ─────────
  //
  // Runs at 02:00 UTC every day (configured in wrangler.jsonc).
  //
  // Steps:
  //   1. Reconcile B2 before writes. The list is capped at 10 pages so preflight
  //      plus 15 PUTs and up to 15 compensating DELETEs stays below the 50
  //      external-subrequest limit on Workers Free.
  //   2. Scan R2 and migrate at most 15 eligible objects. Remaining files stay
  //      in R2 and are retried tomorrow.
  //   3. Write authoritative R2 bytes and a conservative projected B2 total to
  //      KV. The next night's B2 preflight reconciles any race/delete drift; a
  //      second full B2 scan today would spend another 10 external subrequests.
  async scheduled(event, env, ctx) {
    const b2        = getB2Client(env);
    const now       = Date.now();
    const threshold = hotTierMs(env);

    let moved        = 0;
    let r2TotalBytes = 0;

    // Reconcile cold-tier usage BEFORE migrating anything. If listing fails,
    // fail closed: leave objects in R2 rather than assume B2 is empty.
    let b2ProjectedBytes = await getB2TotalBytes(b2, env);
    if (b2ProjectedBytes === null) {
      console.error('B2 pre-migration reconciliation failed — skipping tiering to protect the free-tier cap');
      return;
    }
    if (b2ProjectedBytes > MAX_B2_BYTES) {
      console.warn(`B2 is already above the safety cap (${b2ProjectedBytes} B / ${MAX_B2_BYTES} B); tiering paused`);
    }

    // ── Step 1: Scan R2 ─────────────────────────��──────────────────────────────
    let cursor;
    let r2Pages = 0;
    do {
      r2Pages++;
      if (r2Pages > MAX_R2_LIST_PAGES_PER_RUN) {
        console.warn(`R2 inventory exceeds the ${MAX_R2_LIST_PAGES_PER_RUN}-page internal-subrequest budget; leaving counters unchanged and retrying tomorrow`);
        return;
      }
      // R2 ListObjects is also Class A. Reserve before every page scan;
      // if the budget is exhausted, leave remaining objects in R2 and retry
      // on the next month instead of crossing the shared free allowance.
      let listBudget;
      try {
        listBudget = await reserveR2ClassA(env);
      } catch (err) {
        console.error('R2 Class A budget unavailable — pausing scheduled tiering:', err?.message || 'unknown error');
        return;
      }
      if (!listBudget.allowed) {
        console.warn('R2 Class A monthly safety budget reached — scheduled tiering paused');
        return;
      }
      const list = await env.HOT_BUCKET.list({
        cursor,
        include: ['httpMetadata', 'customMetadata'],
      });

      for (const obj of list.objects) {
        const uploadedAt = obj.customMetadata?.uploadedAt
          ? safeInt(obj.customMetadata.uploadedAt)
          : new Date(obj.uploaded).getTime();

        if (now - uploadedAt < threshold) {
          // Still hot — count as R2 usage.
          r2TotalBytes += obj.size ?? 0;
          continue;
        }

        if (moved >= MAX_MIGRATIONS_PER_RUN) {
          // Migration cap reached for this cron run.
          // Count the object as still in R2 so the cap check stays conservative.
          // It will be retried tomorrow.
          r2TotalBytes += obj.size ?? 0;
          continue;
        }

        // Enforce the B2 budget before uploading. If the object cannot fit,
        // retain it in R2 and retry on a later run after cold media is deleted.
        const objectBytes = obj.size ?? 0;
        if (b2ProjectedBytes + objectBytes > MAX_B2_BYTES) {
          r2TotalBytes += objectBytes;
          console.warn(`B2 safety cap reached; retaining ${objectBytes} B in R2 for a later retry`);
          continue;
        }

        // ── Migrate: R2 → B2 ──────────────────────────────────────────────────
        const r2Obj = await env.HOT_BUCKET.get(obj.key);
        if (!r2Obj) continue; // concurrently deleted — skip

        const contentType = contentTypeForKey(obj.key);

        // Buffer to memory so we can supply Content-Length to B2.
        // B2's S3-compatible API returns 411 Length Required without it.
        // Sequential processing keeps peak RAM ~= one file (≤ 10 MB).
        const body = await r2Obj.arrayBuffer();
        const readEtag = r2Obj.httpEtag;

        // S03-M2: carry the uploader tag across so ownership can still be
        // enforced on DELETE after an object has tiered to B2 — otherwise
        // the binding added in the R2 DELETE/PUT paths would silently stop
        // applying the moment an object ages past HOT_TIER_DAYS.
        const uploaderTag = r2Obj.customMetadata?.uploader;

        const putResp = await b2.fetch(b2Url(env, obj.key), {
          method: 'PUT',
          body,
          headers: {
            'Content-Type':           contentType,
            'Content-Length':         body.byteLength.toString(),
            'x-amz-meta-uploaded-at': uploadedAt.toString(),
            ...(uploaderTag ? { 'x-amz-meta-uploader': uploaderTag } : {}),
          },
        });

        if (putResp.ok) {
          // Track successful writes in this cron invocation before evaluating
          // the next object; no per-object KV writes are needed.
          b2ProjectedBytes += body.byteLength;

          // Race guard: a client PUT/DELETE could have landed on this key
          // between the get() above and now. Re-HEAD and only delete from R2
          // if the object is unchanged (same etag) — otherwise we'd delete
          // content that was never actually migrated to the B2 copy we just
          // wrote, losing data. If it changed, leave R2 alone; the (now
          // stale) B2 copy is harmless because GET always checks R2 first,
          // and the object will be reconsidered on tomorrow's run.
          let current = null;
          let headFailed = false;
          try {
            current = await env.HOT_BUCKET.head(obj.key);
          } catch {
            // A transient R2 HEAD failure is not proof that the object was
            // deleted. Keep the hot source and count its bytes conservatively;
            // the next scheduled run can safely retry the migration.
            headFailed = true;
            console.warn('S10-N3: post-PUT R2 HEAD failed; retaining hot source for retry');
          }
          if (headFailed) {
            r2TotalBytes += obj.size ?? 0;
          } else if (current && current.httpEtag === readEtag) {
            await env.HOT_BUCKET.delete(obj.key);
            moved++;
            // Object now lives in B2 — do NOT add its size to r2TotalBytes.
            // S03-H3: the per-user quota is scoped to R2 (hot-tier) usage
            // only — B2 (cold tier) has no per-user cap (informational-only,
            // see MAX_B2_BYTES above) — so free the uploader's R2 quota the
            // same way the global R2 counter is freed on this line.
            const uploader = current.customMetadata?.uploader;
            if (uploader) ctx.waitUntil(adjustUserBytes(env, uploader, -(current.size ?? 0)));
          } else if (current) {
            console.warn('Skipped R2 delete because the object changed during migration');
            r2TotalBytes += current.size ?? 0;
          } else {
            // S10-N3: deleted concurrently — and this is the one interleaving
            // the two existing race guards do NOT already cover. A client
            // DELETE that removed this key from R2 landed AFTER our get()
            // above but BEFORE the B2 PUT we just issued: it took the
            // R2-present branch, deleted from R2, and fired its own
            // best-effort B2 delete — which 404'd because our PUT had not
            // happened yet. Our PUT then recreated the object in B2. Nothing
            // in R2 now references it, GET falls back to B2 (X-Storage-Tier:
            // cold) so the "deleted" media would keep serving forever, and
            // the nightly ListObjectsV2 reconciliation (Step 3) would silently
            // count the orphan as legitimate B2 usage — hiding the leak from
            // the very counter that tracks it (S03-H3).
            //
            // We are the party that created the orphan and the only party
            // that knows it, so undo our own write. This is a compensating
            // delete, not an atomic one: there is no cross-tier transaction on
            // this project (no Durable Objects — see S03-I2), so if this
            // best-effort delete itself fails the orphan persists. That is why
            // it is logged rather than swallowed the way the pre-fix empty
            // branch was — a residual orphan is now visible in Worker logs
            // instead of silent. If this delete false-positives (a transient
            // R2 HEAD miss on an object that is actually still present), no
            // data is lost: R2 still holds the object, GET serves it from the
            // hot tier, and tomorrow's run re-migrates it.
            console.warn('S10-N3: undoing orphaned B2 copy because R2 was deleted during migration');
            ctx.waitUntil(
              b2.fetch(b2Url(env, obj.key), { method: 'DELETE' })
                .then((deleteResponse) => {
                  if (!deleteResponse.ok && deleteResponse.status !== 404) {
                    // Keep the media key out of release logs; a failed
                    // compensation is operationally important, but the path
                    // contains the conversation identifier.
                    console.error(
                      `S10-N3: compensating B2 DELETE failed with status ${deleteResponse.status}; orphan may remain`
                    );
                  }
                })
                .catch(() => {
                  console.error(
                    'S10-N3: compensating B2 DELETE failed due to a network error; orphan may remain'
                  );
                })
            );
          }
        } else {
          // B2 PUT failed — object stays in R2. Count it and retry tomorrow.
          r2TotalBytes += obj.size ?? 0;
          console.error(`Failed to tier R2 object to B2: ${putResp.status}`);
        }
      }

      cursor = list.truncated ? list.cursor : null;
    } while (cursor);

    // ── Step 2: Persist authoritative R2 byte count ────────────────────────────
    await kvSet(env, 'global:storage:r2', r2TotalBytes);

    // ── Step 3: Persist conservative projected B2 count ───────────────────────
    // The preflight listing was authoritative before migration. Add only B2 PUTs
    // that returned success while the cron ran. Concurrent deletes and a failed
    // compensating delete can make this estimate high, never intentionally low;
    // tomorrow's preflight scan reconciles it before accepting more tiering.
    await kvSet(env, 'global:storage:b2', b2ProjectedBytes);
    if (b2ProjectedBytes > MAX_B2_BYTES) {
      console.error(`B2 usage exceeds safety cap: ${b2ProjectedBytes} B / ${MAX_B2_BYTES} B`);
    }

    console.log(
      `Tiering complete: migrated=${moved} (cap=${MAX_MIGRATIONS_PER_RUN}) | ` +
      `R2=${(r2TotalBytes / 1_048_576).toFixed(1)} MB / ${(MAX_R2_BYTES / 1_048_576).toFixed(0)} MB cap | ` +
      `B2=${(b2ProjectedBytes / 1_048_576).toFixed(1)} MB (preflight + projected writes)`
    );
  },
};
