"use strict";

// ── Mint-challenge nonce store (S07-C1) ─────────────────────────────────────
//
// Issues and consumes single-use nonces for /mintChallenge and /mintToken
// XEdDSA proof-of-possession (signature verification lives in identityVerify.js).
//
// Extracted as a pure-ish module (state is encapsulated, not global) so it can be
// unit-tested with the Node built-in test runner, same pattern as pure.js.

const crypto = require("crypto");

const NONCE_TTL_MS = 5 * 60 * 1000; // 5 minutes — generous enough for a mobile
                                     // client to sign and round-trip, short enough
                                     // to bound replay risk if a nonce ever leaked.
const NONCE_BYTES = 32;
const DEFAULT_MAX_ENTRIES = 50_000;

function createChallengeStore({ ttlMs = NONCE_TTL_MS, now = Date.now, maxEntries = DEFAULT_MAX_ENTRIES } = {}) {
  // userId -> { nonceHex, expiresAt }
  const store = new Map();

  function pruneExpired(t) {
    for (const [k, entry] of store) {
      if (entry.expiresAt <= t) store.delete(k);
    }
  }

  return {
    // Issues a fresh nonce for userId, replacing any prior unconsumed nonce for
    // the same userId (only the most recent challenge is ever valid — prevents a
    // client from accumulating multiple valid nonces to spend later).
    issue(userId) {
      const t = now();
      if (store.size >= maxEntries && !store.has(userId)) {
        pruneExpired(t);
        while (store.size >= maxEntries) {
          const oldestKey = store.keys().next().value;
          if (oldestKey === undefined) break;
          store.delete(oldestKey);
        }
      }
      const nonceHex = crypto.randomBytes(NONCE_BYTES).toString("hex");
      store.delete(userId); // refresh insertion order
      store.set(userId, { nonceHex, expiresAt: t + ttlMs });
      return nonceHex;
    },

    // Consumes (single-use) the nonce for userId if `suppliedNonceHex` matches
    // the outstanding one and it has not expired. Returns true and deletes the
    // entry on success; returns false and leaves state unchanged on any failure
    // (wrong value, expired, or none outstanding) so a failed attempt can never
    // burn a legitimate nonce out from under a retry.
    consume(userId, suppliedNonceHex) {
      const entry = store.get(userId);
      if (!entry) return false;
      if (typeof suppliedNonceHex !== "string") return false;
      if (entry.expiresAt <= now()) {
        store.delete(userId); // expired — clean up, never valid again
        return false;
      }
      if (entry.nonceHex.length !== suppliedNonceHex.length) return false;
      const a = Buffer.from(entry.nonceHex, "hex");
      const b = Buffer.from(suppliedNonceHex, "hex");
      if (a.length !== b.length || a.length === 0) return false;
      if (!crypto.timingSafeEqual(a, b)) return false;
      store.delete(userId); // single-use: consumed regardless of what happens next
      return true;
    },

    // Test/ops helper only — not used by index.js.
    _size() {
      return store.size;
    },
  };
}

module.exports = { createChallengeStore, NONCE_TTL_MS, NONCE_BYTES };
