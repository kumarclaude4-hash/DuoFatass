"use strict";

/**
 * Blind-relay validation and document builder for Sealed Sender messages.
 *
 * The push server authenticates the caller solely to confirm membership in
 * chats/{conversationId} and apply per-account abuse rate limiting, then
 * strips the caller's UID completely before writing the sealed envelope to
 * Firestore so the message document never records which participant sent it.
 */

const SEALED_PREFIX = "__DS_SEALED_V1__:";
const SEALED_SENDER_SENTINEL = "sealed";
const MAX_ENVELOPE_CHARS = 100_000;
const ALLOWED_TYPES = new Set(["text", "image", "video", "voice", "file", "album", "contact_card"]);
const MEDIA_PATH_PREFIXES = new Set(["media", "voice"]);
const ID_RE = /^[A-Za-z0-9_-]{1,128}$/;

/**
 * Ensures an optional sealed-relay media path belongs strictly to the target
 * conversation (`<media|voice>/<conversationId>/<file>`). Prevents a
 * participant in one chat from injecting another conversation's media key or
 * a profile avatar key into a sealed message document.
 */
function isMediaPathForConversation(mediaPath, conversationId) {
  if (typeof mediaPath !== "string" || typeof conversationId !== "string" || !ID_RE.test(conversationId)) {
    return false;
  }
  const parts = mediaPath.split("/");
  if (parts.length !== 3) return false;
  const [prefix, scopeId, filename] = parts;
  if (!MEDIA_PATH_PREFIXES.has(prefix)) return false;
  if (scopeId !== conversationId) return false;
  if (!filename || filename === "." || filename === "..") return false;
  return true;
}

function validateSealedRelayBody(body) {
  if (!body || typeof body !== "object" || Array.isArray(body)) {
    return { ok: false, status: 400, error: "Invalid JSON body" };
  }
  const { conversationId, msgId, sealedEnvelope, type } = body;
  if (typeof conversationId !== "string" || !ID_RE.test(conversationId)) {
    return { ok: false, status: 400, error: "Invalid conversationId" };
  }
  if (typeof msgId !== "string" || !ID_RE.test(msgId)) {
    return { ok: false, status: 400, error: "Invalid msgId" };
  }
  if (
    typeof sealedEnvelope !== "string" ||
    !sealedEnvelope.startsWith(SEALED_PREFIX) ||
    sealedEnvelope.length > MAX_ENVELOPE_CHARS
  ) {
    return { ok: false, status: 400, error: "Invalid sealedEnvelope" };
  }
  const msgType = typeof type === "string" && type.length > 0 ? type : "text";
  if (!ALLOWED_TYPES.has(msgType)) {
    return { ok: false, status: 400, error: "Unsupported message type" };
  }
  const expiresAt = body.expiresAt === undefined ? 0 : body.expiresAt;
  if (typeof expiresAt !== "number" || !Number.isFinite(expiresAt) || expiresAt < 0) {
    return { ok: false, status: 400, error: "Invalid expiresAt" };
  }
  const replyToId = body.replyToId;
  if (replyToId !== undefined && replyToId !== null && (typeof replyToId !== "string" || !ID_RE.test(replyToId))) {
    return { ok: false, status: 400, error: "Invalid replyToId" };
  }

  return {
    ok: true,
    value: {
      conversationId,
      msgId,
      sealedEnvelope,
      type: msgType,
      expiresAt,
      replyToId: replyToId || null,
      path: typeof body.path === "string" && body.path.length > 0 && body.path.length <= 512 ? body.path : null,
      mediaType: typeof body.mediaType === "string" && ALLOWED_TYPES.has(body.mediaType) ? body.mediaType : null,
      thumb: typeof body.thumb === "string" && body.thumb.length > 0 && body.thumb.length <= 32_000 ? body.thumb : null,
      chunked: body.chunked === true,
      durationMs: typeof body.durationMs === "number" && Number.isFinite(body.durationMs) && body.durationMs >= 0 ? body.durationMs : null,
      amplitudes: Array.isArray(body.amplitudes) && body.amplitudes.length <= 256 && body.amplitudes.every((n) => typeof n === "number" && Number.isFinite(n))
        ? body.amplitudes
        : null,
    },
  };
}

/**
 * Builds the metadata-minimized Firestore message document with sender UID stripped.
 */
function buildSealedMessageDoc(validated, serverTimestampValue) {
  const doc = {
    id: validated.msgId,
    conversationId: validated.conversationId,
    sender: SEALED_SENDER_SENTINEL,
    sealedSender: true,
    text: validated.sealedEnvelope,
    isEncrypted: true,
    type: validated.type,
    status: "sent",
    expiresAt: validated.expiresAt,
    timestamp: serverTimestampValue,
  };
  if (validated.replyToId) doc.replyToId = validated.replyToId;
  if (validated.path) doc.path = validated.path;
  if (validated.mediaType) doc.mediaType = validated.mediaType;
  if (validated.thumb) doc.thumb = validated.thumb;
  if (validated.chunked) doc.chunked = true;
  if (validated.durationMs !== null) doc.durationMs = validated.durationMs;
  if (validated.amplitudes) doc.amplitudes = validated.amplitudes;
  return doc;
}

module.exports = {
  SEALED_PREFIX,
  SEALED_SENDER_SENTINEL,
  MAX_ENVELOPE_CHARS,
  isMediaPathForConversation,
  validateSealedRelayBody,
  buildSealedMessageDoc,
};
