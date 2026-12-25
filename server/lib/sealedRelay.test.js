"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const {
  SEALED_PREFIX,
  SEALED_SENDER_SENTINEL,
  MAX_ENVELOPE_CHARS,
  isMediaPathForConversation,
  validateSealedRelayBody,
  buildSealedMessageDoc,
} = require("./sealedRelay");

test("accepts valid sealed envelope and strips sender identity from built doc", () => {
  const res = validateSealedRelayBody({
    conversationId: "chat_abc123",
    msgId: "msg-999",
    sealedEnvelope: SEALED_PREFIX + "YWJjZGVm",
    type: "text",
    expiresAt: 0,
    replyToId: "msg-111",
    sender: "alice-should-be-ignored",
    replyPreview: "plaintext-should-be-ignored",
  });
  assert.equal(res.ok, true);
  const doc = buildSealedMessageDoc(res.value, "SERVER_TS");
  assert.equal(doc.sender, SEALED_SENDER_SENTINEL);
  assert.equal(doc.sealedSender, true);
  assert.equal(doc.replyToId, "msg-111");
  assert.equal("replyPreview" in doc, false);
  assert.equal(doc.isEncrypted, true);
});

test("rejects non-sealed or oversized envelopes", () => {
  assert.equal(
    validateSealedRelayBody({
      conversationId: "chat_1",
      msgId: "msg_1",
      sealedEnvelope: "plaintext-without-prefix",
    }).ok,
    false
  );
  assert.equal(
    validateSealedRelayBody({
      conversationId: "chat_1",
      msgId: "msg_1",
      sealedEnvelope: SEALED_PREFIX + "A".repeat(MAX_ENVELOPE_CHARS),
    }).ok,
    false
  );
});

test("rejects invalid conversationId, msgId, expiresAt, or type", () => {
  assert.equal(
    validateSealedRelayBody({
      conversationId: "../escape",
      msgId: "msg_1",
      sealedEnvelope: SEALED_PREFIX + "AA==",
    }).ok,
    false
  );
  assert.equal(
    validateSealedRelayBody({
      conversationId: "chat_1",
      msgId: "msg_1",
      sealedEnvelope: SEALED_PREFIX + "AA==",
      type: "evil_type",
    }).ok,
    false
  );
  assert.equal(
    validateSealedRelayBody({
      conversationId: "chat_1",
      msgId: "msg_1",
      sealedEnvelope: SEALED_PREFIX + "AA==",
      expiresAt: -5,
    }).ok,
    false
  );
});

test("isMediaPathForConversation binds media/voice paths strictly to the target conversation", () => {
  assert.equal(isMediaPathForConversation("media/chat_abc123/file-1.enc", "chat_abc123"), true);
  assert.equal(isMediaPathForConversation("voice/chat_abc123/note-9.enc", "chat_abc123"), true);

  // Cross-conversation injection must be rejected
  assert.equal(isMediaPathForConversation("media/chat_other/file-1.enc", "chat_abc123"), false);
  assert.equal(isMediaPathForConversation("voice/chat_other/note-9.enc", "chat_abc123"), false);

  // Profile avatars and malformed/traversal paths must be rejected
  assert.equal(isMediaPathForConversation("avatars/user123456_1700000000000.jpg", "chat_abc123"), false);
  assert.equal(isMediaPathForConversation("media/chat_abc123/..", "chat_abc123"), false);
  assert.equal(isMediaPathForConversation("media/chat_abc123/sub/file.enc", "chat_abc123"), false);
  assert.equal(isMediaPathForConversation("", "chat_abc123"), false);
  assert.equal(isMediaPathForConversation("media/../file.enc", ".."), false);
});
